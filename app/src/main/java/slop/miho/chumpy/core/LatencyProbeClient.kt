package slop.miho.chumpy.core

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

internal suspend fun measureIsolatedLatency(context: Context, config: String, url: String): Long =
    LatencyProbeClient.measure(context, config, url)

internal object LatencyProbeClient {
    private const val BIND_TIMEOUT_MILLIS = 8_000L
    private const val PROBE_TIMEOUT_MILLIS = 25_000L
    private const val IDLE_UNBIND_MILLIS = 15_000L

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var appContext: Context? = null
    private var connection: ServiceConnection? = null
    private var probeDeferred: CompletableDeferred<ILatencyProbe?>? = null
    private var activeCalls = 0

    private val idleUnbind = Runnable {
        synchronized(lock) {
            if (activeCalls == 0) unbindLocked()
        }
    }

    suspend fun measure(context: Context, config: String, url: String): Long {
        val deferred = synchronized(lock) {
            activeCalls++
            mainHandler.removeCallbacks(idleUnbind)
            ensureBoundLocked(context.applicationContext)
        } ?: run {
            releaseCall()
            return -1L
        }

        return try {
            val probe = withTimeoutOrNull(BIND_TIMEOUT_MILLIS) { deferred.await() }
            if (probe == null) {
                synchronized(lock) {
                    if (probeDeferred === deferred && !deferred.isCompleted) unbindLocked()
                }
                return -1L
            }
            val binder = probe.asBinder()
            val answer = CompletableDeferred<Long>()
            val deathRecipient = IBinder.DeathRecipient { answer.complete(-1L) }
            try {
                binder.linkToDeath(deathRecipient, 0)
                try {
                    probe.measure(config, url, object : IDelayResult.Stub() {
                        override fun onResult(delayMillis: Long) {
                            answer.complete(delayMillis)
                        }
                    })
                    withTimeoutOrNull(PROBE_TIMEOUT_MILLIS) { answer.await() } ?: -1L
                } finally {
                    runCatching { binder.unlinkToDeath(deathRecipient, 0) }
                }
            } catch (_: RemoteException) {
                synchronized(lock) {
                    if (probeDeferred === deferred) unbindLocked()
                }
                -1L
            }
        } finally {
            releaseCall()
        }
    }

    fun close() {
        synchronized(lock) {
            mainHandler.removeCallbacks(idleUnbind)
            unbindLocked()
        }
    }

    private fun releaseCall() {
        synchronized(lock) {
            activeCalls = (activeCalls - 1).coerceAtLeast(0)
            if (activeCalls == 0 && connection != null) {
                mainHandler.removeCallbacks(idleUnbind)
                mainHandler.postDelayed(idleUnbind, IDLE_UNBIND_MILLIS)
            }
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun ensureBoundLocked(context: Context): CompletableDeferred<ILatencyProbe?>? {
        val existing = probeDeferred
        if (existing != null && (!existing.isCompleted || existing.getCompleted() != null)) {
            return existing
        }
        unbindLocked()
        val deferred = CompletableDeferred<ILatencyProbe?>()
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                deferred.complete(ILatencyProbe.Stub.asInterface(binder))
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                synchronized(lock) {
                    if (connection === this) unbindLocked()
                }
                deferred.complete(null)
            }

            override fun onBindingDied(name: ComponentName?) = onServiceDisconnected(name)

            override fun onNullBinding(name: ComponentName?) = onServiceDisconnected(name)
        }
        val bound = try {
            context.bindService(Intent(context, LatencyProbeService::class.java), conn, Context.BIND_AUTO_CREATE)
        } catch (_: SecurityException) {
            false
        }
        if (!bound) {
            runCatching { context.unbindService(conn) }
            return null
        }
        appContext = context
        connection = conn
        probeDeferred = deferred
        return deferred
    }

    private fun unbindLocked() {
        val conn = connection
        val ctx = appContext
        connection = null
        val oldDeferred = probeDeferred
        probeDeferred = null
        oldDeferred?.complete(null)
        if (conn != null && ctx != null) {
            runCatching { ctx.unbindService(conn) }
        }
    }
}
