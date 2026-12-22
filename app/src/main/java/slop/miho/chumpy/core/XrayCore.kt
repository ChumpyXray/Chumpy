package slop.miho.chumpy.core

import android.content.Context
import android.os.RemoteCallbackList
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import go.Seq
import chumpycore.Chumpycore
import chumpycore.CoreCallbackHandler
import chumpycore.CoreController
import java.io.File
import java.security.SecureRandom
import androidx.core.content.edit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import slop.miho.chumpy.data.DailyTrafficStore

/**
 * Owner of the Xray core (the gomobile bindings of cucx — ChumpyXray/cucx,
 * API-compatible with 2dust/AndroidLibXrayLite). Lives only in
 * the ":core" process, which stays alive while the VPN is up, independently of the UI — and
 * can also be spun up bound-only, purely to answer [measureOutboundDelay] pings.
 *
 * The controller itself is created once and driven with startLoop/stopLoop; those calls and
 * every state change run on the single worker thread, like the wireguard backend before it.
 * [measureOutboundDelay] is a native static and safe to call concurrently from binder threads
 * (v2rayNG does exactly that from its speedtest worker pool); it waits for the one-time
 * environment init to finish first.
 */
object XrayCore {
    private const val TAG = "Chumpy/XrayCore"

    /** Where the geo databases live once copied out of the APK assets. */
    private const val ASSET_DIR = "xray_assets"

    /** How long the core's stop call may take before it counts as wedged. */
    private const val STOP_GRACE_MILLIS = 5_000L

    private const val GEOIP = "geoip.dat"
    private const val GEOSITE = "geosite.dat"

    /**
     * How many log lines the ring keeps. The viewer shows the tail; the ring only wraps
     * whole lines and never grows past this, so a long session costs nothing.
     */
    private const val LOG_CAPACITY = 1000
    private const val LOG_MAX_CHARS = 48 * 1024
    private var logChars = 0

    private lateinit var appContext: Context
    private var assetDirectory = ASSET_DIR

