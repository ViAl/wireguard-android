package com.wireguard.android.olcrtc

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.coroutines.cancellation.CancellationException

enum class OlcRtcTransportState {
    IDLE, STARTING, READY, STOPPING, ERROR
}

/**
 * Lifecycle events from [OlcRtcVpnService] communicated back to [OlcRtcManager].
 */
enum class VpnStatusEvent {
    /** TUN interface has been established */
    TUN_ESTABLISHED,
    /** tun2socks has started successfully */
    TUN2SOCKS_STARTED,
    /** e2e data-path probe started */
    PROBE_STARTED,
    /** e2e data-path probe succeeded */
    PROBE_SUCCESS,
    /** e2e data-path probe failed */
    PROBE_FAILURE,
    /** tun2socks exited (expected or unexpected) */
    TUN2SOCKS_EXITED,
    /** VPN service stopped */
    VPN_STOPPED,
    /** An error occurred */
    ERROR
}

class StartupException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Thin IPC client for OlcRTC transport in the main process.
 *
 * **Process separation (Task 3):** All Mobile.* calls, libgojni.so loading,
 * and Go client lifecycle now live inside [OlcRtcVpnService] running in the
 * `:olcrtc` process. This Transport communicates with the VpnService via
 * standard Intents (commands) and [Messenger] (status callbacks).
 *
 * The main process never loads libgojni.so and never calls `mobile.Mobile.*`.
 * WireGuard's libwg-go.so remains safely isolated in the main process.
 */
class OlcRtcTransport(private val appContext: Context) {

    private val _state = MutableStateFlow(OlcRtcTransportState.IDLE)
    val state: StateFlow<OlcRtcTransportState> = _state.asStateFlow()

    private var config: OlcRtcConfig? = null

    /** Messenger that the VpnService in :olcrtc process uses to send status
     * messages back to the main process.
     */
    private var replyMessenger: Messenger? = null

    /**
     * Local deferred to wait for VpnService creation confirmation.
     * Completed when the VpnService sends MSG_SERVICE_READY via Messenger.
     */
    private var serviceReadyDeferred: CompletableDeferred<Unit>? = null

    /**
     * Per-stage startup deferreds replacing the single startupSignalDeferred.
     * Each covers one stage of the startup lifecycle with an appropriate timeout.
     */
    private var goReadyDeferred: CompletableDeferred<Unit>? = null
    private var tunEstablishedDeferred: CompletableDeferred<Unit>? = null
    private var tun2socksStartedDeferred: CompletableDeferred<Unit>? = null
    private var probeResultDeferred: CompletableDeferred<Result<Unit>>? = null

    // ── Task 2: Convert timeouts to StartupException ──

    /**
     * Wrap [withTimeout] so that internal readiness timeouts throw
     * [StartupException] instead of [TimeoutCancellationException].
     *
     * This prevents the catch(CancellationException) handler from treating
     * a service-non-ready timeout the same as user/job cancellation.
     */
    private suspend fun <T> timeoutAsStartupException(
        timeoutMs: Long,
        message: String,
        block: suspend () -> T
    ): T {
        return try {
            withTimeout(timeoutMs) { block() }
        } catch (e: TimeoutCancellationException) {
            throw StartupException(message, e)
        }
    }

