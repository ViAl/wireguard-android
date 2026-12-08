package com.wireguard.android.olcrtc

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import mobile.LogWriter
import mobile.Mobile
import mobile.SocketProtector

/**
 * VPN service for OlcRTC. Runs in the separate `:olcrtc` process so that the
 * gomobile Go runtime (libgojni.so) never shares a process with WireGuard's
 * libwg-go.so.
 *
 * This process is the source of truth for the tunnel. It reports progress and
 * runtime changes to [OlcRtcTransport] in the main process over [Messenger]:
 *
 *  startup:  SERVICE_READY → GO_WAIT_READY_DONE → TUN_ESTABLISHED → TUN2SOCKS_STARTED
 *            → PROBE_START → PROBE_SUCCESS | PROBE_FAILURE
 *  runtime:  RECONNECTING / RECONNECTED (Go session restarted, TUN kept up so nothing leaks)
 *  end:      VPN_STOPPED (always sent once the service has torn everything down;
 *            carries an "error" string when the stop was not requested by the user)
 */
class OlcRtcVpnService : VpnService() {

    // ── Tunnel state (main thread unless noted) ──
    private var vpnInterface: ParcelFileDescriptor? = null
    @Volatile private var isRunning = false          // TUN established
    @Volatile private var initPhase = false          // between PREPARE and teardown
    /** Set (atomically) for the whole teardown; see [stopVpn]. */
    private val stopping = AtomicBoolean(false)
    private val stopInProgress: Boolean get() = stopping.get()
    /** Bumped on every start and stop: work started for an older session must not touch the new one. */
    private val sessionGen = AtomicLong(0)
    /** A START that arrived while the previous session was still being torn down; run once teardown ends. */
    private var pendingStart: OlcRtcConfig? = null   // main thread
    /** startId of the latest onStartCommand; stopSelf(startId) never kills a newer start. */
    @Volatile private var lastStartId = 0
    @Volatile private var phase = PHASE_IDLE
    @Volatile private var currentConfig: OlcRtcConfig? = null
    @Volatile private var tunSession = 0L

    // ── tun2socks ──
    @Volatile private var tunThread: Thread? = null
    @Volatile private var tunThreadErrored = false
    @Volatile private var nativeBridgeLoaded = false
    @Volatile private var tun2socksStarted = false

