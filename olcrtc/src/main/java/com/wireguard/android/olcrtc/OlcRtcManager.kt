package com.wireguard.android.olcrtc

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.cancellation.CancellationException

enum class OlcRtcConnectionState {
    DISCONNECTED, CONNECTING, LOCAL_READY, VERIFYING_REMOTE, CONNECTED, RECONNECTING, DISCONNECTING, ERROR;

    /** A tunnel exists (or is being built) and holds the VPN slot. */
    val isActive: Boolean get() = this != DISCONNECTED && this != ERROR

    val isStarting: Boolean get() = this == CONNECTING || this == LOCAL_READY || this == VERIFYING_REMOTE
}

/**
 * Main-process facade for the OlcRTC tunnel. The tunnel itself lives in [OlcRtcVpnService]
 * (`:olcrtc` process), which reconnects on its own; this object mirrors its state for the UI.
 */
object OlcRtcManager {
    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutex = Mutex()

    /**
     * Callback invoked before connect(). The host app (ui module) sets this
     * to stop active WireGuard tunnels, preventing TUN fd conflicts.
     */
    var onBeforeConnect: (suspend () -> Unit)? = null

    private var transport: OlcRtcTransport? = null
    private var config: OlcRtcConfig? = null
    private var connectJob: Job? = null

    private val _vpnStatus = MutableStateFlow<VpnStatusEvent?>(null)
    /** Observes lifecycle events from [OlcRtcVpnService]. */
    val vpnStatus: StateFlow<VpnStatusEvent?> = _vpnStatus.asStateFlow()

    private val _connectionState = MutableStateFlow(OlcRtcConnectionState.DISCONNECTED)
    val connectionState: StateFlow<OlcRtcConnectionState> = _connectionState.asStateFlow()

    private val _currentTunnelName = MutableStateFlow<String?>(null)
    /** Name of the tunnel that is active, starting, or last failed (so the UI can show the error). */
    val currentTunnelName: StateFlow<String?> = _currentTunnelName.asStateFlow()

    private val _errorReason = MutableStateFlow<String?>(null)
    /** Error text in ERROR state, or the reconnect reason in RECONNECTING state. */
    val errorReason: StateFlow<String?> = _errorReason.asStateFlow()

    /**
     * Start connecting asynchronously. Non-blocking — returns immediately.
     * The connection state is tracked via [connectionState] flow.
     *
     * - While a connect is in progress, further requests are ignored.
     * - If already connected to the same tunnel, the request is ignored.
     * - Otherwise the current tunnel (if any) is stopped first, then the new one starts.
     */
    fun connect(appContext: Context, cfg: OlcRtcConfig) {
        val currentState = _connectionState.value
        if (currentState.isStarting) {
            android.util.Log.d("OlcRtcManager", "connect ignored: already connecting (${_currentTunnelName.value})")
            return
        }
        if ((currentState == OlcRtcConnectionState.CONNECTED || currentState == OlcRtcConnectionState.RECONNECTING) &&
            _currentTunnelName.value == cfg.name
        ) {
            android.util.Log.d("OlcRtcManager", "connect ignored: ${cfg.name} is already up")
            return
        }

        // Mark CONNECTING synchronously so rapid taps are ignored before the job runs.
        _connectionState.value = OlcRtcConnectionState.CONNECTING
        _currentTunnelName.value = cfg.name
        _errorReason.value = null

        val previous = connectJob
        connectJob = managerScope.launch {
            previous?.cancelAndJoin()
            mutex.withLock {
                connectInternal(appContext.applicationContext ?: appContext, cfg)
            }
        }
    }

    /**
     * Stop only the transport without touching public state (connectionState, tunnelName).
     */
    private suspend fun cleanupOldTransport() {
        val t = transport
        transport = null
        config = null
        t?.stop()
    }

    private suspend fun connectInternal(appContext: Context, cfg: OlcRtcConfig) {
        android.util.Log.d("OlcRtcManager", "connectInternal begin: ${cfg.name}")
        _connectionState.value = OlcRtcConnectionState.CONNECTING
        _currentTunnelName.value = cfg.name
        _errorReason.value = null

        try {
            // Let host app stop WireGuard tunnels before we claim the TUN
            onBeforeConnect?.invoke()

            // Stop any previous OlcRTC transport cleanly — doesn't reset public state
            cleanupOldTransport()

            config = cfg
            val newTransport = OlcRtcTransport(appContext)
            transport = newTransport
            newTransport.startAndWait(cfg) { event, reason ->
                if (transport === newTransport) onTransportEvent(event, reason)
            }

            _errorReason.value = null
            _connectionState.value = OlcRtcConnectionState.CONNECTED
            android.util.Log.d("OlcRtcManager", "CONNECTED: ${cfg.name}")
        } catch (e: CancellationException) {
            android.util.Log.d("OlcRtcManager", "connectInternal cancelled, cleaning up")
            withContext(NonCancellable) { cleanupOldTransport() }
            _connectionState.value = OlcRtcConnectionState.DISCONNECTED
            _currentTunnelName.value = null
            throw e
        } catch (e: Throwable) {
            android.util.Log.e("OlcRtcManager", "connectInternal failed: ${e.message}")
            cleanupOldTransport()
            _errorReason.value = e.message ?: "Connection failed"
            _connectionState.value = OlcRtcConnectionState.ERROR
            _currentTunnelName.value = cfg.name  // keep the tunnel name so the UI shows which one failed
        }
    }