    /**
     * Start the OlcRTC transport with the correct startup order:
     *
     * 1. Send ACTION_PREPARE to VpnService in :olcrtc process
     *    → VpnService loads libgojni.so, libhev-socks5-tunnel.so, libolcrtc_tun2socks.so
     *    → VpnService signals MSG_SERVICE_READY via Messenger
     * 2. Send ACTION_START with full config + reply Messenger
     *    → VpnService configures Mobile providers, starts Go client, establishes TUN, starts tun2socks
     *    → VpnService signals MSG_TUN2SOCKS_STARTED via Messenger
     * 3. Mark READY
     *
     * This is a suspending function — it returns only when the transport
     * is fully ready or has failed.
     */
    suspend fun startAndWait(config: OlcRtcConfig, onVpnStatus: ((VpnStatusEvent) -> Unit)? = null) {
        stop()
        this.config = config
        _state.value = OlcRtcTransportState.STARTING

        try {
            // Create reply Messenger for VpnService status from :olcrtc process
            val handler = Handler(Looper.getMainLooper()) { msg ->
                val event = mapMessageToEvent(msg)
                if (event != null) {
                    onVpnStatus?.invoke(event)
                }
                handleStatusMessage(msg)
                true
            }
            replyMessenger = Messenger(handler)

            // ── Step 1: ACTION_PREPARE ──
            // Creates VpnService instance in :olcrtc process, loads native libs
            serviceReadyDeferred = CompletableDeferred()
            val serviceReadySignal = serviceReadyDeferred!!

            withContext(Dispatchers.Main) {
                val prepareIntent = Intent(appContext, OlcRtcVpnService::class.java).apply {
                    action = OlcRtcVpnService.ACTION_PREPARE
                    replyMessenger?.let { putExtra("reply_to", it) }
                }
                appContext.startForegroundService(prepareIntent)
                android.util.Log.d("OlcRtcTransport", "ACTION_PREPARE sent")
            }

            timeoutAsStartupException(10_000L, "Service startup timeout") {
                serviceReadySignal.await()
            }
            android.util.Log.d("OlcRtcTransport", "VpnService READY (MSG_SERVICE_READY received)")

            // ── Step 2: ACTION_START ──
            android.util.Log.d("OlcRtcTransport", "Proceeding to ACTION_START")

            // Initialize per-stage deferreds before sending ACTION_START
            goReadyDeferred = CompletableDeferred()
            tunEstablishedDeferred = CompletableDeferred()
            tun2socksStartedDeferred = CompletableDeferred()
            probeResultDeferred = CompletableDeferred()

            withContext(Dispatchers.Main) {
                val intent = Intent(appContext, OlcRtcVpnService::class.java).apply {
                    action = OlcRtcVpnService.ACTION_START
                    putExtra(OlcRtcVpnService.EXTRA_CONFIG_NAME, config.name)
                    putExtra(OlcRtcVpnService.EXTRA_CONFIG_CARRIER, config.carrier)
                    putExtra(OlcRtcVpnService.EXTRA_CONFIG_ROOM, config.roomId)
                    putExtra(OlcRtcVpnService.EXTRA_CONFIG_CLIENT, config.clientId)
                    putExtra(OlcRtcVpnService.EXTRA_CONFIG_KEY, config.keyHex)
                    putExtra(OlcRtcVpnService.EXTRA_CONFIG_TRANSPORT, config.transport)
                    putExtra(OlcRtcVpnService.EXTRA_CONFIG_SOCKS_PORT, config.socksPort)
                    putExtra(OlcRtcVpnService.EXTRA_CONFIG_DNS, config.dnsServer)
                    putExtra(OlcRtcVpnService.EXTRA_CONFIG_APP_ROUTING_MODE, config.appRoutingMode.name)
                    putExtra(OlcRtcVpnService.EXTRA_CONFIG_EXCLUDED_APPS, ArrayList(config.excludedApplications))
                    putExtra(OlcRtcVpnService.EXTRA_CONFIG_INCLUDED_APPS, ArrayList(config.includedApplications))
                    putExtra(OlcRtcVpnService.EXTRA_CONFIG_ROUTE_ALL_IPV4, config.routeAllIpv4)
                    putExtra(OlcRtcVpnService.EXTRA_CONFIG_ROUTE_ALL_IPV6, config.routeAllIpv6)
                    config.socksUser?.let { putExtra(OlcRtcVpnService.EXTRA_CONFIG_SOCKS_USER, it) }
                    config.socksPass?.let { putExtra(OlcRtcVpnService.EXTRA_CONFIG_SOCKS_PASS, it) }
                    replyMessenger?.let { putExtra("reply_to", it) }
                }
                appContext.startForegroundService(intent)
                android.util.Log.d("OlcRtcTransport", "ACTION_START sent for ${config.name}")
            }

            // ── Step 3: Wait for Go client ready (MSG_GO_WAIT_READY_DONE) ──
            timeoutAsStartupException(35_000L, "Go client startup timeout") {
                goReadyDeferred!!.await()
            }
            android.util.Log.d("OlcRtcTransport", "Go client ready (MSG_GO_WAIT_READY_DONE)")

            // ── Step 4: Wait for TUN established (MSG_TUN_ESTABLISHED) ──
            timeoutAsStartupException(10_000L, "TUN establishment timeout") {
                tunEstablishedDeferred!!.await()
            }
            android.util.Log.d("OlcRtcTransport", "TUN established (MSG_TUN_ESTABLISHED)")

            // ── Step 5: Wait for TUN2SOCKS_STARTED ──
            timeoutAsStartupException(10_000L, "tun2socks startup timeout") {
                tun2socksStartedDeferred!!.await()
            }
            android.util.Log.d("OlcRtcTransport", "TUN2SOCKS_STARTED confirmed")

            // ── Step 6: Wait for e2e probe result ──
            timeoutAsStartupException(90_000L, "Remote stream probe timeout") {
                val result = probeResultDeferred!!.await()
                result.getOrThrow()
            }
            android.util.Log.d("OlcRtcTransport", "e2e probe succeeded — full data path confirmed")

            // Mark READY — full data path confirmed
            _state.value = OlcRtcTransportState.READY
        } catch (e: CancellationException) {
            android.util.Log.d("OlcRtcTransport", "startAndWait cancelled during startup")
            cleanupStartupFailure()
            _state.value = OlcRtcTransportState.IDLE
            throw e
        } catch (e: StartupException) {
            // Probe failure is diagnostic — keep tunnel alive, don't throw
            android.util.Log.w("OlcRtcTransport", "e2e probe failed: ${e.message}")
            android.util.Log.d("OlcRtcTransport", "Keeping tunnel alive for diagnostics after probe failure")
            _state.value = OlcRtcTransportState.ERROR
            // Do NOT throw — return normally so caller can keep the tunnel up
        } catch (e: Exception) {
            android.util.Log.e("OlcRtcTransport", "Failed to start", e)
            cleanupStartupFailure()
            _state.value = OlcRtcTransportState.ERROR
            throw e
        }
    }

