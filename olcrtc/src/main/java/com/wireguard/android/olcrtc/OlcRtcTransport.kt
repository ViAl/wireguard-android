package com.wireguard.android.olcrtc

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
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
    /** e2e data-path probe failed (the service stops the VPN) */
    PROBE_FAILURE,
    /** tun2socks exited (the service stops the VPN) */
    TUN2SOCKS_EXITED,
    /** VPN service stopped; reason != null means it was not requested by the user */
    VPN_STOPPED,
    /** An error occurred */
    ERROR,
    /** Go session dropped; the service is reconnecting while holding traffic in the TUN */
    RECONNECTING,
    /** Go session restored after [RECONNECTING] */
    RECONNECTED,
    /** The :olcrtc process died (crash or killed by the system) */
    PROCESS_DIED,
}

class StartupException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Current state of a running [OlcRtcVpnService], used to re-attach after the main process restarts. */
data class ServiceSnapshot(val phase: Int, val tunnelName: String?)

typealias VpnStatusListener = (event: VpnStatusEvent, reason: String?) -> Unit

/**
 * IPC client for [OlcRtcVpnService] in the `:olcrtc` process.
 *
 * Commands go via Intents (PREPARE/START) and the bound Messenger (stop, register).
 * Status comes back via a reply [Messenger]. The service is also bound (without
 * BIND_AUTO_CREATE) so that the death of the `:olcrtc` process is noticed.
 *
 * The main process never loads libgojni.so and never calls `mobile.Mobile.*`.
 */
class OlcRtcTransport(private val appContext: Context) {

    private val _state = MutableStateFlow(OlcRtcTransportState.IDLE)
    val state: StateFlow<OlcRtcTransportState> = _state.asStateFlow()

    private var config: OlcRtcConfig? = null
    @Volatile private var listener: VpnStatusListener? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val replyMessenger = Messenger(Handler(Looper.getMainLooper()) { msg ->
        handleStatusMessage(msg)
        true
    })

    // ── Binding ──
    private var serviceMessenger: Messenger? = null
    private var bound = false
    private var snapshotDeferred = CompletableDeferred<ServiceSnapshot>()

    // ── Startup stages ──
    private var serviceReadyDeferred: CompletableDeferred<Unit>? = null
    private var goReadyDeferred: CompletableDeferred<Unit>? = null
    private var tunEstablishedDeferred: CompletableDeferred<Unit>? = null
    private var tun2socksStartedDeferred: CompletableDeferred<Unit>? = null
    private var probeResultDeferred: CompletableDeferred<Unit>? = null
    private var stoppedDeferred: CompletableDeferred<String?>? = null
    /** The service reported VPN_STOPPED for the current session: a later disconnect is not a crash. */
    @Volatile private var vpnStoppedSeen = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val messenger = binder?.let { Messenger(it) } ?: return
            mainHandler.removeCallbacks(startupCrashCheck)
            serviceMessenger = messenger
            try {
                messenger.send(Message.obtain(null, OlcRtcVpnService.MSG_REGISTER_CLIENT).apply {
                    replyTo = replyMessenger
                })
            } catch (e: Exception) {
                android.util.Log.w(TAG, "register with service failed", e)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            // Called both when the service is destroyed normally (our binding has no
            // BIND_AUTO_CREATE) and when the :olcrtc process dies. Only the latter, without a
            // prior VPN_STOPPED, is a crash.
            serviceMessenger = null
            if (vpnStoppedSeen || _state.value == OlcRtcTransportState.STOPPING ||
                _state.value == OlcRtcTransportState.IDLE
            ) {
                android.util.Log.d(TAG, "OlcRTC service disconnected after stop")
                return
            }
            if (_state.value == OlcRtcTransportState.STARTING) {
                // During startup the previous session's service instance may just have been
                // destroyed while PREPARE creates a new one: a crash only if it does not come back.
                mainHandler.removeCallbacks(startupCrashCheck)
                mainHandler.postDelayed(startupCrashCheck, STARTUP_RECONNECT_GRACE_MS)
                return
            }
            onProcessDied()
        }

