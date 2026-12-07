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
    @Volatile private var selfRoutedThroughVpn = true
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
            Mobile.startWithTransport(
                config.carrier,
                config.transport,
                config.roomId,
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
            selfRoutedThroughVpn = applyAppRouting(builder, config)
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
     * @return whether this app's own traffic goes through the VPN (needed by the probe).
     */
    private fun applyAppRouting(builder: Builder, config: OlcRtcConfig): Boolean {
        return when (config.appRoutingMode) {
            AppRoutingMode.ALL_APPS -> true
            AppRoutingMode.ONLY_SELECTED_APPS -> {
                val added = config.includedApplications.count { pkg ->
                    runCatching { builder.addAllowedApplication(pkg) }
                        .onFailure { Log.w(TAG, "Skipping not-installed app $pkg") }
                        .isSuccess
                }
                if (added == 0) {
                    // An allow-list with no valid entries would mean "all apps"; keep it to ourselves instead.
                    Log.w(TAG, "No installed apps in the allow-list — routing only OlcRTC itself")
                    builder.addAllowedApplication(packageName)
                    true
                } else {
                    packageName in config.includedApplications
                }
            }
            AppRoutingMode.EXCLUDE_SELECTED_APPS -> {
                config.excludedApplications.forEach { pkg ->
                    runCatching { builder.addDisallowedApplication(pkg) }
                        .onFailure { Log.w(TAG, "Skipping not-installed app $pkg") }
                }
                packageName !in config.excludedApplications
            }
        }
    }

    // ───────────────────────────── probe ─────────────────────────────

    /**
     * Startup data-path check: SOCKS5 CONNECT through the olcrtc listener (with auth if
     * configured), then — when our own traffic is routed through the VPN — an HTTP request by
     * domain name, which exercises TUN → mapdns → tun2socks → Go → server.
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
                    if (!selfRoutedThroughVpn) {
                        Log.d(TAG, "This app is not routed through the VPN — skipping HTTP-through-TUN check")
                        onProbeSucceeded(mySession)
                        return@Thread
                    }
                    val http = httpThroughVpnProbe()
                    Log.d(TAG, "Probe $attempt/$maxAttempts HTTP via TUN: ${http.detail}")
                    if (http.success) {
                        onProbeSucceeded(mySession)
                        return@Thread
                    }
                    lastDetail = http.detail
                } else {
                    lastDetail = socks.detail
                }
                if (attempt < maxAttempts) {
                    try { Thread.sleep(3_000) } catch (_: InterruptedException) { return@Thread }
                }
            }
            if (mySession != probeSessionId) return@Thread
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
        }
    }

    /** HTTP by domain name from this process; goes through the VPN, so DNS is answered by mapdns. */
    private fun httpThroughVpnProbe(): Socks5Probe.Result {
        val urls = listOf("http://connectivitycheck.gstatic.com/generate_204", "http://example.com/")
        val failures = mutableListOf<String>()
        for (u in urls) {
            try {
                val conn = java.net.URL(u).openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 10_000
                conn.readTimeout = 10_000
                conn.instanceFollowRedirects = false
                try {
                    val code = conn.responseCode
                    if (code in 200..399) return Socks5Probe.Result(true, "HTTP $code from $u")
                    failures += "$u: HTTP $code"
                } finally {
                    conn.disconnect()
                }
            } catch (e: Exception) {
                failures += "$u: ${e.javaClass.simpleName}"
            }
        }
        return Socks5Probe.Result(false, failures.joinToString("; "))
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
                } else if (++stallFailures >= STALL_PROBE_FAILURES_BEFORE_RECONNECT) {
                    stallFailures = 0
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
            startGoClient(config)
            if (stopInProgress || gen != sessionGen.get()) {
                stopGoClient()
                return
            }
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
            val delay = OlcRtcTunnelSpec.reconnectDelayMs(attempt)
            Log.w(TAG, "Reconnect attempt $attempt failed: ${e.message}; next in ${delay}ms")
            sendStatus(MSG_RECONNECTING, "Retrying in ${delay / 1000}s: ${e.message ?: e.javaClass.simpleName}")
            scheduleReconnectAttempt(delay)
        }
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