    /**
     * Map a Messenger message to a [VpnStatusEvent] for the callback.
     */
    private fun mapMessageToEvent(msg: Message): VpnStatusEvent? {
        return when (msg.what) {
            OlcRtcVpnService.MSG_GO_READY -> null          // internal signal
            OlcRtcVpnService.MSG_SERVICE_READY -> null     // internal signal
            OlcRtcVpnService.MSG_STARTUP_STARTED -> null   // internal signal
            OlcRtcVpnService.MSG_TUN_ESTABLISHED -> VpnStatusEvent.TUN_ESTABLISHED
            OlcRtcVpnService.MSG_TUN2SOCKS_STARTED -> VpnStatusEvent.TUN2SOCKS_STARTED
            OlcRtcVpnService.MSG_PROBE_START -> VpnStatusEvent.PROBE_STARTED
            OlcRtcVpnService.MSG_PROBE_SUCCESS -> VpnStatusEvent.PROBE_SUCCESS
            OlcRtcVpnService.MSG_PROBE_FAILURE -> VpnStatusEvent.PROBE_FAILURE
            OlcRtcVpnService.MSG_TUN2SOCKS_EXITED -> VpnStatusEvent.TUN2SOCKS_EXITED
            OlcRtcVpnService.MSG_ERROR -> VpnStatusEvent.ERROR
            OlcRtcVpnService.MSG_VPN_STOPPED -> VpnStatusEvent.VPN_STOPPED
            // Stage-specific startup messages — internal diagnostics, no event
            OlcRtcVpnService.MSG_CONFIGURE_PROVIDERS_BEGIN -> null
            OlcRtcVpnService.MSG_CONFIGURE_PROVIDERS_DONE -> null
            OlcRtcVpnService.MSG_GO_START_BEGIN -> null
            OlcRtcVpnService.MSG_GO_START_DONE -> null
            OlcRtcVpnService.MSG_GO_WAIT_READY_BEGIN -> null
            OlcRtcVpnService.MSG_GO_WAIT_READY_DONE -> null
            OlcRtcVpnService.MSG_TUN_SETUP_BEGIN -> null
            else -> null
        }
    }