    /** The core's own worker: init, start/stop loop and stats queries queue here. */
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "xray-worker") }

    /** Released once initCoreEnv ran (successfully or not) — pings wait on it. */
    private val initLatch = CountDownLatch(1)

    @Volatile
    private var initFailed: String? = null

    @Volatile
    private var controller: CoreController? = null

    @Volatile private var terminating = false

    fun isTerminating(): Boolean = terminating

    fun recycleProcessSoon(delayMillis: Long = 150L) {
        terminating = true
        Thread {
            try {
                Thread.sleep(delayMillis)
            } catch (_: InterruptedException) {
            }
            System.exit(0)
        }.start()
    }

    /** Whether the core loop is running (i.e. a config was started and not stopped). */
    @Volatile
    var isRunning: Boolean = false
        private set

    private val callbacks = RemoteCallbackList<ITunnelCallback>()

    @Volatile
    private var status = TunnelStatus()

    @Volatile
    private var connectedAtMillis = 0L

    /** The last TUN fd the VPN service handed us; -1 when the interface is gone. */
    @Volatile
    private var tunFd: Int = -1

    /**
     * The core's own logcat, kept in the round: every line this object hands to Log also
     * lands here, wrapped to [LOG_CAPACITY] lines. The UI reads the tail through the
     * binder's coreLogs(); synchronized because the worker, the VPN service and the
     * binder threads all log.
     */
    private val logRing = ArrayDeque<String>(LOG_CAPACITY)

    /** The ring's whole tail, oldest first — the viewer's text. */
    fun coreLogs(): String = synchronized(logRing) { logRing.joinToString("\n") }

    fun recordTunnelFailure(stage: String, error: Exception) {
        log(Log.ERROR, stage, error)
    }

    private fun log(level: Int, message: String, error: Exception? = null) {
        val line = when (level) {
            Log.ERROR -> "E/"
            Log.WARN -> "W/"
            else -> "I/"
        } + message.take(2048) + (error?.let { ": ${it.message.orEmpty().take(1024)}" } ?: "")
        synchronized(logRing) {
            while (logRing.isNotEmpty() && (logRing.size >= LOG_CAPACITY || logChars + line.length > LOG_MAX_CHARS)) {
                logChars -= logRing.removeFirst().length
            }
            logRing.addLast(line)
            logChars += line.length
        }
        if (error != null) {
            // Log.println takes no throwable; the exception's own message rides the line.
            Log.println(level, TAG, "$message: ${error.message}")
        } else {
            Log.println(level, TAG, message)
        }
    }

    private var pendingUiRx = 0L
    private var pendingUiTx = 0L
    private var pendingNotifRx = 0L
    private var pendingNotifTx = 0L
    private var sessionRx = 0L
    private var sessionTx = 0L
    private val pendingDaily = linkedMapOf<Long, LongArray>()
    private var lastDailyFlush = 0L
    private var lastUiTrafficAt = 0L
    private var lastNotifTrafficAt = 0L

    private val coreCallback = object : CoreCallbackHandler {
        override fun startup(): Long {
            log(Log.INFO, "Core startup")
            return 0
        }

        override fun shutdown(): Long {
            log(Log.INFO, "Core shutdown")
            return 0
        }

        override fun onEmitStatus(l: Long, s: String?): Long {
            if (!s.isNullOrBlank()) log(Log.DEBUG, "Core: $s")
            return 0
        }
    }

    /**
     * Idempotent, safe from any process start path. The UI process never calls it: it is
     * invoked from [ChumpyVpnService] and the app's ":core" fork in [slop.miho.chumpy.ChumpyApp].
     */
    fun init(context: Context, probeOnly: Boolean = false) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        if (probeOnly) assetDirectory = "xray_probe_assets"
        try {
            Seq.setContext(appContext)
        } catch (e: Exception) {
            log(Log.ERROR, "Seq.setContext failed", e)
        }
        worker.execute {
            try {
                copyGeoAssets()
                Chumpycore.initCoreEnv(assetsDir().absolutePath, deviceId())
                log(Log.INFO, "Xray core ${Chumpycore.checkVersionX()} environment ready")
            } catch (e: Exception) {
                initFailed = e.message ?: e.javaClass.simpleName
                log(Log.ERROR, "Failed to init core environment", e)
            } finally {
                initLatch.countDown()
            }
        }
    }

    /**
     * The geo databases are shipped in the APK; the core wants them as plain files. The
     * copy is unconditional: the databases are slim enough now that re-placing them each
     * start costs less than any version bookkeeping — and a build with changed databases
     * always wins over whatever an older one had left on the device.
     */
    private fun copyGeoAssets() {
        val dir = assetsDir()
        dir.mkdirs()
        listOf(GEOIP, GEOSITE).forEach { name ->
            val target = File(dir, name)
            appContext.assets.open(name).use { input ->
                File(dir, "$name.tmp").let { tmp ->
                    tmp.outputStream().use { output -> input.copyTo(output) }
                    if (!tmp.renameTo(target)) {
                        tmp.delete()
                        throw IllegalStateException("Could not place $name")
                    }
                }
            }
            log(Log.INFO, "Installed $name (${File(dir, name).length()} bytes)")
        }
    }

    private fun assetsDir(): File = File(appContext.filesDir, assetDirectory)

    private fun deviceId(): String {
        val prefs = appContext.getSharedPreferences("xray_identity", Context.MODE_PRIVATE)
        return prefs.getString("xudp_key", null) ?: run {
            val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val key = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            prefs.edit { putString("xudp_key", key) }
            key
        }
    }

    /**
     * Runs the core with [configJson] on the TUN descriptor [fd]. Blocks until the core is
     * up; returns null on success or the failure to show. Must run on the worker.
     */
    fun startLoop(configJson: String, fd: Int, preservePort: Boolean = false): Exception? {
        if (terminating) return IllegalStateException("Core shutdown is still pending")
        tunFd = fd
        try {
            awaitInit()
            initFailed?.let { return IllegalStateException(it) }
            val core = controller ?: Chumpycore.newCoreController(coreCallback).also { controller = it }
            val (sessionConfig, localPort) = LocalProxy.prepare(configJson, preserveCurrentPort = preservePort)
            core.startLoop(sessionConfig, fd)
            LocalProxy.publish(localPort)
            synchronized(this) {
                if (!preservePort) {
                    sessionRx = 0L
                    sessionTx = 0L
                    pendingUiRx = 0L
                    pendingUiTx = 0L
                }
                pendingNotifRx = 0L
                pendingNotifTx = 0L
                val now = SystemClock.elapsedRealtime()
                lastUiTrafficAt = now
                lastNotifTrafficAt = now
            }
            isRunning = true
            return null
        } catch (e: Exception) {
            isRunning = false
            return e
        }
    }

    /**
     * Stops the core loop; the controller stays alive for the next start. Worker only.
     *
     * The Go call is given a grace period, not an eternity: a wedged loop (seen with the
     * wireguard outbound) would block teardown forever and pin the app in Disconnecting.
     * Past the grace the controller is abandoned — it is unusable anyway, and only
     * process death frees the port it holds — and a reaper tears the core process down
     * once the caller has finished its own unwinding (stopSelf, TUN close, the DOWN
     * broadcast), which it always does within a second or two.
     */
    fun stopLoop(forRestart: Boolean = false): Boolean {
        val core = synchronized(this) {
            if (!isRunning) return !terminating
            sampleTraffic()
            flushDailyTraffic()
            if (!forRestart) {
                pendingUiRx = 0L
                pendingUiTx = 0L
                lastUiTrafficAt = 0L
            }
            isRunning = false
            controller
        } ?: return !terminating
        val stopper = Thread {
            try {
                core.stopLoop()
            } catch (e: Exception) {
                log(Log.WARN, "stopLoop failed", e)
            }
        }
        stopper.start()
        try {
            stopper.join(STOP_GRACE_MILLIS)
        } catch (_: InterruptedException) {
        }
        if (stopper.isAlive) {
            terminating = true
            log(Log.ERROR, "Core stopLoop wedged; abandoning the controller and exiting")
            controller = null
            if (!forRestart) {
                recycleProcessSoon(3_000L)
            }
            return false
        }
        return true
    }

    /** The fd of the live TUN interface, for reloads after a config swap. */
    fun currentTunFd(): Int = tunFd

    fun currentStatus(): TunnelStatus = status

    /** When the tunnel last came up (0 while down); the real VPN uptime. */
    fun upSince(): Long = connectedAtMillis

    fun register(callback: ITunnelCallback) = synchronized(callbacks) {
        callbacks.register(callback)
        try {
            callback.onStateChanged(status.state.ordinal, status.error)
        } catch (_: RemoteException) {
            callbacks.unregister(callback)
        }
    }

    fun unregister(callback: ITunnelCallback) {
        callbacks.unregister(callback)
    }

    /** Real delay (an HTTP round trip through the config's outbound), -1 on failure. */
    fun measureOutboundDelay(configJson: String, testUrl: String): Long {
        try {
            awaitInit()
            initFailed?.let { return -1L }
            return DelayProbe.measure(testUrl, deferTimeout = true) { target -> Chumpycore.measureOutboundDelay(configJson, target) }
        } catch (e: Exception) {
            log(Log.WARN, "measureOutboundDelay failed", e)
            return -1L
        }
    }

    /**
     * Delay through the *running* tunnel: the controller fetches the URL through the live
     * proxy outbound. -1 when the core is down or the fetch fails — the probe loops treat
     * that as a lost sample.
     */
    fun measureLiveDelay(testUrl: String): Long {
        val core = controller
        if (!isRunning || core == null) return -1L
        return try {
            DelayProbe.measure(testUrl) { target -> core.measureDelay(target) }
        } catch (e: Exception) {
            log(Log.WARN, "measureLiveDelay failed", e)
            -1L
        }
    }

    /**
     * The proxy outbound's {rx, tx} bytes since the *previous* query — the core resets its
     * counters on every read (the Xray way; v2rayNG divides the answer by the seconds
     * since its last query for its speed notification) — so callers fold deltas, they do
     * not watch a total grow. The payload's rows read "tag,uplink|downlink,value;" — the
     * counter names' last segment, not the "up"/"down" shorthand. Zeros while down.
     */
    @Synchronized
    fun trafficBytes(): LongArray {
        sampleTraffic()
        val now = SystemClock.elapsedRealtime()
        val base = if (lastUiTrafficAt > 0L) lastUiTrafficAt else now
        return longArrayOf(
            pendingUiRx,
            pendingUiTx,
            (now - base).coerceAtLeast(1L),
            sessionRx,
            sessionTx,
        ).also {
            pendingUiRx = 0L
            pendingUiTx = 0L
            lastUiTrafficAt = now
        }
    }

    @Synchronized
    fun resetNotificationTrafficBaseline() {
        sampleTraffic()
        pendingNotifRx = 0L
        pendingNotifTx = 0L
        lastNotifTrafficAt = SystemClock.elapsedRealtime()
    }

    @Synchronized
    fun sampleNotificationSpeed(): LongArray {
        sampleTraffic()
        val now = SystemClock.elapsedRealtime()
        val elapsed = (if (lastNotifTrafficAt > 0L) now - lastNotifTrafficAt else 1_000L).coerceAtLeast(1L)
        val downBps = pendingNotifRx * 1_000L / elapsed
        val upBps = pendingNotifTx * 1_000L / elapsed
        pendingNotifRx = 0L
        pendingNotifTx = 0L
        lastNotifTrafficAt = now
        return longArrayOf(downBps, upBps)
    }

    @Synchronized
    fun sampleTraffic() {
        val delta = queryTrafficBytes()
        pendingUiRx += delta[0]
        pendingUiTx += delta[1]
        pendingNotifRx += delta[0]
        pendingNotifTx += delta[1]
        sessionRx += delta[0]
        sessionTx += delta[1]
        if (delta[0] != 0L || delta[1] != 0L) {
            val day = java.time.LocalDate.now().toEpochDay()
            val bucket = pendingDaily.getOrPut(day) { longArrayOf(0, 0) }
            bucket[0] += delta[0]
            bucket[1] += delta[1]
        }
        if (System.currentTimeMillis() - lastDailyFlush >= 60_000L) flushDailyTraffic()
    }

    @Synchronized
    private fun flushDailyTraffic() {
        val iterator = pendingDaily.iterator()
        while (iterator.hasNext()) {
            val (day, bytes) = iterator.next()
            try {
                DailyTrafficStore.addDay(appContext, day, bytes[0], bytes[1])
                iterator.remove()
            } catch (e: Exception) {
                log(Log.WARN, "Could not save daily traffic; retaining pending bytes", e)
                break
            }
        }
        lastDailyFlush = System.currentTimeMillis()
    }

    private fun queryTrafficBytes(): LongArray {
        if (!isRunning) return longArrayOf(0L, 0L)
        val core = controller ?: return longArrayOf(0L, 0L)
        var rx = 0L
        var tx = 0L
        try {
            val payload = core.queryAllOutboundTrafficStats()
            payload.split(';').forEach { entry ->
                if (entry.isBlank()) return@forEach
                val parts = entry.split(',', limit = 3)
                if (parts.size != 3) return@forEach
                val value = parts[2].toLongOrNull() ?: return@forEach
                // A balancer session spreads its traffic over the member outbounds, all
                // of which ride the proxy tag's prefix — the plain tag included — while
                // direct and block stay out of the count, as they always have.
                if (parts[0] == "proxy" || parts[0].startsWith("proxy-")) when (parts[1]) {
                    "downlink" -> rx += value
                    "uplink" -> tx += value
                }
            }
        } catch (e: Exception) {
            // The stats manager is gone once the core stops; a query racing that is fine.
            log(Log.WARN, "traffic stats query failed", e)
        }
        return longArrayOf(rx, tx)
    }

    fun coreVersion(): String = try {
        awaitInit()
        Chumpycore.checkVersionX()
    } catch (_: Exception) {
        "unknown"
    }

    private fun awaitInit() {
        check(initLatch.await(30, TimeUnit.SECONDS)) { "Xray initialization timed out" }
    }

    fun publish(newStatus: TunnelStatus) = synchronized(callbacks) {
        status = newStatus
        connectedAtMillis = when (newStatus.state) {
            TunnelState.UP -> if (connectedAtMillis == 0L) System.currentTimeMillis() else connectedAtMillis
            else -> 0L
        }
        // The launcher widget's own telling: the main process may be long dead between
        // two states, and its orb only repaints when told. Guarded: the unit tests
        // exercise publication with no born core behind it, and a widget to tell is a
        // device-only side effect.
        if (::appContext.isInitialized) {
            slop.miho.chumpy.widget.OrbWidget.tell(appContext)
        }
        synchronized(callbacks) {
            val count = callbacks.beginBroadcast()
            try {
                for (i in 0 until count) {
                    try {
                        callbacks.getBroadcastItem(i).onStateChanged(newStatus.state.ordinal, newStatus.error)
                    } catch (_: RemoteException) {
                        // Dead clients are dropped by RemoteCallbackList itself.
                    }
                }
            } finally {
                callbacks.finishBroadcast()
            }
        }
    }
}