    /** Runtime events from the service (main thread). */
    private fun onTransportEvent(event: VpnStatusEvent, reason: String?) {
        _vpnStatus.value = event
        val state = _connectionState.value
        when (event) {
            VpnStatusEvent.TUN2SOCKS_STARTED ->
                if (state == OlcRtcConnectionState.CONNECTING) _connectionState.value = OlcRtcConnectionState.LOCAL_READY
            VpnStatusEvent.PROBE_STARTED ->
                if (state.isStarting) _connectionState.value = OlcRtcConnectionState.VERIFYING_REMOTE
            VpnStatusEvent.RECONNECTING ->
                if (state == OlcRtcConnectionState.CONNECTED || state == OlcRtcConnectionState.RECONNECTING) {
                    _errorReason.value = reason
                    _connectionState.value = OlcRtcConnectionState.RECONNECTING
                }
            VpnStatusEvent.RECONNECTED, VpnStatusEvent.PROBE_SUCCESS ->
                if (state == OlcRtcConnectionState.RECONNECTING) {
                    _errorReason.value = null
                    _connectionState.value = OlcRtcConnectionState.CONNECTED
                }
            VpnStatusEvent.VPN_STOPPED, VpnStatusEvent.PROCESS_DIED ->
                // During startup, startAndWait() reports failures itself.
                if (state == OlcRtcConnectionState.CONNECTED || state == OlcRtcConnectionState.RECONNECTING) {
                    onTunnelEndedUnexpectedly(reason)
                }
            else -> Unit
        }
    }

    private fun onTunnelEndedUnexpectedly(reason: String?) {
        android.util.Log.w("OlcRtcManager", "Tunnel ended: ${reason ?: "stopped by user"}")
        val t = transport
        transport = null
        config = null
        t?.release()
        if (reason == null) {
            // Stopped from the notification: a normal disconnect.
            _errorReason.value = null
            _connectionState.value = OlcRtcConnectionState.DISCONNECTED
            _currentTunnelName.value = null
        } else {
            _errorReason.value = reason
            _connectionState.value = OlcRtcConnectionState.ERROR
        }
    }

    private suspend fun disconnectInternal() {
        try {
            cleanupOldTransport()
        } catch (e: Exception) {
            android.util.Log.e("OlcRtcManager", "cleanupOldTransport failed during disconnect", e)
        }
        _errorReason.value = null
        _connectionState.value = OlcRtcConnectionState.DISCONNECTED
        _currentTunnelName.value = null
    }

    fun disconnect() {
        connectJob?.cancel()
        if (_connectionState.value == OlcRtcConnectionState.DISCONNECTED && transport == null) return
        // Set DISCONNECTING immediately so UI shows "Disconnecting…" during cleanup.
        _connectionState.value = OlcRtcConnectionState.DISCONNECTING
        managerScope.launch {
            mutex.withLock {
                disconnectInternal()
            }
        }
    }

    /**
     * Disconnect and suspend until the OlcRTC VPN interface is gone. Used before
     * bringing up a WireGuard tunnel, which needs the VPN slot.
     */
    suspend fun disconnectAndWait() {
        if (!_connectionState.value.isActive && transport == null) return
        connectJob?.cancelAndJoin()
        withContext(Dispatchers.Main.immediate) {
            _connectionState.value = OlcRtcConnectionState.DISCONNECTING
        }
        mutex.withLock { disconnectInternal() }
    }

    /**
     * Re-attach to a tunnel that is still running in the `:olcrtc` process after the
     * main process was restarted. Safe to call at app start.
     */
    fun attachToRunningService(appContext: Context) {
        managerScope.launch {
            mutex.withLock {
                if (transport != null || _connectionState.value != OlcRtcConnectionState.DISCONNECTED) return@withLock
                val t = OlcRtcTransport(appContext.applicationContext ?: appContext)
                transport = t
                val snapshot = try {
                    t.attach { event, reason -> if (transport === t) onTransportEvent(event, reason) }
                } catch (e: Exception) {
                    android.util.Log.w("OlcRtcManager", "attach failed", e)
                    null
                }
                if (snapshot == null) {
                    if (transport === t) transport = null
                    return@withLock
                }
                android.util.Log.d("OlcRtcManager", "Attached to running OlcRTC '${snapshot.tunnelName}' phase=${snapshot.phase}")
                _currentTunnelName.value = snapshot.tunnelName
                _connectionState.value = when (snapshot.phase) {
                    OlcRtcVpnService.PHASE_RECONNECTING -> OlcRtcConnectionState.RECONNECTING
                    // Mid-startup: the remaining startup events are handled as runtime events.
                    OlcRtcVpnService.PHASE_STARTING, OlcRtcVpnService.PHASE_VERIFYING -> OlcRtcConnectionState.RECONNECTING
                    else -> OlcRtcConnectionState.CONNECTED
                }
            }
        }
    }

    fun getConfig(): OlcRtcConfig? = config
}