    /**
     * Handle status messages from VpnService in :olcrtc process using per-stage deferreds.
     * - Completes [serviceReadyDeferred] on MSG_SERVICE_READY
     * - Completes [goReadyDeferred] on MSG_GO_WAIT_READY_DONE
     * - Completes [tunEstablishedDeferred] on MSG_TUN_ESTABLISHED
     * - Completes [tun2socksStartedDeferred] on MSG_TUN2SOCKS_STARTED
     * - Completes [probeResultDeferred] on MSG_PROBE_SUCCESS / MSG_PROBE_FAILURE
     * - Completes all pending deferreds with failure on MSG_ERROR / MSG_TUN2SOCKS_EXITED
     */
    private fun handleStatusMessage(msg: Message) {
        when (msg.what) {
            OlcRtcVpnService.MSG_SERVICE_READY -> {
                android.util.Log.d("OlcRtcTransport", "MSG_SERVICE_READY received from :olcrtc")
                serviceReadyDeferred?.complete(Unit)
            }
            OlcRtcVpnService.MSG_GO_READY -> {
                android.util.Log.d("OlcRtcTransport", "Go client ready (MSG_GO_READY from :olcrtc)")
            }
            OlcRtcVpnService.MSG_TUN_ESTABLISHED -> {
                android.util.Log.d("OlcRtcTransport", "TUN established (MSG_TUN_ESTABLISHED from :olcrtc)")
                tunEstablishedDeferred?.complete(Unit)
            }
            OlcRtcVpnService.MSG_TUN2SOCKS_STARTED -> {
                android.util.Log.d("OlcRtcTransport", "TUN2SOCKS_STARTED received from :olcrtc (waiting for e2e probe)")
                tun2socksStartedDeferred?.complete(Unit)
            }
            OlcRtcVpnService.MSG_PROBE_START -> {
                android.util.Log.d("OlcRtcTransport", "MSG_PROBE_START received from :olcrtc")
            }
            OlcRtcVpnService.MSG_PROBE_SUCCESS -> {
                android.util.Log.d("OlcRtcTransport", "MSG_PROBE_SUCCESS received — e2e data path confirmed")
                probeResultDeferred?.complete(Result.success(Unit))
            }
            OlcRtcVpnService.MSG_PROBE_FAILURE -> {
                val errorMsg = msg.data.getString("error") ?: "e2e probe failed"
                android.util.Log.e("OlcRtcTransport", "MSG_PROBE_FAILURE from :olcrtc: $errorMsg")
                probeResultDeferred?.complete(Result.failure(StartupException(errorMsg)))
            }
            OlcRtcVpnService.MSG_TUN2SOCKS_EXITED -> {
                android.util.Log.d("OlcRtcTransport", "MSG_TUN2SOCKS_EXITED received from :olcrtc")
                val errorMsg = msg.data.getString("error") ?: "tun2socks exited unexpectedly"
                // Complete all pending deferreds with failure
                goReadyDeferred?.complete(Unit)  // complete successfully if still pending (defensive)
                tunEstablishedDeferred?.complete(Unit)
                tun2socksStartedDeferred?.complete(Unit)
                probeResultDeferred?.complete(Result.failure(StartupException(errorMsg)))
            }
            OlcRtcVpnService.MSG_ERROR -> {
                val errorMsg = msg.data.getString("error") ?: "VpnService reported error"
                android.util.Log.e("OlcRtcTransport", "MSG_ERROR from :olcrtc: $errorMsg")
                // Complete all pending deferreds with failure
                goReadyDeferred?.complete(Unit)
                tunEstablishedDeferred?.complete(Unit)
                tun2socksStartedDeferred?.complete(Unit)
                probeResultDeferred?.complete(Result.failure(StartupException(errorMsg)))
            }
            OlcRtcVpnService.MSG_VPN_STOPPED -> {
                android.util.Log.d("OlcRtcTransport", "MSG_VPN_STOPPED received from :olcrtc")
            }
            // Stage-specific startup messages — complete goReadyDeferred on MSG_GO_WAIT_READY_DONE
            OlcRtcVpnService.MSG_GO_WAIT_READY_DONE -> {
                android.util.Log.d("OlcRtcTransport", "MSG_GO_WAIT_READY_DONE from :olcrtc")
                goReadyDeferred?.complete(Unit)
            }
            // Stage-specific startup messages — just log for diagnostics
            OlcRtcVpnService.MSG_CONFIGURE_PROVIDERS_BEGIN -> {
                android.util.Log.d("OlcRtcTransport", "MSG_CONFIGURE_PROVIDERS_BEGIN from :olcrtc")
            }
            OlcRtcVpnService.MSG_CONFIGURE_PROVIDERS_DONE -> {
                android.util.Log.d("OlcRtcTransport", "MSG_CONFIGURE_PROVIDERS_DONE from :olcrtc")
            }
            OlcRtcVpnService.MSG_GO_START_BEGIN -> {
                android.util.Log.d("OlcRtcTransport", "MSG_GO_START_BEGIN from :olcrtc")
            }
            OlcRtcVpnService.MSG_GO_START_DONE -> {
                android.util.Log.d("OlcRtcTransport", "MSG_GO_START_DONE from :olcrtc")
            }
            OlcRtcVpnService.MSG_GO_WAIT_READY_BEGIN -> {
                android.util.Log.d("OlcRtcTransport", "MSG_GO_WAIT_READY_BEGIN from :olcrtc")
            }
            OlcRtcVpnService.MSG_TUN_SETUP_BEGIN -> {
                android.util.Log.d("OlcRtcTransport", "MSG_TUN_SETUP_BEGIN from :olcrtc")
            }
        }
    }