        override fun onBindingDied(name: ComponentName?) {
            // The binding will never reconnect (e.g. package update). Rebind if still needed.
            android.util.Log.w(TAG, "OlcRTC binding died")
            onServiceDisconnected(name)
            unbind()
            if (_state.value == OlcRtcTransportState.STARTING || _state.value == OlcRtcTransportState.READY) {
                ensureBound()
            }
        }
    }

    private val startupCrashCheck = Runnable {
        if (serviceMessenger == null && !vpnStoppedSeen) onProcessDied()
    }

    private fun onProcessDied() {
        android.util.Log.w(TAG, ":olcrtc process died")
        val reason = "OlcRTC VPN process stopped unexpectedly"
        failPendingStartup(reason)
        stoppedDeferred?.complete(reason)
        if (_state.value == OlcRtcTransportState.READY) {
            _state.value = OlcRtcTransportState.ERROR
            listener?.invoke(VpnStatusEvent.PROCESS_DIED, reason)
        }
    }

    companion object {
        private const val TAG = "OlcRtcTransport"
        private const val STARTUP_RECONNECT_GRACE_MS = 3_000L
    }

    private suspend fun <T> stage(timeoutMs: Long, message: String, block: suspend () -> T): T = try {
        withTimeout(timeoutMs) { block() }
    } catch (e: TimeoutCancellationException) {
        throw StartupException(message, e)
    }

    /**
     * Start the tunnel and return once the full data path is verified.
     * Throws [StartupException] (or another exception) on any failure; in that case the
     * service has been told to stop and nothing is left running.
     *
     * [onEvent] keeps receiving runtime events (RECONNECTING, VPN_STOPPED, …) after this returns,
     * until [stop] or [release] is called.
     */
    suspend fun startAndWait(config: OlcRtcConfig, onEvent: VpnStatusListener? = null) {
        this.config = config
        listener = onEvent
        vpnStoppedSeen = false
        _state.value = OlcRtcTransportState.STARTING

        try {
            withContext(Dispatchers.Main) { ensureBound() }

            // A session may still be running (e.g. the main process was restarted). Stop it first.
            if (isServiceRunning()) {
                val snapshot = withTimeoutOrNull(2_000) { snapshotDeferred.await() }
                if (snapshot != null && snapshot.phase != OlcRtcVpnService.PHASE_IDLE) {
                    android.util.Log.d(TAG, "Stopping previous OlcRTC session '${snapshot.tunnelName}'")
                    requestStopAndWait(8_000)
                }
            }

            vpnStoppedSeen = false
            serviceReadyDeferred = CompletableDeferred()
            goReadyDeferred = CompletableDeferred()
            tunEstablishedDeferred = CompletableDeferred()
            tun2socksStartedDeferred = CompletableDeferred()
            probeResultDeferred = CompletableDeferred()

            // ── PREPARE: creates the service in :olcrtc, loads native libs, goes foreground ──
            withContext(Dispatchers.Main) {
                ContextCompat.startForegroundService(appContext, Intent(appContext, OlcRtcVpnService::class.java).apply {
                    action = OlcRtcVpnService.ACTION_PREPARE
                    putExtra(OlcRtcVpnService.EXTRA_REPLY_TO, replyMessenger)
                })
            }
            stage(10_000, "OlcRTC service did not start") { serviceReadyDeferred!!.await() }

            // ── START ──
            withContext(Dispatchers.Main) {
                ContextCompat.startForegroundService(appContext, buildStartIntent(config))
            }
            stage(35_000, "OlcRTC server did not answer (session start timeout)") { goReadyDeferred!!.await() }
            stage(10_000, "VPN interface setup timeout") { tunEstablishedDeferred!!.await() }
            stage(10_000, "tun2socks startup timeout") { tun2socksStartedDeferred!!.await() }
            stage(90_000, "Remote data path check timeout") { probeResultDeferred!!.await() }

            _state.value = OlcRtcTransportState.READY
        } catch (e: CancellationException) {
            android.util.Log.d(TAG, "startAndWait cancelled")
            withContext(kotlinx.coroutines.NonCancellable) { cleanupStartupFailure() }
            _state.value = OlcRtcTransportState.IDLE
            throw e
        } catch (e: Exception) {
            android.util.Log.e(TAG, "Failed to start: ${e.message}")
            cleanupStartupFailure()
            _state.value = OlcRtcTransportState.ERROR
            throw e
        } finally {
            serviceReadyDeferred = null
            goReadyDeferred = null
            tunEstablishedDeferred = null
            tun2socksStartedDeferred = null
            probeResultDeferred = null
        }
    }

    /**
     * Attach to an already running service (after the main process was restarted).
     * Returns the service state, or null if no OlcRTC session is running (then the
     * transport is released and must not be used).
     */
    suspend fun attach(onEvent: VpnStatusListener): ServiceSnapshot? {
        if (!isServiceRunning()) return null
        listener = onEvent
        vpnStoppedSeen = false
        withContext(Dispatchers.Main) { ensureBound() }
        val snapshot = withTimeoutOrNull(3_000) { snapshotDeferred.await() }
        if (snapshot == null || snapshot.phase == OlcRtcVpnService.PHASE_IDLE ||
            snapshot.phase == OlcRtcVpnService.PHASE_STOPPING
        ) {
            release()
            return null
        }
        _state.value = OlcRtcTransportState.READY
        return snapshot
    }

    private fun buildStartIntent(config: OlcRtcConfig) =
        Intent(appContext, OlcRtcVpnService::class.java).apply {
            action = OlcRtcVpnService.ACTION_START
            putExtra(OlcRtcVpnService.EXTRA_CONFIG_NAME, config.name)
            putExtra(OlcRtcVpnService.EXTRA_CONFIG_CARRIER, config.carrier)
            putExtra(OlcRtcVpnService.EXTRA_CONFIG_ROOM, config.roomId)
            putExtra(OlcRtcVpnService.EXTRA_CONFIG_CLIENT, config.clientId)
            putExtra(OlcRtcVpnService.EXTRA_CONFIG_KEY, config.keyHex)
            putExtra(OlcRtcVpnService.EXTRA_CONFIG_TRANSPORT, config.transport)
            putExtra(OlcRtcVpnService.EXTRA_CONFIG_SOCKS_PORT, config.socksPort)
            putExtra(OlcRtcVpnService.EXTRA_CONFIG_DNS, config.dnsServer)
            putExtra(OlcRtcVpnService.EXTRA_CONFIG_VP8_FPS, config.vp8Fps)
            putExtra(OlcRtcVpnService.EXTRA_CONFIG_VP8_BATCH, config.vp8BatchSize)
            putExtra(OlcRtcVpnService.EXTRA_CONFIG_APP_ROUTING_MODE, config.appRoutingMode.name)
            putStringArrayListExtra(OlcRtcVpnService.EXTRA_CONFIG_EXCLUDED_APPS, ArrayList(config.excludedApplications))
            putStringArrayListExtra(OlcRtcVpnService.EXTRA_CONFIG_INCLUDED_APPS, ArrayList(config.includedApplications))
            putExtra(OlcRtcVpnService.EXTRA_CONFIG_ROUTE_ALL_IPV4, config.routeAllIpv4)
            putExtra(OlcRtcVpnService.EXTRA_CONFIG_ROUTE_ALL_IPV6, config.routeAllIpv6)
            config.socksUser?.let { putExtra(OlcRtcVpnService.EXTRA_CONFIG_SOCKS_USER, it) }
            config.socksPass?.let { putExtra(OlcRtcVpnService.EXTRA_CONFIG_SOCKS_PASS, it) }
            config.subscriptionUrl?.let { putExtra(OlcRtcVpnService.EXTRA_CONFIG_SUBSCRIPTION, it) }
            putExtra(OlcRtcVpnService.EXTRA_REPLY_TO, replyMessenger)
        }

    private fun handleStatusMessage(msg: Message) {
        val error = msg.data?.getString(OlcRtcVpnService.KEY_ERROR)
        when (msg.what) {
            OlcRtcVpnService.MSG_SERVICE_READY -> serviceReadyDeferred?.complete(Unit)
            OlcRtcVpnService.MSG_GO_WAIT_READY_DONE -> goReadyDeferred?.complete(Unit)
            OlcRtcVpnService.MSG_TUN_ESTABLISHED -> {
                tunEstablishedDeferred?.complete(Unit)
                listener?.invoke(VpnStatusEvent.TUN_ESTABLISHED, null)
            }
            OlcRtcVpnService.MSG_TUN2SOCKS_STARTED -> {
                tun2socksStartedDeferred?.complete(Unit)
                listener?.invoke(VpnStatusEvent.TUN2SOCKS_STARTED, null)
            }
            OlcRtcVpnService.MSG_PROBE_START -> listener?.invoke(VpnStatusEvent.PROBE_STARTED, null)
            OlcRtcVpnService.MSG_PROBE_SUCCESS -> {
                probeResultDeferred?.complete(Unit)
                listener?.invoke(VpnStatusEvent.PROBE_SUCCESS, null)
            }
            OlcRtcVpnService.MSG_PROBE_FAILURE -> {
                val reason = error ?: "Remote data path check failed"
                failPendingStartup(reason)
                listener?.invoke(VpnStatusEvent.PROBE_FAILURE, reason)
            }
            OlcRtcVpnService.MSG_ERROR -> {
                val reason = error ?: "OlcRTC service error"
                failPendingStartup(reason)
                listener?.invoke(VpnStatusEvent.ERROR, reason)
            }
            OlcRtcVpnService.MSG_TUN2SOCKS_EXITED -> {
                val reason = error ?: "tun2socks exited"
                failPendingStartup(reason)
                listener?.invoke(VpnStatusEvent.TUN2SOCKS_EXITED, reason)
            }
            OlcRtcVpnService.MSG_RECONNECTING -> listener?.invoke(VpnStatusEvent.RECONNECTING, error)
            OlcRtcVpnService.MSG_RECONNECTED -> listener?.invoke(VpnStatusEvent.RECONNECTED, null)
            OlcRtcVpnService.MSG_VPN_STOPPED -> {
                vpnStoppedSeen = true
                failPendingStartup(error ?: "OlcRTC VPN stopped")
                stoppedDeferred?.complete(error)
                if (_state.value == OlcRtcTransportState.READY) {
                    _state.value = if (error == null) OlcRtcTransportState.IDLE else OlcRtcTransportState.ERROR
                    listener?.invoke(VpnStatusEvent.VPN_STOPPED, error)
                }
            }
            OlcRtcVpnService.MSG_STATUS_SNAPSHOT -> {
                snapshotDeferred.complete(
                    ServiceSnapshot(msg.arg1, msg.data?.getString(OlcRtcVpnService.KEY_TUNNEL_NAME))
                )
            }
            else -> android.util.Log.v(TAG, "status message ${msg.what}")
        }
    }

    private fun failPendingStartup(reason: String) {
        val ex = StartupException(reason)
        listOf(serviceReadyDeferred, goReadyDeferred, tunEstablishedDeferred, tun2socksStartedDeferred, probeResultDeferred)
            .forEach { it?.completeExceptionally(ex) }
    }

    /** Stop the tunnel and wait (bounded) until the service reports it has torn down the VPN. */
    suspend fun stop() {
        if (_state.value == OlcRtcTransportState.IDLE && !bound) return
        _state.value = OlcRtcTransportState.STOPPING
        try {
            if (isServiceRunning()) requestStopAndWait(8_000)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "Error during stop", e)
        }
        config = null
        release()
        _state.value = OlcRtcTransportState.IDLE
    }

    /** Drop the listener and the binding without touching the service. */
    fun release() {
        listener = null
        mainHandler.post { unbind() }
    }

    private suspend fun requestStopAndWait(timeoutMs: Long) {
        val d = CompletableDeferred<String?>()
        stoppedDeferred = d
        withContext(Dispatchers.Main) { sendStop() }
        if (withTimeoutOrNull(timeoutMs) { d.await() } == null && !d.isCompleted) {
            android.util.Log.w(TAG, "OlcRTC service did not confirm stop within ${timeoutMs}ms")
        }
        stoppedDeferred = null
    }

    private fun sendStop() {
        val messenger = serviceMessenger
        if (messenger != null) {
            try {
                messenger.send(Message.obtain(null, OlcRtcVpnService.MSG_STOP_REQUEST))
                return
            } catch (e: Exception) {
                android.util.Log.w(TAG, "MSG_STOP_REQUEST failed, falling back to intent", e)
            }
        }
        try {
            appContext.startService(Intent(appContext, OlcRtcVpnService::class.java).apply {
                action = OlcRtcVpnService.ACTION_STOP
            })
        } catch (e: Exception) {
            android.util.Log.w(TAG, "ACTION_STOP failed", e)
        }
    }

    private suspend fun cleanupStartupFailure() {
        try {
            if (isServiceRunning()) requestStopAndWait(5_000)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "cleanup after failed start", e)
        }
    }

    private fun ensureBound() {
        if (bound) return
        snapshotDeferred = CompletableDeferred()
        bound = try {
            // No BIND_AUTO_CREATE: the binding neither creates nor keeps the service alive,
            // it only connects whenever the service exists and reports when its process dies.
            appContext.bindService(Intent(appContext, OlcRtcVpnService::class.java), connection, 0)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "bindService failed", e)
            false
        }
    }

    private fun unbind() {
        if (!bound) return
        bound = false
        serviceMessenger = null
        runCatching { appContext.unbindService(connection) }
    }

    private fun isServiceRunning(): Boolean {
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        return try {
            @Suppress("DEPRECATION")
            am.getRunningServices(Int.MAX_VALUE)
                ?.any { it.service.className == OlcRtcVpnService::class.java.name } == true
        } catch (e: Exception) {
            false
        }
    }

    fun getConfig(): OlcRtcConfig? = config
    fun isRunning(): Boolean = _state.value == OlcRtcTransportState.READY

    fun getStatusSummary(): String {
        val n = config?.name ?: "unnamed"
        return when (_state.value) {
            OlcRtcTransportState.IDLE -> "OlcRTC '$n': idle"
            OlcRtcTransportState.STARTING -> "OlcRTC '$n': starting..."
            OlcRtcTransportState.READY -> "OlcRTC '$n': running (${config?.carrier ?: "?"})"
            OlcRtcTransportState.STOPPING -> "OlcRTC '$n': stopping..."
            OlcRtcTransportState.ERROR -> "OlcRTC '$n': error"
        }
    }
}