    // ── Go client ──
    /** Single thread for Go start/restart so they never overlap. */
    private val goExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "OlcRTC-Go").also { it.isDaemon = true }
    }
    private val stopExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "OlcRTC-Stop").also { it.isDaemon = true }
    }
    @Volatile private var goClientStarted = false
    @Volatile private var goClientStarting = false
    private val protectFailed = AtomicBoolean(false)

    // ── Reconnect / health ──
    private val reconnectLock = Any()
    private var reconnectInProgress = false            // guarded by reconnectLock
    private var reconnectFuture: ScheduledFuture<*>? = null
    private var reconnectAttempt = 0
    @Volatile private var waitingForNetwork = false
    @Volatile private var healthThread: Thread? = null

    // ── Room rotation (subscription) ──
    /** Room the Go client joins; starts as the config's room and follows the subscription. */
    @Volatile private var activeRoomId: String? = null
    /** Last subscription read for the current config (from the cache file or the network). */
    @Volatile private var subscription: OlcRtcSubscription? = null
    @Volatile private var subscriptionThread: Thread? = null
    /** Stall-triggered reconnects in a row; a stuck room is abandoned after a few. */
    @Volatile private var stallReconnects = 0
    /** Rooms tried after the startup probe failed in the current session. */
    @Volatile private var startupFailovers = 0
    /**
     * Room we failed over away from, with the subscription's `#update` at that time: a refresh
     * must not send us straight back there unless the server has republished since.
     */
    @Volatile private var abandonedRoom: Pair<String, Long?>? = null
    @Volatile private var lastPublicFetchMs = 0L
    @Volatile private var probeSessionId = 0L

    // ── Network monitoring ──
    private val availableNetworks = LinkedHashMap<Network, NetworkCapabilities?>()
    @Volatile private var primaryNetwork: Network? = null
    /** True once the first network evaluation after registration has run. */
    @Volatile private var networkInitialized = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val networkSwitchRunnable = Runnable { evaluatePrimaryNetwork(initial = !networkInitialized) }

    // ── IPC ──
    @Volatile private var replyMessenger: Messenger? = null

    /** Messenger handed out to bound clients (death detection + re-attach after main-process restart). */
    private val controlMessenger = Messenger(Handler(Looper.getMainLooper()) { msg ->
        when (msg.what) {
            MSG_REGISTER_CLIENT -> {
                msg.replyTo?.let { replyMessenger = it }
                sendSnapshot()
            }
            MSG_STOP_REQUEST -> stopVpn(reason = null)
        }
        true
    })

    // JNI (libolcrtc_tun2socks.so)
    private external fun startTun2socksNative(configPath: String, fd: Int): Int
    private external fun stopTun2socksNative()
    private external fun getTun2socksStatsNative(): LongArray

    companion object {
        private const val TAG = "OlcRtcVpnService"

        const val ACTION_PREPARE = "com.wireguard.android.olcrtc.PREPARE"
        const val ACTION_START = "com.wireguard.android.olcrtc.START"
        const val ACTION_STOP = "com.wireguard.android.olcrtc.STOP"

        const val EXTRA_REPLY_TO = "reply_to"
        const val EXTRA_CONFIG_NAME = "olcrtc_name"
        const val EXTRA_CONFIG_CARRIER = "olcrtc_carrier"
        const val EXTRA_CONFIG_ROOM = "olcrtc_room"
        const val EXTRA_CONFIG_CLIENT = "olcrtc_client"
        const val EXTRA_CONFIG_KEY = "olcrtc_key"
        const val EXTRA_CONFIG_TRANSPORT = "olcrtc_transport"
        const val EXTRA_CONFIG_SOCKS_PORT = "olcrtc_socks_port"
        const val EXTRA_CONFIG_DNS = "olcrtc_dns"
        const val EXTRA_CONFIG_VP8_FPS = "olcrtc_vp8_fps"
        const val EXTRA_CONFIG_VP8_BATCH = "olcrtc_vp8_batch"
        const val EXTRA_CONFIG_APP_ROUTING_MODE = "olcrtc_app_routing_mode"
        const val EXTRA_CONFIG_EXCLUDED_APPS = "olcrtc_excluded_apps"
        const val EXTRA_CONFIG_INCLUDED_APPS = "olcrtc_included_apps"
        const val EXTRA_CONFIG_ROUTE_ALL_IPV4 = "olcrtc_route_all_ipv4"
        const val EXTRA_CONFIG_ROUTE_ALL_IPV6 = "olcrtc_route_all_ipv6"
        const val EXTRA_CONFIG_SOCKS_USER = "olcrtc_socks_user"
        const val EXTRA_CONFIG_SOCKS_PASS = "olcrtc_socks_pass"
        const val EXTRA_CONFIG_SUBSCRIPTION = "olcrtc_subscription"

        const val NOTIFICATION_CHANNEL_ID = "olcrtc_vpn"
        const val FOREGROUND_SERVICE_ID = 1001

        // ── Messenger IPC codes: service → main process ──
        const val MSG_SERVICE_READY = 1
        const val MSG_STARTUP_STARTED = 2
        const val MSG_GO_READY = 3
        const val MSG_TUN2SOCKS_STARTED = 4
        const val MSG_TUN2SOCKS_EXITED = 5
        const val MSG_TUN_ESTABLISHED = 6
        const val MSG_ERROR = 7
        const val MSG_VPN_STOPPED = 8
        const val MSG_PROBE_START = 9
        const val MSG_PROBE_SUCCESS = 10
        const val MSG_PROBE_FAILURE = 11
        const val MSG_RECONNECTING = 12
        const val MSG_RECONNECTED = 13
        const val MSG_STATUS_SNAPSHOT = 14

        const val MSG_CONFIGURE_PROVIDERS_BEGIN = 20
        const val MSG_CONFIGURE_PROVIDERS_DONE = 21
        const val MSG_GO_START_BEGIN = 22
        const val MSG_GO_START_DONE = 23
        const val MSG_GO_WAIT_READY_BEGIN = 24
        const val MSG_GO_WAIT_READY_DONE = 25
        const val MSG_TUN_SETUP_BEGIN = 26

        // ── Messenger IPC codes: main process → service (bound) ──
        const val MSG_REGISTER_CLIENT = 100
        const val MSG_STOP_REQUEST = 101

        const val KEY_ERROR = "error"
        const val KEY_TUNNEL_NAME = "tunnel_name"

        // ── Service phases (MSG_STATUS_SNAPSHOT.arg1) ──
        const val PHASE_IDLE = 0
        const val PHASE_STARTING = 1
        const val PHASE_VERIFYING = 2
        const val PHASE_CONNECTED = 3
        const val PHASE_RECONNECTING = 4
        const val PHASE_STOPPING = 5

        private const val TUN2SOCKS_STARTUP_DELAY_MS = 500L
        private const val GO_READY_TIMEOUT_MS = 25_000L
        private const val HEALTH_TICK_MS = 5_000L
        private const val STALL_CHECK_INTERVAL_MS = 30_000L
        private const val STALL_PROBE_FAILURES_BEFORE_RECONNECT = 2
        private const val NETWORK_SWITCH_DEBOUNCE_MS = 2_000L
        private const val PROCESS_KILL_DELAY_MS = 1_000L
        private const val TUN2SOCKS_JOIN_MS = 3_000L
        private const val SUB_FIRST_FETCH_DELAY_MS = 5_000L
        private const val SUB_RETRY_MS = 60_000L
        /** Failed reconnect attempts (or stall reconnects) before trying another subscribed room. */
        private const val FAILURES_BEFORE_ROOM_FAILOVER = 2
        private const val PUBLIC_FETCH_TIMEOUT_MS = 6_000
        /** Public mirrors are asked at most this often (failover, reconnect, startup). */
        private const val PUBLIC_FETCH_MIN_INTERVAL_MS = 20_000L
        /** At startup, a cached subscription older than this is refreshed from the mirrors first. */
        private const val STARTUP_REFRESH_AGE_MS = 10 * 60_000L
        private const val MAX_STARTUP_FAILOVERS = 2
    }

    // ───────────────────────────── lifecycle ─────────────────────────────

    override fun onCreate() {
        super.onCreate()
        mainHandler.removeCallbacks(killProcessRunnable)
        ensureNativeBridgeLoaded()
        ensureGoJniLoaded()
        Log.d(TAG, "VpnService created in pid=${android.os.Process.myPid()}")
    }

    override fun onBind(intent: Intent?): IBinder? =
        if (intent?.action == SERVICE_INTERFACE) super.onBind(intent) else controlMessenger.binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_PREPARE -> {
                extractReplyMessenger(intent)
                ensureNativeBridgeLoaded()
                ensureGoJniLoaded()
                if (!isRunning && !initPhase) initPhase = true
                startForegroundCompat("OlcRTC", "Starting…")
                sendStatus(MSG_SERVICE_READY)
            }
            ACTION_START -> {
                extractReplyMessenger(intent)
                val config = extractConfig(intent)
                // Every startForegroundService() must be answered with startForeground().
                startForegroundCompat(config?.name ?: "OlcRTC", "Connecting…")
                if (config == null) {
                    sendStatus(MSG_ERROR, "Invalid OlcRTC config")
                } else if (stopInProgress) {
                    // Previous session is still tearing down (slow stop): start right after it.
                    Log.d(TAG, "START while stopping — deferred until teardown finishes")
                    pendingStart = config
                } else if (phase != PHASE_IDLE) {
                    // The main process always stops a running session before starting a new one.
                    sendStatus(MSG_ERROR, "OlcRTC is already running")
                } else {
                    onStartVpn(config)
                }
            }
            ACTION_STOP -> stopVpn(reason = null)
            null -> {
                // Restarted by the system without an intent: nothing to resume, shut down cleanly.
                if (!isRunning && !initPhase) stopSelf(startId)
            }
        }
        return Service.START_NOT_STICKY
    }

    override fun onRevoke() {
        Log.w(TAG, "VPN revoked by the system")
        stopVpn(reason = "VPN permission revoked (another VPN was started?)")
    }

    override fun onDestroy() {
        Log.d(TAG, "onDestroy")
        unregisterNetworkCallback()
        val wasActive = isRunning || initPhase || phase != PHASE_IDLE || stopInProgress
        if (isRunning || initPhase || phase != PHASE_IDLE) {
            stopVpn(reason = "OlcRTC service destroyed", stopService = false)
        }
        stopExecutor.execute {
            stopExecutor.shutdown()
            goExecutor.shutdown()
        }
        super.onDestroy()
        // The Go runtime and hev keep global state (credentials, a possibly stuck quit thread,
        // leaked goroutines). The :olcrtc process exists only for this service, so end it once
        // the service is gone and give the next session a clean process. A new start before the
        // delay elapses cancels this in onCreate().
        if (!wasActive) mainHandler.postDelayed(killProcessRunnable, PROCESS_KILL_DELAY_MS)
    }

    private val killProcessRunnable = Runnable {
        Log.i(TAG, "Service gone — ending the :olcrtc process for a clean next session")
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    // ───────────────────────────── IPC ─────────────────────────────

    private fun extractReplyMessenger(intent: Intent) {
        try {
            IntentCompat.getParcelableExtra(intent, EXTRA_REPLY_TO, Messenger::class.java)?.let {
                replyMessenger = it
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read reply Messenger", e)
        }
    }

    private fun sendStatus(what: Int, errorMsg: String? = null) {
        val messenger = replyMessenger ?: return
        try {
            val msg = Message.obtain(null, what)
            if (errorMsg != null) msg.data = Bundle().apply { putString(KEY_ERROR, errorMsg) }
            messenger.send(msg)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to send status $what (main process gone?)", e)
        }
    }

    private fun sendSnapshot() {
        val messenger = replyMessenger ?: return
        try {
            val msg = Message.obtain(null, MSG_STATUS_SNAPSHOT, phase, 0)
            msg.data = Bundle().apply { putString(KEY_TUNNEL_NAME, currentConfig?.name) }
            messenger.send(msg)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to send snapshot", e)
        }
    }

    // ───────────────────────────── startup ─────────────────────────────

    private fun onStartVpn(config: OlcRtcConfig) {
        val gen = sessionGen.incrementAndGet()
        currentConfig = config
        stallReconnects = 0
        startupFailovers = 0
        abandonedRoom = null
        lastPublicFetchMs = 0L
        subscription = config.subscriptionUrl?.let { loadCachedSubscription(config) }
        // The cached subscription may already know a newer room (rotated while we were away).
        activeRoomId = subscription?.roomsFor(config)?.firstOrNull() ?: config.roomId
        if (activeRoomId != config.roomId) {
            Log.i(TAG, "Using room ${OlcRtcTunnelSpec.redact(activeRoomId!!)} from the cached subscription")
            persistRoom(config, activeRoomId!!)
        }
        initPhase = true
        phase = PHASE_STARTING
        Log.d(
            TAG, "Start: carrier=${config.carrier} transport=${config.transport} " +
                "room=${OlcRtcTunnelSpec.redact(config.roomId)} client=${OlcRtcTunnelSpec.redact(config.clientId)} " +
                "socksPort=${config.socksPort} routing=${config.appRoutingMode}"
        )
        goExecutor.execute {
            try {
                sendStatus(MSG_STARTUP_STARTED)
                sendStatus(MSG_CONFIGURE_PROVIDERS_BEGIN)
                configureMobileProviders()
                sendStatus(MSG_CONFIGURE_PROVIDERS_DONE)

                if (gen != sessionGen.get()) return@execute
                // Rooms rotate every hour or two: a phone that was away asks the public mirrors
                // (directly, the tunnel is not up yet) where the server is now.
                if (subscriptionCacheAgeMs(config) > STARTUP_REFRESH_AGE_MS) syncRoomFromMirrors(config, "startup")
                if (gen != sessionGen.get()) return@execute
                sendStatus(MSG_GO_START_BEGIN)
                startGoClient(config)
                if (gen != sessionGen.get() || stopInProgress) {
                    // Stopped while Go was starting: don't leave an orphan Go session behind.
                    stopGoClient()
                    return@execute
                }
                sendStatus(MSG_GO_START_DONE)
                sendStatus(MSG_GO_READY)

                // VpnService.Builder / establish() on the main thread.
                mainHandler.post { establishTunAndStartTun2socks(config) }
            } catch (e: Throwable) {
                if (gen != sessionGen.get()) return@execute
                val reason = "OlcRTC session failed to start: ${e.message ?: e.javaClass.simpleName}"
                Log.e(TAG, reason, e)
                sendStatus(MSG_ERROR, reason)
                stopVpn(reason)
            }
        }
    }

    private fun configureMobileProviders() {
        Mobile.setProtector(object : SocketProtector {
            override fun protect(fd: Long): Boolean {
                val ok = this@OlcRtcVpnService.protect(fd.toInt())
                if (!ok) {
                    protectFailed.set(true)
                    Log.e(TAG, "protect(fd=$fd) failed")
                }
                return ok
            }
        })
        Mobile.setLogWriter(object : LogWriter {
            override fun writeLog(msg: String?) {
                Log.d(TAG, "Go: ${msg ?: ""}")
            }
        })
        Mobile.setProviders()
    }

    /**
     * Start the Go client and block until its SOCKS listener is ready.
     * Runs on [goExecutor]. Throws on failure (and leaves Go stopped).
     */
    private fun startGoClient(config: OlcRtcConfig) {
        if (Mobile.isRunning()) {
            Log.w(TAG, "Stale Go client still running — stopping it first")
            runCatching { Mobile.stop() }
        }
        protectFailed.set(false)
        goClientStarting = true
        try {
            Mobile.setLink("direct")
            Mobile.setTransport(config.transport)
            Mobile.setDNS(config.dnsServer)
            Mobile.setVP8Options(config.vp8Fps.toLong(), config.vp8BatchSize.toLong())
            Mobile.setDebug(false)
            val room = activeRoomId ?: config.roomId
            Log.d(TAG, "Go client joining room ${OlcRtcTunnelSpec.redact(room)}")
            Mobile.startWithTransport(
                config.carrier,
                config.transport,
                room,
                config.clientId,
                config.keyHex,
                config.socksPort.toLong(),
                config.socksUser ?: "",
                config.socksPass ?: ""
            )
            goClientStarted = true

            sendStatus(MSG_GO_WAIT_READY_BEGIN)
            Mobile.waitReady(GO_READY_TIMEOUT_MS)
            if (protectFailed.get()) {
                throw IllegalStateException("VpnService.protect() failed for an OlcRTC socket")
            }
            sendStatus(MSG_GO_WAIT_READY_DONE)
        } catch (e: Throwable) {
            runCatching { Mobile.stop() }
            goClientStarted = false
            throw e
        } finally {
            goClientStarting = false
        }
    }

    /** Stop the Go client. Safe from any thread: Mobile.stop() cancels a pending waitReady. */
    private fun stopGoClient() {
        if (!goClientStarting && !goClientStarted && !runCatching { Mobile.isRunning() }.getOrDefault(false)) return
        try {
            Mobile.stop()
            Log.d(TAG, "Go client stopped")
        } catch (e: Throwable) {
            Log.w(TAG, "Mobile.stop() failed", e)
        } finally {
            goClientStarted = false
            goClientStarting = false
        }
    }

    /** Runs on the main thread. Any failure here stops the VPN instead of crashing the process. */
    private fun establishTunAndStartTun2socks(config: OlcRtcConfig) {
        if (stopInProgress || currentConfig !== config || isRunning) return
        try {
            sendStatus(MSG_TUN_SETUP_BEGIN)
            val session = ++tunSession

            val builder = Builder()
            builder.setSession(config.name)
            builder.setMtu(OlcRtcTunnelSpec.MTU)
            builder.addAddress(OlcRtcTunnelSpec.TUN_IPV4, OlcRtcTunnelSpec.TUN_IPV4_PREFIX)
            if (config.routeAllIpv4) {
                builder.addRoute("0.0.0.0", 0)
            } else {
                builder.addRoute(OlcRtcTunnelSpec.FAKE_IP_NETWORK, OlcRtcTunnelSpec.FAKE_IP_PREFIX)
            }
            // Always capture IPv6 so it cannot bypass the tunnel (see OlcRtcTunnelSpec.TUN_IPV6).
            builder.addAddress(OlcRtcTunnelSpec.TUN_IPV6, OlcRtcTunnelSpec.TUN_IPV6_PREFIX)
            builder.addRoute("::", 0)
            builder.addDnsServer(OlcRtcTunnelSpec.DNS_ADDRESS)
            builder.addRoute(OlcRtcTunnelSpec.DNS_ADDRESS, 32)
            applyAppRouting(builder, config)
            primaryNetwork?.let { builder.setUnderlyingNetworks(arrayOf(it)) }

            startForegroundCompat(config.name, "Connecting…")

            val pfd = builder.establish()
                ?: throw IllegalStateException("VPN permission is not granted (establish() returned null)")
            vpnInterface = pfd
            isRunning = true
            Log.d(TAG, "TUN established for ${config.name}")
            sendStatus(MSG_TUN_ESTABLISHED)

            val hevConfigFile = File(filesDir, "hev-socks5-tunnel.conf")
            hevConfigFile.writeText(OlcRtcTunnelSpec.hevConfig(config.socksPort, config.socksUser, config.socksPass))

            tunThreadErrored = false
            val fd = pfd.fd
            tunThread = Thread {
                try {
                    val result = startTun2socksNative(hevConfigFile.absolutePath, fd)
                    Log.d(TAG, "tun2socks exited: result=$result")
                    if (!tunThreadErrored && !stopInProgress) sendStatus(MSG_TUN2SOCKS_EXITED, "tun2socks exited ($result)")
                } catch (e: Throwable) {
                    Log.e(TAG, "tun2socks failed", e)
                    tunThreadErrored = true
                    sendStatus(MSG_ERROR, "tun2socks failed: ${e.message}")
                }
            }.apply { isDaemon = true; name = "OlcRTC-tun2socks" }
            tunThread!!.start()
            tun2socksStarted = true

            mainHandler.postDelayed({
                if (session != tunSession || stopInProgress) return@postDelayed
                if (!tunThreadErrored && tunThread?.isAlive == true) {
                    sendStatus(MSG_TUN2SOCKS_STARTED)
                    phase = PHASE_VERIFYING
                    sendStatus(MSG_PROBE_START)
                    startE2eProbe(config)
                } else {
                    val reason = "tun2socks stopped right after start"
                    sendStatus(MSG_ERROR, reason)
                    stopVpn(reason)
                }
            }, TUN2SOCKS_STARTUP_DELAY_MS)
        } catch (e: Throwable) {
            val reason = "Failed to set up the VPN interface: ${e.message ?: e.javaClass.simpleName}"
            Log.e(TAG, reason, e)
            sendStatus(MSG_ERROR, reason)
            stopVpn(reason)
        }
    }

    /**
     * Apply per-app routing. Packages that are not installed are skipped instead of
     * throwing NameNotFoundException.
     *
     * This app itself is always kept out of the VPN. The Go client's WebRTC UDP sockets are
     * not covered by VpnService.protect() (olcrtc only protects its TCP dialers), so if our UID
     * were routed through the TUN, the media connection to the call server would be sucked into
     * the tunnel it is supposed to carry and the link would die right after establish().
     */
    private fun applyAppRouting(builder: Builder, config: OlcRtcConfig) {
        when (config.appRoutingMode) {
            AppRoutingMode.ALL_APPS -> builder.addDisallowedApplication(packageName)
            AppRoutingMode.ONLY_SELECTED_APPS -> {
                val added = (config.includedApplications - packageName).count { pkg ->
                    runCatching { builder.addAllowedApplication(pkg) }
                        .onFailure { Log.w(TAG, "Skipping not-installed app $pkg") }
                        .isSuccess
                }
                // An empty allow-list would mean "all apps", including this one.
                check(added > 0) { "None of the selected apps is installed" }
            }
            AppRoutingMode.EXCLUDE_SELECTED_APPS -> {
                (config.excludedApplications + packageName).forEach { pkg ->
                    runCatching { builder.addDisallowedApplication(pkg) }
                        .onFailure { Log.w(TAG, "Skipping not-installed app $pkg") }
                }
            }
        }
    }

    // ───────────────────────────── probe ─────────────────────────────

    /**
     * Startup data-path check: SOCKS5 CONNECT through the olcrtc listener (with auth if
     * configured) to real hosts, i.e. Go → call server → olcrtc server → internet.
     * This app is excluded from its own VPN (see applyAppRouting), so it cannot test the
     * TUN → tun2socks leg itself; the health monitor watches the tun2socks thread instead.
     * Failure stops the VPN rather than leaving a tunnel that blackholes traffic.
     */
    private fun startE2eProbe(config: OlcRtcConfig) {
        val mySession = ++probeSessionId
        Thread {
            val maxAttempts = 3
            var lastDetail = "no attempts"
            for (attempt in 1..maxAttempts) {
                if (mySession != probeSessionId) return@Thread
                val socks = Socks5Probe.probe(config.socksPort, config.socksUser, config.socksPass) {
                    mySession != probeSessionId
                }
                Log.d(TAG, "Probe $attempt/$maxAttempts SOCKS: ${socks.detail}")
                if (socks.success) {
                    onProbeSucceeded(mySession)
                    return@Thread
                }
                lastDetail = socks.detail
                if (attempt < maxAttempts) {
                    try { Thread.sleep(3_000) } catch (_: InterruptedException) { return@Thread }
                }
            }
            if (mySession != probeSessionId) return@Thread
            // The saved room may have been retired while we were offline: try the others
            // listed in the cached subscription before giving up.
            if (startupFailovers < MAX_STARTUP_FAILOVERS && failoverRoom(config, "startup probe failed")) {
                startupFailovers++
                goExecutor.execute {
                    if (mySession != probeSessionId || stopInProgress) return@execute
                    try {
                        stopGoClient()
                        startGoClient(config)
                        if (mySession == probeSessionId && !stopInProgress) startE2eProbe(config)
                    } catch (e: Throwable) {
                        if (mySession != probeSessionId || stopInProgress) return@execute
                        val reason = "OlcRTC session failed to start: ${e.message ?: e.javaClass.simpleName}"
                        sendStatus(MSG_ERROR, reason)
                        stopVpn(reason)
                    }
                }
                return@Thread
            }
            val reason = "Server is not reachable through OlcRTC ($lastDetail)"
            sendStatus(MSG_PROBE_FAILURE, reason)
            stopVpn(reason)
        }.apply { isDaemon = true; name = "OlcRTC-E2eProbe" }.start()
    }

    private fun onProbeSucceeded(session: Long) {
        mainHandler.post {
            if (session != probeSessionId || stopInProgress) return@post
            phase = PHASE_CONNECTED
            updateNotification(currentConfig?.name ?: "OlcRTC", "VPN is active")
            sendStatus(MSG_PROBE_SUCCESS)
            registerNetworkCallback()
            startHealthMonitor()
            startSubscriptionRefresher()
        }
    }

    // ───────────────────────────── health & reconnect ─────────────────────────────

    /**
     * Watches the running tunnel every [HEALTH_TICK_MS]:
     *  - tun2socks thread died        → stop the VPN with an error (main process shows it)
     *  - Go client exited             → reconnect the Go session (TUN stays up: no leak)
     *  - traffic flows but the SOCKS probe fails twice in a row → reconnect
     */
    private fun startHealthMonitor() {
        if (healthThread?.isAlive == true) return
        val config = currentConfig ?: return
        healthThread = Thread {
            var lastStats: LongArray? = null
            var lastStallCheck = System.currentTimeMillis()
            var stallFailures = 0
            while (!stopInProgress && currentConfig === config) {
                try {
                    Thread.sleep(HEALTH_TICK_MS)
                } catch (_: InterruptedException) {
                    break
                }
                if (stopInProgress || currentConfig !== config) break

                if (tunThread?.isAlive != true) {
                    stopVpn("tun2socks stopped unexpectedly")
                    break
                }
                if (phase == PHASE_RECONNECTING) {
                    stallFailures = 0
                    continue
                }
                if (!runCatching { Mobile.isRunning() }.getOrDefault(false)) {
                    requestReconnect("OlcRTC session ended")
                    continue
                }

                val now = System.currentTimeMillis()
                if (now - lastStallCheck < STALL_CHECK_INTERVAL_MS) continue
                lastStallCheck = now
                val stats = runCatching { getTun2socksStatsNative() }.getOrNull()
                val trafficSeen = stats != null && (lastStats == null || !stats.contentEquals(lastStats))
                lastStats = stats
                if (!trafficSeen) continue // idle: nothing to verify, don't wake the radio

                val r = Socks5Probe.probe(config.socksPort, config.socksUser, config.socksPass, readTimeoutMs = 10_000) {
                    stopInProgress
                }
                if (r.success) {
                    stallFailures = 0
                    stallReconnects = 0
                } else if (++stallFailures >= STALL_PROBE_FAILURES_BEFORE_RECONNECT) {
                    stallFailures = 0
                    // Joining a room always "works"; a room the server has left only shows up
                    // as a stall that reconnecting does not cure. Move on to another room then.
                    if (++stallReconnects > FAILURES_BEFORE_ROOM_FAILOVER) {
                        stallReconnects = 0
                        failoverRoom(config, "tunnel keeps stalling")
                    }
                    requestReconnect("Tunnel stalled (${r.detail})")
                }
            }
        }.apply { isDaemon = true; name = "OlcRTC-Health" }
        healthThread!!.start()
    }

    /** Restart only the Go session; TUN and tun2socks stay up so traffic is held, not leaked. */
    private fun requestReconnect(reason: String) {
        synchronized(reconnectLock) {
            if (stopInProgress || currentConfig == null) return
            if (reconnectInProgress) return
            reconnectInProgress = true
            reconnectAttempt = 0
        }
        Log.w(TAG, "Reconnecting: $reason")
        phase = PHASE_RECONNECTING
        sendStatus(MSG_RECONNECTING, reason)
        updateNotification(currentConfig?.name ?: "OlcRTC", "Reconnecting…")
        scheduleReconnectAttempt(0L)
    }

    private fun scheduleReconnectAttempt(delayMs: Long) {
        synchronized(reconnectLock) {
            if (stopInProgress) return
            reconnectFuture?.cancel(false)
            reconnectFuture = try {
                goExecutor.schedule({ doReconnectAttempt() }, delayMs, TimeUnit.MILLISECONDS)
            } catch (e: java.util.concurrent.RejectedExecutionException) {
                null
            }
        }
    }

    /** Runs on [goExecutor]. */
    private fun doReconnectAttempt() {
        val config = currentConfig
        val gen = sessionGen.get()
        if (stopInProgress || config == null) return
        // A stale attempt (queued before a previous attempt succeeded) must not tear down a working session.
        if (!synchronized(reconnectLock) { reconnectInProgress }) return
        if (networkCallback != null && networkInitialized && primaryNetwork == null) {
            Log.d(TAG, "Reconnect paused: no network")
            waitingForNetwork = true
            return
        }
        val attempt = synchronized(reconnectLock) { ++reconnectAttempt }
        Log.d(TAG, "Reconnect attempt $attempt")
        try {
            stopGoClient()
            // After a long outage the room has probably rotated; the mirrors know where to go.
            if (attempt == 1) syncRoomFromMirrors(config, "reconnect")
            startGoClient(config)
            if (stopInProgress || gen != sessionGen.get()) {
                stopGoClient()
                return
            }
            // Joining a room the server has left still "succeeds": check that data flows.
            val check = Socks5Probe.probe(config.socksPort, config.socksUser, config.socksPass, readTimeoutMs = 10_000) {
                stopInProgress || gen != sessionGen.get()
            }
            if (stopInProgress || gen != sessionGen.get()) {
                stopGoClient()
                return
            }
            if (!check.success) throw java.io.IOException("no data through the new session (${check.detail})")
            synchronized(reconnectLock) {
                if (stopInProgress) return
                reconnectInProgress = false
                reconnectAttempt = 0
                phase = PHASE_CONNECTED
            }
            Log.i(TAG, "Reconnected after $attempt attempt(s)")
            sendStatus(MSG_RECONNECTED)
            updateNotification(config.name, "VPN is active")
        } catch (e: Throwable) {
            if (stopInProgress) return
            if (attempt % FAILURES_BEFORE_ROOM_FAILOVER == 0) failoverRoom(config, "reconnect keeps failing")
            val delay = OlcRtcTunnelSpec.reconnectDelayMs(attempt)
            Log.w(TAG, "Reconnect attempt $attempt failed: ${e.message}; next in ${delay}ms")
            sendStatus(MSG_RECONNECTING, "Retrying in ${delay / 1000}s: ${e.message ?: e.javaClass.simpleName}")
            scheduleReconnectAttempt(delay)
        }
    }

    // ───────────────────────────── room rotation ─────────────────────────────

    /**
     * Polls the config's subscription through the tunnel itself (the server publishes it on
     * its loopback, reachable only via the olcrtc exit) and moves to the newest room it lists.
     */
    private fun startSubscriptionRefresher() {
        val config = currentConfig ?: return
        if (config.subscriptionUrls.isEmpty()) return
        if (subscriptionThread?.isAlive == true) return
        subscriptionThread = Thread {
            var delay = SUB_FIRST_FETCH_DELAY_MS
            while (!stopInProgress && currentConfig === config) {
                try {
                    Thread.sleep(delay)
                } catch (_: InterruptedException) {
                    break
                }
                if (stopInProgress || currentConfig !== config) break
                if (phase != PHASE_CONNECTED) {
                    delay = SUB_RETRY_MS // the tunnel is down; the reconnect logic owns the room now
                    continue
                }
                val fetched = fetchSubscription(config, tunnelUp = true)
                delay = if (fetched == null) SUB_RETRY_MS else OlcRtcSubscription.effectiveRefreshMs(fetched.first)
                if (fetched != null && currentConfig === config && !stopInProgress && phase == PHASE_CONNECTED &&
                    adoptSubscription(config, fetched, "subscription")
                ) {
                    requestReconnect("Room rotated")
                }
            }
        }.apply { isDaemon = true; name = "OlcRTC-Subscription" }
        subscriptionThread!!.start()
    }

    /**
     * Read the subscription from its sources: the exit node's own copy through the tunnel when
     * [tunnelUp] (authoritative, returned at once), otherwise every public mirror, keeping the
     * newest. Beacons are decrypted with the config's key. Null if no source gave rooms for us.
     */
    private fun fetchSubscription(config: OlcRtcConfig, tunnelUp: Boolean): Pair<OlcRtcSubscription, String>? {
        var best: Pair<OlcRtcSubscription, String>? = null
        val urls = config.subscriptionUrls.sortedBy { if (OlcRtcSubscriptionFetcher.isInTunnel(it)) 0 else 1 }
        for (url in urls) {
            if (stopInProgress) return null
            val inTunnel = OlcRtcSubscriptionFetcher.isInTunnel(url)
            if (inTunnel && !tunnelUp) continue
            if (!inTunnel && best != null && tunnelUp) break
            try {
                val raw = if (inTunnel) {
                    OlcRtcSubscriptionFetcher.fetchViaSocks(url, config.socksPort, config.socksUser, config.socksPass)
                } else {
                    lastPublicFetchMs = System.currentTimeMillis()
                    OlcRtcSubscriptionFetcher.fetchDirect(url, PUBLIC_FETCH_TIMEOUT_MS)
                }
                // A plain-HTTP mirror could be tampered with on the way: only a beacon, which is
                // authenticated with the shared key, is trusted from one.
                if (!inTunnel && url.startsWith("http://", ignoreCase = true) && !OlcRtcBeacon.isBeacon(raw)) {
                    throw java.io.IOException("plain http:// mirrors must serve an encrypted beacon")
                }
                val text = OlcRtcBeacon.unwrap(raw, config.keyHex)
                val sub = OlcRtcSubscription.parse(text)
                if (sub.roomsFor(config).isEmpty()) {
                    Log.w(TAG, "Subscription source #${config.subscriptionUrls.indexOf(url)} lists no room for this config")
                    continue
                }
                if (inTunnel) return sub to text
                if (best == null || (sub.updatedAtEpochSec ?: 0) > (best.first.updatedAtEpochSec ?: 0)) best = sub to text
            } catch (e: Exception) {
                Log.w(TAG, "Subscription source #${config.subscriptionUrls.indexOf(url)} failed: ${e.message ?: e.javaClass.simpleName}")
            }
        }
        return best
    }

    /** Public mirrors, at most once per [PUBLIC_FETCH_MIN_INTERVAL_MS]; true if the room changed. */
    private fun syncRoomFromMirrors(config: OlcRtcConfig, why: String): Boolean {
        if (config.subscriptionUrls.none { !OlcRtcSubscriptionFetcher.isInTunnel(it) }) return false
        if (System.currentTimeMillis() - lastPublicFetchMs < PUBLIC_FETCH_MIN_INTERVAL_MS) return false
        val fetched = fetchSubscription(config, tunnelUp = false) ?: return false
        return adoptSubscription(config, fetched, why)
    }

    /**
     * Take a fetched subscription unless it is older than the one we have (a stale mirror), cache
     * it and point [activeRoomId] at its newest room. Returns true if the room changed.
     */
    private fun adoptSubscription(config: OlcRtcConfig, fetched: Pair<OlcRtcSubscription, String>, why: String): Boolean {
        val (sub, text) = fetched
        val known = subscription
        if (known != null && (sub.updatedAtEpochSec ?: 0) < (known.updatedAtEpochSec ?: 0)) {
            Log.d(TAG, "Ignoring an older subscription ($why)")
            return false
        }
        subscription = sub
        saveCachedSubscription(config, text)
        val rooms = sub.roomsFor(config)
        val abandoned = abandonedRoom
        val target = rooms.firstOrNull { !(abandoned != null && it == abandoned.first && sub.updatedAtEpochSec == abandoned.second) }
            ?: rooms.first()
        val current = activeRoomId ?: config.roomId
        if (target == current) return false
        Log.i(TAG, "Room ${OlcRtcTunnelSpec.redact(current)} → ${OlcRtcTunnelSpec.redact(target)} ($why)")
        activeRoomId = target
        persistRoom(config, target)
        return true
    }

    /**
     * Move off a room that does not work: first ask the public mirrors whether the server has
     * rotated meanwhile, else take the next room of the subscription. Returns false if neither
     * gives another room. Blocks on the network: never call it on the main thread.
     */
    private fun failoverRoom(config: OlcRtcConfig, why: String): Boolean {
        val current = activeRoomId ?: config.roomId
        if (syncRoomFromMirrors(config, "mirrors, $why")) {
            abandonedRoom = current to subscription?.updatedAtEpochSec
            return true
        }
        val sub = subscription ?: return false
        val next = sub.nextRoomAfter(config, current) ?: return false
        Log.w(TAG, "Switching room ${OlcRtcTunnelSpec.redact(current)} → ${OlcRtcTunnelSpec.redact(next)}: $why")
        abandonedRoom = current to sub.updatedAtEpochSec
        activeRoomId = next
        persistRoom(config, next)
        return true
    }

    private fun subscriptionCacheFile(config: OlcRtcConfig): File {
        val safe = config.name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(64)
        return File(filesDir, "olcrtc_sub_${safe}_${config.name.hashCode().toUInt().toString(16)}.txt")
    }

    private fun subscriptionCacheAgeMs(config: OlcRtcConfig): Long {
        val f = subscriptionCacheFile(config)
        return if (f.exists()) System.currentTimeMillis() - f.lastModified() else Long.MAX_VALUE
    }

    private fun loadCachedSubscription(config: OlcRtcConfig): OlcRtcSubscription? = runCatching {
        val f = subscriptionCacheFile(config)
        if (f.exists()) OlcRtcSubscription.parse(f.readText()) else null
    }.onFailure { Log.w(TAG, "Cached subscription unreadable", it) }.getOrNull()

    private fun saveCachedSubscription(config: OlcRtcConfig, text: String) {
        runCatching {
            val f = subscriptionCacheFile(config)
            val tmp = File(f.path + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        }.onFailure { Log.w(TAG, "Saving the subscription cache failed", it) }
    }

    /** Remember the room in the saved config so the UI and the next start use it. */
    private fun persistRoom(config: OlcRtcConfig, roomId: String) {
        runCatching { OlcRtcConfigStore(applicationContext).updateRoom(config.name, roomId) }
            .onFailure { Log.w(TAG, "Saving the new room failed", it) }
    }

    // ───────────────────────────── network monitoring ─────────────────────────────

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                mainHandler.post {
                    if (!availableNetworks.containsKey(network)) availableNetworks[network] = null
                    scheduleNetworkEvaluation()
                }
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                mainHandler.post {
                    availableNetworks[network] = caps
                    scheduleNetworkEvaluation()
                }
            }

            override fun onLost(network: Network) {
                mainHandler.post {
                    availableNetworks.remove(network)
                    scheduleNetworkEvaluation()
                }
            }
        }
        try {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            networkInitialized = false
            cm.registerNetworkCallback(request, callback)
            networkCallback = callback
            // Existing networks are delivered via onAvailable right away; the first (debounced)
            // evaluation only records them and never triggers a reconnect.
            scheduleNetworkEvaluation()
        } catch (e: Exception) {
            Log.w(TAG, "registerNetworkCallback failed", e)
        }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        mainHandler.removeCallbacks(networkSwitchRunnable)
        runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
        availableNetworks.clear()
        networkInitialized = false
    }

    private fun scheduleNetworkEvaluation() {
        mainHandler.removeCallbacks(networkSwitchRunnable)
        mainHandler.postDelayed(networkSwitchRunnable, NETWORK_SWITCH_DEBOUNCE_MS)
    }

    /** Main thread. Approximates the system default network: Wi-Fi/Ethernet over cellular. */
    private fun evaluatePrimaryNetwork(initial: Boolean) {
        if (stopInProgress || networkCallback == null) return
        val candidates = availableNetworks.entries
        val best = candidates.firstOrNull { it.value?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
            ?: candidates.firstOrNull { it.value?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true }
            ?: candidates.firstOrNull()
        val newPrimary = best?.key
        val previous = primaryNetwork
        networkInitialized = true
        if (newPrimary == previous && !initial) return
        primaryNetwork = newPrimary
        runCatching { setUnderlyingNetworks(newPrimary?.let { arrayOf(it) }) }
        Log.d(TAG, "Primary network: $previous → $newPrimary (initial=$initial)")
        if (initial) return

        when {
            newPrimary == null -> {
                if (phase == PHASE_CONNECTED) requestReconnect("Network lost")
            }
            waitingForNetwork -> {
                waitingForNetwork = false
                scheduleReconnectAttempt(0L)
            }
            phase == PHASE_RECONNECTING -> scheduleReconnectAttempt(0L) // retry now on the new network
            phase == PHASE_CONNECTED -> requestReconnect("Network changed")
        }
    }

    // ───────────────────────────── teardown ─────────────────────────────

    /**
     * Tear everything down and stop the service. Always ends with MSG_VPN_STOPPED
     * carrying [reason] (null = stop requested by the user).
     */
    private fun stopVpn(reason: String?, stopService: Boolean = true) {
        val stopStartId = lastStartId
        if (!isRunning && !initPhase && phase == PHASE_IDLE) {
            if (stopInProgress) return
            sendStatus(MSG_VPN_STOPPED, reason)
            if (stopService) mainHandler.post { stopSelfSafely(stopStartId) }
            return
        }
        if (!stopping.compareAndSet(false, true)) return
        sessionGen.incrementAndGet()
        phase = PHASE_STOPPING
        Log.d(TAG, "Stopping VPN, reason=${reason ?: "user request"}")
        probeSessionId++
        tunSession++
        healthThread?.interrupt()
        healthThread = null
        subscriptionThread?.interrupt()
        subscriptionThread = null
        synchronized(reconnectLock) {
            reconnectFuture?.cancel(false)
            reconnectFuture = null
            reconnectInProgress = false
        }
        mainHandler.post { unregisterNetworkCallback() }

        val runnable = Runnable {
            try {
                stopGoClient()
                // A Go start may still be running on goExecutor; this queued stop runs after it.
                runCatching { goExecutor.execute { stopGoClient() } }
                val t = tunThread
                // hev's quit() hangs if the tunnel has already exited, so only ask a live one
                // (the JNI side also refuses when hev is not running, and never blocks).
                if (nativeBridgeLoaded && tun2socksStarted && t != null && t.isAlive) {
                    runCatching { stopTun2socksNative() }.onFailure { Log.w(TAG, "stopTun2socksNative failed", it) }
                }
                if (t != null && t.isAlive) {
                    runCatching { t.join(TUN2SOCKS_JOIN_MS) }
                    if (t.isAlive) Log.w(TAG, "tun2socks thread did not exit in ${TUN2SOCKS_JOIN_MS}ms; closing TUN anyway")
                }
            } catch (t: Throwable) {
                Log.e(TAG, "stopVpn failed", t)
            } finally {
                // Always release the TUN, even if tun2socks is stuck: otherwise the device stays
                // in a VPN that blackholes all traffic. The process is killed after the service ends.
                runCatching { vpnInterface?.close() }
                mainHandler.post {
                    vpnInterface = null
                    tunThread = null
                    tun2socksStarted = false
                    isRunning = false
                    initPhase = false
                    currentConfig = null
                    primaryNetwork = null
                    waitingForNetwork = false
                    phase = PHASE_IDLE
                    stopping.set(false)
                    sendStatus(MSG_VPN_STOPPED, reason)
                    val next = pendingStart
                    pendingStart = null
                    if (next != null) {
                        Log.d(TAG, "Running deferred START for ${next.name}")
                        onStartVpn(next)
                    } else if (stopService) {
                        stopSelfSafely(stopStartId)
                    }
                }
            }
        }
        try {
            stopExecutor.execute(runnable)
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            runnable.run()
        }
    }

    /** Stops only if no start newer than [startId] arrived meanwhile (it would be killed otherwise). */
    private fun stopSelfSafely(startId: Int) {
        if (startId != lastStartId) {
            Log.d(TAG, "Newer start ($lastStartId > $startId) arrived — keeping the service")
            return
        }
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        stopSelf(startId)
    }

    // ───────────────────────────── helpers ─────────────────────────────

    private fun extractConfig(intent: Intent): OlcRtcConfig? {
        val name = intent.getStringExtra(EXTRA_CONFIG_NAME) ?: return null
        val carrier = intent.getStringExtra(EXTRA_CONFIG_CARRIER) ?: return null
        val room = intent.getStringExtra(EXTRA_CONFIG_ROOM) ?: return null
        val client = intent.getStringExtra(EXTRA_CONFIG_CLIENT) ?: return null
        val key = intent.getStringExtra(EXTRA_CONFIG_KEY) ?: return null
        val defaults = OlcRtcConfig(name = name, carrier = carrier, roomId = room, clientId = client, keyHex = key)
        val appRoutingMode = intent.getStringExtra(EXTRA_CONFIG_APP_ROUTING_MODE)
            ?.let { runCatching { AppRoutingMode.valueOf(it) }.getOrNull() }
            ?: AppRoutingMode.ALL_APPS
        return defaults.copy(
            transport = intent.getStringExtra(EXTRA_CONFIG_TRANSPORT) ?: defaults.transport,
            socksPort = intent.getIntExtra(EXTRA_CONFIG_SOCKS_PORT, defaults.socksPort),
            dnsServer = intent.getStringExtra(EXTRA_CONFIG_DNS) ?: defaults.dnsServer,
            vp8Fps = intent.getIntExtra(EXTRA_CONFIG_VP8_FPS, defaults.vp8Fps),
            vp8BatchSize = intent.getIntExtra(EXTRA_CONFIG_VP8_BATCH, defaults.vp8BatchSize),
            appRoutingMode = appRoutingMode,
            excludedApplications = intent.getStringArrayListExtra(EXTRA_CONFIG_EXCLUDED_APPS)?.toSet() ?: emptySet(),
            includedApplications = intent.getStringArrayListExtra(EXTRA_CONFIG_INCLUDED_APPS)?.toSet() ?: emptySet(),
            routeAllIpv4 = intent.getBooleanExtra(EXTRA_CONFIG_ROUTE_ALL_IPV4, true),
            routeAllIpv6 = intent.getBooleanExtra(EXTRA_CONFIG_ROUTE_ALL_IPV6, defaults.routeAllIpv6),
            socksUser = intent.getStringExtra(EXTRA_CONFIG_SOCKS_USER)?.takeIf { it.isNotEmpty() },
            socksPass = intent.getStringExtra(EXTRA_CONFIG_SOCKS_PASS),
            subscriptionUrl = intent.getStringExtra(EXTRA_CONFIG_SUBSCRIPTION)?.takeIf { it.isNotBlank() },
        )
    }

    private fun ensureNativeBridgeLoaded(): Boolean {
        if (nativeBridgeLoaded) return true
        return try {
            System.loadLibrary("hev-socks5-tunnel")
            System.loadLibrary("olcrtc_tun2socks")
            nativeBridgeLoaded = true
            true
        } catch (e: UnsatisfiedLinkError) {
            Log.e(TAG, "Failed to load native tun2socks bridge", e)
            false
        }
    }

    /** libgojni.so is only ever loaded in this (:olcrtc) process. */
    private fun ensureGoJniLoaded(): Boolean = try {
        System.loadLibrary("gojni")
        true
    } catch (e: UnsatisfiedLinkError) {
        Log.e(TAG, "Failed to load libgojni.so", e)
        false
    }

    private fun startForegroundCompat(title: String, text: String) {
        createNotificationChannel()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, FOREGROUND_SERVICE_ID, buildNotification(title, text), type)
    }

    private fun updateNotification(title: String, text: String) {
        runCatching {
            getSystemService(NotificationManager::class.java)
                ?.notify(FOREGROUND_SERVICE_ID, buildNotification(title, text))
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(NOTIFICATION_CHANNEL_ID, "OlcRTC VPN", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(title: String, text: String): android.app.Notification {
        val stopIntent = Intent(this, OlcRtcVpnService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(
            this, 0, stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        val contentPi = launchIntent?.let {
            PendingIntent.getActivity(this, 1, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle("OlcRTC: $title")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentPi)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPi)
            .build()
    }
}