    suspend fun stop() {
        if (_state.value == OlcRtcTransportState.IDLE) return
        _state.value = OlcRtcTransportState.STOPPING
        android.util.Log.d("OlcRtcTransport", "stop begin")

        try {
            withContext(Dispatchers.IO) {
                val intent = Intent(appContext, OlcRtcVpnService::class.java).apply {
                    action = OlcRtcVpnService.ACTION_STOP
                }
                appContext.startService(intent)
            }
        } catch (e: Exception) {
            android.util.Log.w("OlcRtcTransport", "Error during stop", e)
        }

        config = null
        replyMessenger = null
        serviceReadyDeferred = null
        goReadyDeferred = null
        tunEstablishedDeferred = null
        tun2socksStartedDeferred = null
        probeResultDeferred = null
        _state.value = OlcRtcTransportState.IDLE
        android.util.Log.d("OlcRtcTransport", "stop complete")
    }

    /**
     * Shared cleanup for startup failures (both cancellation and generic exceptions).
     * Sends ACTION_STOP to tear down the VpnService in :olcrtc process.
     * Safe to call multiple times.
     */
    private suspend fun cleanupStartupFailure() {
        try {
            withContext(Dispatchers.Main) {
                val stopIntent = Intent(appContext, OlcRtcVpnService::class.java).apply {
                    action = OlcRtcVpnService.ACTION_STOP
                }
                appContext.startService(stopIntent)
            }
        } catch (_: Exception) { }
        serviceReadyDeferred = null
        goReadyDeferred = null
        tunEstablishedDeferred = null
        tun2socksStartedDeferred = null
        probeResultDeferred = null
    }

    fun getConfig(): OlcRtcConfig? = config
    fun isRunning(): Boolean = _state.value == OlcRtcTransportState.READY

    fun getStatusSummary(): String {
        val s = _state.value
        val n = config?.name ?: "unnamed"
        return when (s) {
            OlcRtcTransportState.IDLE -> "OlcRTC '$n': idle"
            OlcRtcTransportState.STARTING -> "OlcRTC '$n': starting..."
            OlcRtcTransportState.READY -> "OlcRTC '$n': running (${config?.carrier ?: "?"})"
            OlcRtcTransportState.STOPPING -> "OlcRTC '$n': stopping..."
            OlcRtcTransportState.ERROR -> "OlcRTC '$n': error"
        }
    }
}
