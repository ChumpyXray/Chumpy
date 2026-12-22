package slop.miho.chumpy.core

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.RemoteException
import android.os.StrictMode
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import slop.miho.chumpy.MainActivity
import slop.miho.chumpy.R
import slop.miho.chumpy.data.AtomicSnapshot
import slop.miho.chumpy.data.ConnectionStore
import slop.miho.chumpy.data.PerAppMode
import slop.miho.chumpy.data.TrafficFormat
import java.io.File
import java.net.InetAddress
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * The VPN itself: one service that is both the VpnService (it owns the TUN descriptor) and
 * the AIDL facade the UI talks to, modelled on v2rayNG's CoreVpnService. It runs in ":core"
 * next to [XrayCore], comes up as a foreground service on connect, and answers three start
 * paths with the same code: the app's connect command, the QS tile, and the system's own
 * Always-on restart (a null intent / the VpnService interface action) — the last only when
 * auto-reconnect says so: off, the restart is declined, the tunnel stays down and the fall
 * notice's Reconnect is the way back. Auto-reconnect owns a fall's aftermath too: answered
 * at once, the climb back beginning the moment the fall is finished — no waiting — and the
 * fall notice edited to the outcome: restored, or the failure that ended it. Three falls
 * in a row that a foreign VPN caused stand the auto-reconnect down: a fight the VPN keeps
 * winning is a loop, not a connection.
 *
 * An explicit connect replaces the VPN interface and restarts the core with the selected
 * profile so applications receive a network change and reconnect their existing sockets.
 *
 * The same reload, silent and invisible, answers the network handovering under the tunnel
 * (v2rayNG's NetworkMonitor, its shape kept): the core's outbound sockets ride the physical
 * network the system's own request names, and a switch — cellular to Wi-Fi, a Wi-Fi's own
 * reconnect — strands them on the network that went away, where a cheap ROM's radios leave
 * them half-open: writes sink in, nothing comes back, the state machine still calling the
 * tunnel up. A handover re-dials the core onto whatever now carries the traffic, silently,
 * the toggle never asked: the phone kept the tunnel alive through the switch, so the
 * re-dial is maintenance, not a bring-back — auto-reconnect is for the phones that
 * strangle tunnels, and on the ones that don't, the tunnel simply rides on. A fall the
 * re-dial cannot mend — and the revoke another VPN's arrival brings — stops the tunnel
 * and says so out loud: an alert notification with a Reconnect button of its own. The revoke is also asked for directly, every few seconds while the tunnel
 * runs: prepare() answers null exactly while this app is the system's VPN of record, so
 * a ROM that never delivers onRevoke — a dead tunnel the state machine still calls
 * up — falls the same way, seconds late at worst. And a ROM that goes further, granting
 * the other VPN without revoking this one and keeping prepare() null, is caught by the
 * same poll's other question: a VPN routing this app is never this app's own — the app
 * is excluded from its own tunnel — so a VPN transport on the active network falls the
 * tunnel too. That fall is soft on the interface: the fd stays, because this ROM removes
 * the foreign VPN together with ours the moment our own interface dies — the interface
 * retires at the next connect instead, never on the fall.
 */
class ChumpyVpnService : VpnService() {
    companion object {
        private const val TAG = "Chumpy/VpnService"
        private const val CHANNEL_ID = "chumpy-core"
        private const val NOTIFICATION_ID = 1

        /** The interrupted-tunnel alert's own channel and slot — never the running one's. */
        private const val ALERT_CHANNEL_ID = "chumpy-alerts"
        private const val ALERT_NOTIFICATION_ID = 2

        /**
         * The TUN interface a soft fall left standing. A foreign VPN holding the system
         * cannot be torn down together with ours — this ROM removes the newcomer when the
         * authorized VPN's own interface dies — so the fd outlives the service instead,
         * retiring at the next connect or with the process. Companion-level on purpose:
         * the service may die long before either happens.
         */
        @Volatile
        private var keptTun: ParcelFileDescriptor? = null

        /**
         * How long a handover waits before its re-dial: switches flap — a Wi-Fi reconnect
         * bounces the underlying network around — and every flap restarts the wait, so a
         * storm folds into one re-dial (v2rayNG's own debounce).
         */
        private const val HANDOVER_DEBOUNCE_MILLIS = 1_000L

        /**
         * How often the authorization is re-asked while the tunnel runs. prepare() answers
         * null exactly while this app is the system's VPN of record, so a ROM that never
         * delivers onRevoke leaves a dead VPN claiming to be up for at most this long —
         * and no longer.
         */
        private const val AUTHORIZATION_CHECK_MILLIS = 5_000L

        /**
         * How many times in a row auto-reconnect may answer a foreign-VPN fall before it
         * stands down: each answer is a fight for the slot, and a fight the VPN keeps
         * winning is a loop otherwise. Reset the moment a tunnel stays up.
         */
        private const val AUTO_RECONNECT_ATTEMPT_CAP = 3
        private const val TRAFFIC_SAMPLE_MILLIS = 30_000L
        private const val NOTIFICATION_SPEED_MILLIS = 2_000L
        private const val REQUEST_RECYCLE_RESTART = 99
        private const val PENDING_RESTART_TTL_MILLIS = 30_000L

        const val ACTION_CONNECT = "slop.miho.chumpy.core.CONNECT"
        private const val ACTION_RECYCLE_RESTART = "slop.miho.chumpy.core.RECYCLE_RESTART"
        private const val ACTION_RESTORE_NOTIFICATION = "slop.miho.chumpy.core.RESTORE_NOTIFICATION"
        const val ACTION_DISCONNECT = "slop.miho.chumpy.core.DISCONNECT"

        /** The TUN's own address; the core receives everything routed into it. */
        private const val TUN_ADDRESS = "172.19.0.1"
        private const val TUN_PREFIX = 30
        private const val TUN_IPV6_ADDRESS = "fd00:19::1"
        private const val TUN_IPV6_PREFIX = 126
        private const val TUN_MTU = 1500

        /**
         * The tunnel's LAN-friendly shape, the "bypass LAN" preset's own blocks: they
         * add up to the public internet only. One 0.0.0.0/0 route would swallow the
         * local network as well, and while the core's routing rules send private
         * ranges direct, the detour still costs LAN apps their broadcast and multicast
         * shouts: a discovery packet that enters the tunnel lands on the core's own
         * sockets, which cannot broadcast on the LAN's behalf — exactly how KDE
         * Connect breaks under a full tunnel. The blocks leave out the private ranges
         * (10/8, 172.16/12, 192.168/16) and the 224–255 tail (multicast, the reserved
         * class E, and the 255.255.255.255 broadcast) — v2rayNG's "bypass LAN" preset
         * without its 240/4 entry, so the global broadcast stays local too. Loopback
         * never reaches the route table — the kernel's local table wins first — and
         * the core's own traffic is excluded from the VPN anyway, so the only traffic
         * whose path changes is the LAN's: it rides the physical network as if the
         * VPN were off.
         */
        internal val ROUTED_IP_BLOCKS = listOf(
            "0.0.0.0" to 5,
            "8.0.0.0" to 7,
            "11.0.0.0" to 8,
            "12.0.0.0" to 6,
            "16.0.0.0" to 4,
            "32.0.0.0" to 3,
            "64.0.0.0" to 2,
            "128.0.0.0" to 3,
            "160.0.0.0" to 5,
            "168.0.0.0" to 6,
            "172.0.0.0" to 12,
            "172.32.0.0" to 11,
            "172.64.0.0" to 10,
            "172.128.0.0" to 9,
            "173.0.0.0" to 8,
            "174.0.0.0" to 7,
            "176.0.0.0" to 4,
            "192.0.0.0" to 9,
            "192.128.0.0" to 11,
            "192.160.0.0" to 13,
            "192.169.0.0" to 16,
            "192.170.0.0" to 15,
            "192.172.0.0" to 14,
            "192.176.0.0" to 12,
            "192.192.0.0" to 10,
            "193.0.0.0" to 8,
            "194.0.0.0" to 7,
            "196.0.0.0" to 6,
            "200.0.0.0" to 5,
            "208.0.0.0" to 4,
        )

        fun startConnect(context: Context) {
            context.startForegroundService(
                Intent(context, ChumpyVpnService::class.java).setAction(ACTION_CONNECT),
            )
        }

        fun startDisconnect(context: Context) {
            val intent = Intent(context, ChumpyVpnService::class.java).setAction(ACTION_DISCONNECT)
            // When running in foreground, startService is permitted even from background;
            // if it throws IllegalStateException on Android 8+, the service is not in
            // foreground anyway, so stopService tears down any idle instance without
            // risking ForegroundServiceStartNotAllowedException on Android 12+.
            try {
                context.startService(intent)
            } catch (_: IllegalStateException) {
                runCatching { context.stopService(Intent(context, ChumpyVpnService::class.java)) }
            }
        }
    }

    private val delayScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val binder = object : ITunnelService.Stub() {
        override fun connect() {
            // Same path as the intent route: through onStartCommand, in one place.
            startService(Intent(this@ChumpyVpnService, ChumpyVpnService::class.java).setAction(ACTION_CONNECT))
        }

        override fun disconnect() {
            startService(Intent(this@ChumpyVpnService, ChumpyVpnService::class.java).setAction(ACTION_DISCONNECT))
        }

        override fun connectedAtMillis(): Long = XrayCore.upSince()

        override fun trafficBytes(): LongArray = XrayCore.trafficBytes()

        override fun measureDelay(configJson: String?, testUrl: String?, result: IDelayResult?) {
            if (result == null) return
            var delay = -1L
            delayScope.launch {
                delay = measureIsolatedLatency(this@ChumpyVpnService, configJson.orEmpty(), testUrl.orEmpty())
            }.invokeOnCompletion { reportDelay(result, delay) }
        }

        override fun measureLiveDelay(testUrl: String?): Long =
            XrayCore.measureLiveDelay(testUrl.orEmpty())

        override fun coreVersion(): String = XrayCore.coreVersion()

        override fun coreLogs(): String = XrayCore.coreLogs()

        override fun registerCallback(callback: ITunnelCallback?) {
            if (callback != null) XrayCore.register(callback)
        }

        override fun unregisterCallback(callback: ITunnelCallback?) {
            if (callback != null) XrayCore.unregister(callback)
        }
    }

    private fun reportDelay(result: IDelayResult, delay: Long) {
        try {
            result.onResult(delay)
        } catch (_: RemoteException) {
            // The requesting process has disconnected.
        }
    }

    // Read from the connectivity callbacks' thread as well as the worker — the watch's
    // underlying-networks declaration asks whether the interface stands.
    @Volatile
    private var tunInterface: ParcelFileDescriptor? = null


    /** All VPN setup/teardown runs here; concurrent commands are collapsed by the lock. */
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "vpn-worker") }
    private val commandGeneration = AtomicInteger(0)

    @Volatile
    private var destroyed = false

    @Volatile
    private var latestStartId = 0

    /**
     * The physical network the tunnel last rode, as the system's own request names it —
     * null from [onLost] until the next [onAvailable]. [Volatile][Volatile] because the
     * connectivity callbacks arrive off this service's threads.
     */
    @Volatile
    private var upstream: Network? = null

    @Volatile
    private var upstreamAddresses: Set<InetAddress> = emptySet()

    /** Whether the watch's first report already named the network we are on. */
    @Volatile
    private var watchSeeded = false

    @Volatile
    private var watching = false

    /** The watch's own handle on the connectivity service, for the default's transports. */
    @Volatile
    private var connectivityManager: ConnectivityManager? = null

    /**
     * Bumped every time the watch stops: a re-dial from an older watch drops instead of
     * bringing a stopped tunnel back — nothing resurrects the VPN after a revoke.
     */
    private val watchGeneration = AtomicInteger(0)

    /** The handover timer's own looper; holds re-dials and authorization checks only. */
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var screenInteractive = true

    @Volatile
    private var notificationSpeedEnabled = false

    @Volatile
    private var lastNotificationSpeedLine: String? = null

    private var screenStateReceiver: BroadcastReceiver? = null

    private val trafficSample: Runnable = Runnable {
        if (destroyed || !XrayCore.isRunning) return@Runnable
        worker.execute {
            if (XrayCore.isRunning) {
                XrayCore.sampleTraffic()
                scheduleTrafficSample()
            }
        }
    }

    private fun scheduleTrafficSample() {
        mainHandler.post {
            mainHandler.removeCallbacks(trafficSample)
            if (!destroyed && XrayCore.isRunning) {
                mainHandler.postDelayed(trafficSample, TRAFFIC_SAMPLE_MILLIS)
            }
        }
    }

    private val notificationSpeedSample: Runnable = Runnable {
        if (destroyed || !screenInteractive || !notificationSpeedEnabled || !XrayCore.isRunning) return@Runnable
        worker.execute {
            if (destroyed || !screenInteractive || !notificationSpeedEnabled || !XrayCore.isRunning) return@execute
            if (XrayCore.currentStatus().state != TunnelState.UP) return@execute
            val rates = XrayCore.sampleNotificationSpeed()
            val speedLine = TrafficFormat.formatDualRate(rates[0], rates[1])
            if (speedLine != lastNotificationSpeedLine) {
                lastNotificationSpeedLine = speedLine
                mainHandler.post {
                    if (!destroyed && screenInteractive && notificationSpeedEnabled &&
                        XrayCore.currentStatus().state == TunnelState.UP) {
                        getSystemService(NotificationManager::class.java)
                            ?.notify(NOTIFICATION_ID, buildNotification(speedLine))
                    }
                }
            }
            scheduleNotificationSpeed()
        }
    }

    private fun scheduleNotificationSpeed(delayMillis: Long = NOTIFICATION_SPEED_MILLIS) {
        mainHandler.post {
            mainHandler.removeCallbacks(notificationSpeedSample)
            if (!destroyed && screenInteractive && notificationSpeedEnabled &&
                XrayCore.isRunning && XrayCore.currentStatus().state == TunnelState.UP) {
                mainHandler.postDelayed(notificationSpeedSample, delayMillis)
            }
        }
    }

    private fun stopNotificationSpeed() {
        lastNotificationSpeedLine = null
        mainHandler.post {
            mainHandler.removeCallbacks(notificationSpeedSample)
        }
    }

    private fun pendingRestartFile(): File =
        File(File(filesDir, "core").apply { mkdirs() }, "pending-restart")

    private fun recycleRestartIntent(): PendingIntent =
        PendingIntent.getForegroundService(
            this,
            REQUEST_RECYCLE_RESTART,
            Intent(this, ChumpyVpnService::class.java).setAction(ACTION_RECYCLE_RESTART),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    @Synchronized
    private fun clearPendingRestart() {
        runCatching { pendingRestartFile().delete() }
        runCatching {
            getSystemService(AlarmManager::class.java)?.cancel(recycleRestartIntent())
        }
    }

    @Synchronized
    private fun consumePendingRestart(): Boolean {
        val file = pendingRestartFile()
        val raw = runCatching { AtomicSnapshot.read(file) }.getOrNull()
        runCatching { file.delete() }
        val timestamp = raw?.trim()?.toLongOrNull() ?: return false
        return System.currentTimeMillis() - timestamp in 0..PENDING_RESTART_TTL_MILLIS
    }

    @Synchronized
    private fun recycleCoreForRestart(command: Int) {
        // Disconnect may have arrived while waiting for the native loop to stop.
        if (destroyed || command != commandGeneration.get()) return
        Log.w(TAG, "Core shutdown is wedged during restart; recycling :core process cleanly")
        stopTunnelWatch()
        closeTun()
        closeKeptTun()
        runCatching {
            AtomicSnapshot.write(pendingRestartFile(), System.currentTimeMillis().toString())
        }
        runCatching {
            getSystemService(AlarmManager::class.java)?.set(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + 350L,
                recycleRestartIntent(),
            )
        }
        XrayCore.publish(TunnelStatus(TunnelState.CONNECTING))
        XrayCore.recycleProcessSoon(150L)
    }

    /** Set by the auto-reconnect: the next tunnel outcome — up, or failed — edits the fall notice. */
    @Volatile
    private var announceAutoReconnect = false

    /** Consecutive auto-reconnect answers to foreign-VPN falls; reset by a tunnel that stays up. */
    @Volatile
    private var autoReconnectAttempts = 0

    /**
     * The authorization self-check: prepare() is a pure query, no dialog, and it answers
     * null exactly while this app is the system's VPN of record. A non-null answer while
     * the loop runs means the authorization was pulled out from under us — another app's
     * VPN was granted, or the user revoked in settings — and the ROM never told
     * [onRevoke] about it: the tunnel stands dead with the state machine still calling
     * it up. It falls here instead, the same way: stopped, and said out loud.
     *
     * The same poll asks one more thing the ROM may lie about: whether a VPN *other than
     * this one* now routes this app. The app stands outside its own tunnel (the core's
     * sockets must not loop back in), so a VPN seen carrying us is never ours — another
     * VPN took the system over, and a ROM that grants it without revoking us and keeps
     * prepare() answering null leaves the tunnel just as dead, just as silently. The
     * active network's own transports say it straight, consent or no consent.
     */
    private val authorizationCheck: Runnable = Runnable {
        if (destroyed || !watching) return@Runnable
        worker.execute {
            if (!watching || !XrayCore.isRunning) return@execute
            // The foreign VPN is asked first: while it holds the system, prepare() keeps
            // answering null on this ROM, and it is our own interface teardown — not the
            // consent — that would take the newcomer down with us.
            val foreign = foreignVpnHoldsTheDefault()
            if (foreign || prepare(this) != null) {
                Log.w(TAG, "The VPN authorization is gone - or another VPN holds the default - and onRevoke never came; stopping")
                val auto = ConnectionStore.autoReconnectFresh(this)
                if (foreign && auto) autoReconnectAttempts++
                // The promise text only while the answer is coming: beyond the cap, the
                // notice states the fall and leaves it to the user's own hand.
                val answering = foreign && auto && autoReconnectAttempts <= AUTO_RECONNECT_ATTEMPT_CAP
                stopVpn(
                    getString(
                        if (answering) R.string.notif_interrupted_auto
                        else R.string.notif_interrupted_revoked,
                    ),
                    keepTun = foreign,
                    reconnectAfter = answering,
                )
            } else {
                // A tunnel that stays up forgives the count: whatever fought it before,
                // this one holds.
                autoReconnectAttempts = 0
                mainHandler.postDelayed(authorizationCheck, AUTHORIZATION_CHECK_MILLIS)
            }
        }
    }

    /**
     * Whether a VPN other than this one routes this app's traffic now — the app is
     * excluded from its own tunnel, so a VPN transport on the active network means the
     * carrier is someone else's.
     */
    @Suppress("DEPRECATION")
    private fun foreignVpnHoldsTheDefault(): Boolean {
        // The service handle falls back to a fresh lookup: the watch outlives the tunnel
        // watch's own teardown, which nulls the cached one.
        val connectivity = connectivityManager
            ?: getSystemService(ConnectivityManager::class.java)
            ?: return false
        val active = connectivity.activeNetwork ?: return false
        val caps = connectivity.getNetworkCapabilities(active) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }

    private fun applyUnderlyingNetwork(network: Network?) {
        if (tunInterface == null) return
        try {
            // Passing null hands underlying network tracking back to the system default
            // rather than emptyArray() (which marks the VPN as having zero upstream
            // networks and can leave apps offline if a ROM skips a subsequent onAvailable).
            setUnderlyingNetworks(if (network != null) arrayOf(network) else null)
        } catch (e: Exception) {
            Log.w(TAG, "Could not update underlying network", e)
        }
    }

    /**
     * Watches the network that carries the tunnel, v2rayNG's way: the plain
     * registerDefaultNetworkCallback would report the VPN's own interface as the default
     * network the moment it stands up, so the physical network is requested by its
     * capabilities instead — the request asks for THE default network, not every network
     * that fits (and CHANGE_NETWORK_STATE is what lets it be made).
     */
    private val networkWatch = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val previous = upstream
            upstream = network
            upstreamAddresses = emptySet()
            // Declare what carries the VPN: the system's picture of the tunnel — its
            // meteredness above all — follows the real network, not the one that died.
            applyUnderlyingNetwork(network)
            if (!watchSeeded) {
                // The registration's own first report names the network we started on.
                watchSeeded = true
                return
            }
            // A change — or a network come back from a total loss, the Wi-Fi-only
            // reconnect that never bounces through cellular — hands the core over.
            if (previous != network) scheduleHandover()
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            if (networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return
            if (!networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return
            val previous = upstream
            if (previous == null || previous == network) {
                upstream = network
                applyUnderlyingNetwork(network)
                if (previous == null && watchSeeded) {
                    scheduleHandover()
                }
            }
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            if (network != upstream) return
            applyUnderlyingNetwork(network)
            val addresses = linkProperties.linkAddresses
                .mapNotNull { it.address }
                .filterNot { it.isLinkLocalAddress || it.isLoopbackAddress }
                .toSet()
            val previousAddresses = upstreamAddresses
            if (addresses.isNotEmpty()) {
                upstreamAddresses = addresses
                if (watchSeeded && previousAddresses.isNotEmpty() && previousAddresses != addresses) {
                    scheduleHandover()
                }
            }
        }

        override fun onLost(network: Network) {
            if (network != upstream) return
            upstream = null
            upstreamAddresses = emptySet()
            applyUnderlyingNetwork(null)
        }
    }

    override fun onCreate() {
        super.onCreate()
        // The gomobile runtime makes blocking calls from threads we don't control.
        val policy = StrictMode.ThreadPolicy.Builder().permitAll().build()
        StrictMode.setThreadPolicy(policy)
        XrayCore.init(this)
        screenInteractive = getSystemService(PowerManager::class.java)?.isInteractive != false
        notificationSpeedEnabled = ConnectionStore.current(this).notificationSpeed
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        screenInteractive = false
                        mainHandler.removeCallbacks(notificationSpeedSample)
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        screenInteractive = true
                        if (!destroyed && notificationSpeedEnabled && XrayCore.isRunning) {
                            worker.execute {
                                XrayCore.resetNotificationTrafficBaseline()
                                scheduleNotificationSpeed(1_000L)
                            }
                        }
                    }
                }
            }
        }
        runCatching {
            registerReceiver(
                receiver,
                IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_SCREEN_ON)
                },
            )
            screenStateReceiver = receiver
        }
        @Suppress("DEPRECATION")
        val observer = object : android.os.FileObserver(filesDir.absolutePath, MOVED_TO or CLOSE_WRITE) {
            override fun onEvent(event: Int, path: String?) {
                if (path == slop.miho.chumpy.data.SettingsStore.TILE_SETTINGS_FILE) {
                    mainHandler.post { if (!destroyed && XrayCore.isRunning) ensureForeground() }
                } else if (path == "connection-settings.json") {
                    val enabled = ConnectionStore.current(this@ChumpyVpnService).notificationSpeed
                    if (enabled != notificationSpeedEnabled) {
                        notificationSpeedEnabled = enabled
                        if (enabled) {
                            worker.execute {
                                XrayCore.resetNotificationTrafficBaseline()
                                lastNotificationSpeedLine = TrafficFormat.formatDualRate(0L, 0L)
                                mainHandler.post {
                                    if (!destroyed && XrayCore.isRunning) ensureForeground()
                                }
                                scheduleNotificationSpeed()
                            }
                        } else {
                            stopNotificationSpeed()
                            mainHandler.post {
                                if (!destroyed && XrayCore.isRunning) ensureForeground()
                            }
                        }
                    }
                }
            }
        }
        settingsObserver = observer
        observer.startWatching()
    }

    override fun onBind(intent: Intent) =
        if (intent.action == SERVICE_INTERFACE) super.onBind(intent) else binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        if (intent?.action == ACTION_RESTORE_NOTIFICATION) {
            if (XrayCore.currentStatus().state in setOf(TunnelState.UP, TunnelState.CONNECTING)) {
                mainHandler.postDelayed({ restoreNotificationIfMissing() }, 250L)
                return START_STICKY
            }
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // Foreground before anything heavy: the start contract requires it within seconds.
        ensureForeground()
        // Always-on restarts from the OS deliver the VpnService interface action, or null.
        val systemVpnStart = intent == null || intent.action == VpnService.SERVICE_INTERFACE
        val recycleStart = intent?.action == ACTION_RECYCLE_RESTART
        val pendingRestart = (systemVpnStart || recycleStart) && consumePendingRestart()
        if (recycleStart && !pendingRestart) {
            // A cancelled or expired alarm must not start a new VPN session.
            if (XrayCore.currentStatus().state == TunnelState.DOWN) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
                return START_NOT_STICKY
            }
            return START_STICKY
        }
        // The flag read off the file, not this process's prefs cache: the UI wrote it,
        // and the cache never saw that write.
        if (systemVpnStart && !pendingRestart && !ConnectionStore.autoReconnectFresh(this)) {
            // The system wants its VPN back — the always-on engine's restart, the sticky
            // resurrection after the core process died — but nobody asked for it.
            // Auto-reconnect off: the tunnel stays down, and the alert's Reconnect is
            // the way back by the user's own hand. On, the restart is the auto-reconnect
            // itself: the tunnel comes back at once, wherever it fell.
            Log.i(TAG, "System restart declined: auto-reconnect is off")
            stopVpn(getString(R.string.notif_interrupted_off))
            return START_NOT_STICKY
        }
        val action = if (systemVpnStart) ACTION_CONNECT else intent.action
        when (action) {
            ACTION_DISCONNECT -> stopVpn()
            else -> startOrReloadVpn()
        }
        return START_STICKY
    }

    override fun onRevoke() {
        // The system took the VPN away (revoked, or another VPN took over): the tunnel
        // falls the way v2rayNG's does — down, now, and said out loud, the alert's
        // Reconnect being the way back. Auto-reconnect on: the fall is answered at once.
        Log.w(TAG, "VPN revoked")
        stopVpn(
            getString(R.string.notif_interrupted_revoked),
            reconnectAfter = ConnectionStore.autoReconnectFresh(this) &&
                ++autoReconnectAttempts <= AUTO_RECONNECT_ATTEMPT_CAP,
        )
    }

    override fun onDestroy() {
        super.onDestroy()
        destroyed = true
        screenStateReceiver?.let { runCatching { unregisterReceiver(it) } }
        screenStateReceiver = null
        stopNotificationSpeed()
        settingsObserver?.stopWatching()
        settingsObserver = null
        commandGeneration.incrementAndGet()
        stopTunnelWatch()
        worker.execute {
            XrayCore.stopLoop()
            closeTun()
            XrayCore.publish(TunnelStatus(TunnelState.DOWN))
        }
        worker.shutdown()
        delayScope.cancel()
        LatencyProbeClient.close()
        cancelNotification()
    }

    // Clearing the notification delivers a fresh service start ID without changing
    // the tunnel command. Resolve it on the same thread as onStartCommand.
    private fun finishStoppedCommand(command: Int) {
        mainHandler.post {
            if (!destroyed && commandGeneration.get() == command && XrayCore.currentStatus().state == TunnelState.DOWN) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelfResult(latestStartId)
            }
        }
    }

    private fun startOrReloadVpn() {
        val generation = commandGeneration.incrementAndGet()
        clearPendingRestart()
        XrayCore.publish(TunnelStatus(TunnelState.CONNECTING))
        worker.execute {
            if (generation != commandGeneration.get()) return@execute
            // A new attempt supersedes whatever fall the last one announced.
            cancelAlert()
            try {
                if (prepare(this) != null) {
                    throw SecurityException(getString(R.string.error_vpn_not_authorized))
                }
                val config = CoreConfigFile.readConfig(this)
                    ?: throw IllegalStateException(getString(R.string.error_no_config))
                val connection = ConnectionStore.current(this)
                stopTunnelWatch()
                if (!XrayCore.stopLoop(forRestart = true) || XrayCore.isTerminating()) {
                    recycleCoreForRestart(generation)
                    return@execute
                }
                closeTun()
                closeKeptTun()
                val tun = establishTun(connection.perAppMode, connection.bypassedApps, connection.bypassLan)
                    ?: throw IllegalStateException(getString(R.string.error_tun_creation))
                tunInterface = tun
                XrayCore.startLoop(config, tun.fd)?.let { throw it }
                if (generation != commandGeneration.get()) return@execute
                XrayCore.publish(TunnelStatus(TunnelState.UP))
                // The guards ride with the running tunnel: handovers under it re-dial it,
                // and the authorization check catches the revoke a ROM never reports.
                startTunnelWatch()
                scheduleTrafficSample()
                notificationSpeedEnabled = connection.notificationSpeed
                XrayCore.resetNotificationTrafficBaseline()
                lastNotificationSpeedLine = if (notificationSpeedEnabled) {
                    TrafficFormat.formatDualRate(0L, 0L)
                } else {
                    null
                }
                scheduleNotificationSpeed()
                if (announceAutoReconnect) {
                    announceAutoReconnect = false
                    notifyReconnected()
                }
                ensureForeground()
            } catch (e: Exception) {
                if (generation != commandGeneration.get()) return@execute
                XrayCore.recordTunnelFailure("Failed to bring the tunnel up", e)
                if (announceAutoReconnect) {
                    // The auto-reconnect's own outcome: the notice that promised the climb
                    // back now says how it ended. Reconnect stays its action — the user's
                    // own hand can try what the automation could not.
                    announceAutoReconnect = false
                    notifyReconnectFailed(describe(e))
                }
                stopTunnelWatch()
                XrayCore.stopLoop()
                closeTun()
                XrayCore.publish(TunnelStatus(TunnelState.DOWN, describe(e)))
                finishStoppedCommand(generation)
            }
        }
    }

    /**
     * [keepTun] is the soft fall — for the foreign-VPN takeover, where this ROM removes
     * the newcomer's VPN together with ours the moment our own interface dies. The
     * interface stands down without dying: nothing routes into it anymore, the core has
     * stopped, only the fd stays, retiring at the next connect or with the process.
     *
     * [reconnectAfter] is auto-reconnect's answer: the moment the fall is finished, the
     * climb back begins — no waiting, the next tunnel goes up at once, and its outcome
     * (up, or failed) is what the fall notice is edited to say.
     */
    private fun stopVpn(interruptionReason: String? = null, keepTun: Boolean = false, reconnectAfter: Boolean = false) {
        val generation = commandGeneration.incrementAndGet()
        if (!reconnectAfter) clearPendingRestart()
        // The watch goes first: no handover may schedule behind a stop, and one already
        // waiting must die with it — nothing brings the tunnel back from the dead.
        stopTunnelWatch()
        stopNotificationSpeed()
        // A stop retires the fall notice too: the tunnel is down by the user's own hand,
        // not fallen; the next connect is a tap in the app, not a rescue.
        cancelAlert()
        XrayCore.publish(TunnelStatus(TunnelState.DISCONNECTING))
        worker.execute {
            var recycled = false
            try {
                stopTunnelWatch()
                val stoppedCleanly = XrayCore.stopLoop(forRestart = reconnectAfter)
                if (!stoppedCleanly && reconnectAfter && generation == commandGeneration.get()) {
                    recycled = true
                    recycleCoreForRestart(generation)
                    return@execute
                }
                if (keepTun) {
                    keptTun = tunInterface
                    tunInterface = null
                } else {
                    closeTun()
                }
            } finally {
                if (!recycled) {
                    XrayCore.publish(TunnelStatus(TunnelState.DOWN))
                    if (interruptionReason != null) {
                        notifyInterrupted(interruptionReason)
                    }
                    if (reconnectAfter && generation == commandGeneration.get()) {
                        // The answer the toggle promised: no waiting, the climb back begins
                        // the moment the fall is finished. The outcome edits the notice.
                        Log.i(TAG, "Auto-reconnect: answering the fall at once")
                        announceAutoReconnect = true
                        startOrReloadVpn()
                    } else if (generation == commandGeneration.get()) {
                        finishStoppedCommand(generation)
                    }
                }
            }
        }
    }

    /**
     * Starts the handover's re-dial after the debounce; a watch that stopped meanwhile
     * drops its own timer's callback by the generation check.
     *
     * A handover is not a fall, so the toggle has no word here: the phone carried the
     * tunnel through the switch — the fd stands, the state machine calls the tunnel up —
     * and the re-dial is silent maintenance, not a bring-back. Auto-reconnect is for the
     * phones that strangle the tunnel on their own; on the ones that don't, the tunnel
     * rides on. A foreign VPN's arrival still fires this watch first, its network reading
     * as the new one under the tunnel — the re-dial may chain through the newcomer for a
     * moment, and the authorization poll falls the tunnel properly within seconds of it.
     */
    private fun scheduleHandover() {
        if (destroyed || !watching) return
        val generation = watchGeneration.get()
        pendingHandover?.let { mainHandler.removeCallbacks(it) }
        val handover = Runnable {
            if (generation == watchGeneration.get() && XrayCore.isRunning) {
                worker.execute { redialCore(generation) }
            }
        }
        pendingHandover = handover
        mainHandler.postDelayed(handover, HANDOVER_DEBOUNCE_MILLIS)
        Log.i(TAG, "The network under the tunnel changed; re-dialing in ${HANDOVER_DEBOUNCE_MILLIS}ms")
    }

    private var pendingHandover: Runnable? = null
    private var settingsObserver: android.os.FileObserver? = null

    /**
     * The handover re-dial itself, v2rayNG's reload: silent — the interface, the
     * notification, the status line all stay, the core loop restarts and every outbound
     * dials on the network that now carries the traffic. The generation check is the
     * ownership check: a watch that stopped between the timer and here drops this, and
     * nothing resurrects a stopped tunnel. A re-dial that cannot mend the tunnel brings
     * it down properly and says so — the alert's Reconnect is the way back.
     */
    private fun redialCore(generation: Int) {
        val command = commandGeneration.get()
        if (generation != watchGeneration.get() || !XrayCore.isRunning) return
        try {
            if (!XrayCore.stopLoop(forRestart = true) || XrayCore.isTerminating()) {
                recycleCoreForRestart(command)
                return
            }
            val config = CoreConfigFile.readConfig(this)
                ?: throw IllegalStateException(getString(R.string.error_no_config))
            XrayCore.startLoop(config, XrayCore.currentTunFd(), preservePort = true)?.let { throw it }
            scheduleTrafficSample()
            XrayCore.resetNotificationTrafficBaseline()
            scheduleNotificationSpeed()
            Log.i(TAG, "The core re-dialed onto the network now under it")
        } catch (e: Exception) {
            XrayCore.recordTunnelFailure("The handover re-dial failed", e)
            stopTunnelWatch()
            XrayCore.stopLoop()
            closeTun()
            XrayCore.publish(TunnelStatus(TunnelState.DOWN, describe(e)))
            notifyInterrupted(describe(e))
            finishStoppedCommand(command)
        }
    }

    /**
     * Begins the guards that ride with the running tunnel: the network watch that hands
     * the core over, and the authorization self-check that catches the revoke a ROM
     * never reports. Idempotent.
     */
    private fun startTunnelWatch() {
        if (watching) return
        val connectivity = getSystemService(ConnectivityManager::class.java) ?: return
        connectivityManager = connectivity
        watching = true
        upstream = null
        upstreamAddresses = emptySet()
        watchSeeded = false
        try {
            connectivity.requestNetwork(
                NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                    .build(),
                networkWatch,
            )
            mainHandler.removeCallbacks(authorizationCheck)
            mainHandler.postDelayed(authorizationCheck, AUTHORIZATION_CHECK_MILLIS)
        } catch (e: Exception) {
            watching = false
            connectivityManager = null
            Log.w(TAG, "Requesting the default network failed; handovers go unwatched", e)
        }
    }

    /**
     * Stops the guards: the pending re-dial and the authorization check die with their
     * timers, the generation moves so a re-dial already on the worker drops, and the
     * tracked network is forgotten. Idempotent, and safe from every teardown path.
     */
    private fun stopTunnelWatch() {
        mainHandler.removeCallbacksAndMessages(null)
        watchGeneration.incrementAndGet()
        upstream = null
        upstreamAddresses = emptySet()
        watchSeeded = false
        connectivityManager = null
        if (!watching) return
        watching = false
        try {
            getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(networkWatch)
        } catch (_: Exception) {
            // The system already forgot the callback — the watch is down either way.
        }
    }

    private fun establishTun(mode: PerAppMode, packages: Set<String>, bypassLan: Boolean): ParcelFileDescriptor? {
        val builder = Builder()
            .setMtu(TUN_MTU)
            .addAddress(TUN_ADDRESS, TUN_PREFIX)
            .addAddress(TUN_IPV6_ADDRESS, TUN_IPV6_PREFIX)
            .apply {
                if (bypassLan) {
                    ROUTED_IP_BLOCKS.forEach { (address, prefix) -> addRoute(address, prefix) }
                    // Global unicast only, so local IPv6 discovery and private LAN stay local.
                    addRoute("2000::", 3)
                } else {
                    addRoute("0.0.0.0", 0)
                    addRoute("::", 0)
                }
            }
            .addDnsServer("1.1.1.1")
            .addDnsServer("8.8.8.8")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }
        // The core's own sockets must not route back into the tunnel: the app package is
        // excluded from the VPN, and the UI reaches the core's local socks inbound over
        // loopback instead (v2rayNG's arrangement, and every tun-based client's).
        when (mode) {
            PerAppMode.OFF -> disallowOwnPackage(builder)
            PerAppMode.BYPASS -> {
                disallowOwnPackage(builder)
                packages.forEach { pkg -> disallow(builder, pkg) }
            }
            PerAppMode.ONLY -> {
                // The inverse list: only the picked apps ride the tunnel. An allowed list
                // already excludes everything else — our own package included, which is
                // why the own-package disallow is not added beside it (the platform
                // refuses both lists at once). With nothing picked there is no tunnel to
                // shape: fail loudly rather than quietly proxying the whole phone.
                val picked = packages - packageName
                if (picked.isEmpty()) throw IllegalStateException(getString(R.string.per_app_only_empty))
                var allowedCount = 0
                picked.forEach { pkg ->
                    try {
                        builder.addAllowedApplication(pkg)
                        allowedCount++
                    } catch (e: PackageManager.NameNotFoundException) {
                        Log.w(TAG, "Proxied app not found: $pkg")
                    }
                }
                if (allowedCount == 0) throw IllegalStateException(getString(R.string.per_app_only_empty))
            }
        }
        return builder.establish()
    }

    private fun disallowOwnPackage(builder: Builder) {
        try {
            builder.addDisallowedApplication(packageName)
        } catch (e: PackageManager.NameNotFoundException) {
            Log.wtf(TAG, "Own package not found", e)
        }
    }

    private fun disallow(builder: Builder, pkg: String) {
        try {
            builder.addDisallowedApplication(pkg)
        } catch (e: PackageManager.NameNotFoundException) {
            Log.w(TAG, "Bypassed app not found: $pkg")
        }
    }

    private fun closeTun() {
        try {
            tunInterface?.close()
        } catch (_: Exception) {
        }
        tunInterface = null
    }

    /** Retires the interface a soft fall left standing; its teardown is ours to own. */
    private fun closeKeptTun() {
        try {
            keptTun?.close()
        } catch (_: Exception) {
        }
        keptTun = null
    }

    private fun describe(e: Exception): String =
        e.message ?: getString(R.string.error_unknown)

    private fun ensureForeground() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_vpn),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                setShowBadge(false)
                description = getString(R.string.notif_channel_vpn_desc)
            },
        )
        startForeground(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(speedLine: String? = lastNotificationSpeedLine): Notification {
        val intent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val status = XrayCore.currentStatus()
        val profile = CoreConfigFile.readProfileName(this)?.let(::stripFlag)
            ?: getString(R.string.notif_profile_unknown)
        val subscription = CoreConfigFile.readSubscriptionName(this)
        // The app's name and the state it is in share the title — "Chumpy • Connected" —
        // and the line under it tells the hop the home card does: the subscription, an
        // arrow, then the region — its flag emoji lifted off the way the list does. The
        // "→" renders crooked in the notification's system font; the "›" chevron — the
        // text twin of the chevron the cards point with — sits straight everywhere.
        val state = when (status.state) {
            TunnelState.UP -> getString(R.string.notif_connected)
            TunnelState.CONNECTING -> getString(R.string.notif_connecting)
            else -> getString(R.string.notif_disconnected)
        }
        val title = getString(R.string.app_name) + " " + getString(R.string.notif_separator) + " " + state
        val baseText = if (subscription != null) "$subscription › $profile" else profile
        val text = if (status.state == TunnelState.UP && notificationSpeedEnabled && !speedLine.isNullOrEmpty()) {
            "$baseText • $speedLine"
        } else {
            baseText
        }
        // The notification's own off switch: the same disconnect path the app and the QS
        // tile take, without opening anything.
        val disconnect = PendingIntent.getService(
            this,
            1,
            Intent(this, ChumpyVpnService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = Notification.Builder(this, CHANNEL_ID)
        builder
            .setSmallIcon(R.drawable.ic_notification_vpn)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(intent)
            .setOngoing(true)
            .setDeleteIntent(PendingIntent.getService(this, 2,
                Intent(this, ChumpyVpnService::class.java).setAction(ACTION_RESTORE_NOTIFICATION),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setOnlyAlertOnce(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        if (status.state == TunnelState.UP) {
            // The uptime lives where the posted time usually sits: a chronometer the
            // system itself runs from the moment the tunnel came up — it ticks on its
            // own, no re-posting round needed.
            builder.setWhen(XrayCore.upSince()).setUsesChronometer(true)
        } else {
            builder.setShowWhen(false)
        }
        if (status.state == TunnelState.UP || status.state == TunnelState.CONNECTING) {
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_power),
                    getString(R.string.notif_action_disconnect),
                    disconnect,
                ).build(),
            )
        }
        return builder.build()
    }

    private fun restoreNotificationIfMissing() {
        if (destroyed || XrayCore.currentStatus().state !in setOf(TunnelState.UP, TunnelState.CONNECTING)) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled()) return
        if (manager.activeNotifications.none { it.id == NOTIFICATION_ID }) ensureForeground()
    }

    private fun cancelNotification() {
        getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
    }

    /**
     * The fall notice: the tunnel stood and fell — another VPN took the tunnel away, or a
     * handover's re-dial could not bring it back — and the line under the title says which.
     * Reconnect is the row's action: the connect path in one tap, no app opening. Its own
     * channel, one that speaks, unlike the running service's silent one; a stop or a new
     * connect attempt retires it.
     */
    private fun notifyInterrupted(reason: String) =
        postFallNotice(R.string.notif_interrupted_title, reason)

    /**
     * The one notice the fall's whole story is told in, one page at a time: the fall
     * itself first, then the climb back's outcome — the title is the page, the reason
     * rides under it. Reconnect carries the row, and Disconnect anyway sits beside it —
     * the visitor's way out, for the user handing the VPN slot to another client:
     * whatever is climbing is stopped, the notice retires, the slot stands free. Both
     * row intents are foreground-service ones: the service is often already gone by the
     * time a row is tapped, and only the foreground kind may be started from that far
     * in the background — the disconnect command turns around and stops before anything
     * is seen.
     */
    private fun postFallNotice(titleRes: Int, reason: String) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        ensureAlertChannel(manager)
        val reconnect = PendingIntent.getForegroundService(
            this,
            2,
            Intent(this, ChumpyVpnService::class.java).setAction(ACTION_CONNECT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val disconnectAnyway = PendingIntent.getForegroundService(
            this,
            3,
            Intent(this, ChumpyVpnService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        manager.notify(
            ALERT_NOTIFICATION_ID,
            Notification.Builder(this, ALERT_CHANNEL_ID)
                // The fall's own glyph: the disconnected state's, not the running
                // service's — the banner says what is, not what was.
                .setSmallIcon(R.drawable.ic_notification_vpn)
                .setContentTitle(getString(titleRes))
                .setContentText(reason)
                .setContentIntent(reconnect)
                .setAutoCancel(true)
                .addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_power),
                        getString(R.string.notif_action_reconnect),
                        reconnect,
                    ).build(),
                )
                .addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_close),
                        getString(R.string.notif_action_disconnect_anyway),
                        disconnectAnyway,
                    ).build(),
                )
                .build(),
        )
    }

    /** Retires the fall notice: a stop by the user's own hand, or a new attempt. */
    private fun cancelAlert() {
        getSystemService(NotificationManager::class.java)?.cancel(ALERT_NOTIFICATION_ID)
    }

    /**
     * The speaking channel itself: a fall is worth interrupting the screen for, so the
     * importance is HIGH — heads-up, the banner over whatever the user is doing. A
     * channel already on the device keeps its importance forever, though, so one left
     * quieter by an older build is deleted and recreated loud.
     */
    private fun ensureAlertChannel(manager: NotificationManager) {
        val existing = manager.getNotificationChannel(ALERT_CHANNEL_ID)
        if (existing != null && existing.importance < NotificationManager.IMPORTANCE_HIGH) {
            manager.deleteNotificationChannel(ALERT_CHANNEL_ID)
        }
        manager.createNotificationChannel(
            NotificationChannel(
                ALERT_CHANNEL_ID,
                getString(R.string.notif_channel_alerts),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                setShowBadge(false)
                description = getString(R.string.notif_channel_alerts_desc)
            },
        )
    }

    /**
     * The recovery edit: the fall notice becomes its own answer — restored, the on glyph,
     * the tunnel standing. Same slot as the fall it answers: one notification, telling
     * the story's current page.
     */
    private fun notifyReconnected() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        ensureAlertChannel(manager)
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        manager.notify(
            ALERT_NOTIFICATION_ID,
            Notification.Builder(this, ALERT_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification_vpn)
                .setContentTitle(getString(R.string.notif_reconnected_title))
                .setContentText(getString(R.string.notif_reconnected_text))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build(),
        )
    }

    /**
     * The failure edit: the climb back did not land, and the notice says so — the error
     * in the fall's own seat, everything else the fall notice already was.
     */
    private fun notifyReconnectFailed(reason: String) =
        postFallNotice(R.string.notif_reconnect_failed_title, reason)
}
