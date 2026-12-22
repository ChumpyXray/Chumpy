package slop.miho.chumpy.core

import android.content.ComponentName
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

/**
 * UI-process side of the AIDL link to [ChumpyVpnService]. Connect and disconnect travel as
 * service commands (the VPN must be started, not merely bound); the binder carries status
 * callbacks, traffic counters and delay measurements.
 */
class TunnelClient(context: Context) {
    internal companion object {
        const val MAX_PARALLEL_DELAY_TESTS = 25
    }

    private val context: Application = context.applicationContext as Application
    private val _status = MutableStateFlow(TunnelStatus())
    val status: StateFlow<TunnelStatus> = _status.asStateFlow()

    @Volatile
    private var service: ITunnelService? = null
    private val connectedService = MutableStateFlow<ITunnelService?>(null)
    @Volatile
    private var bound = false

    private val callbackLock = Any()
    private var callback: ITunnelCallback? = null
    @Volatile private var receivedStatus = false

    private fun resetStatus() = synchronized(callbackLock) {
        callback = null
        receivedStatus = false
        _status.value = TunnelStatus()
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val remote = ITunnelService.Stub.asInterface(binder) ?: return
            val listener = object : ITunnelCallback.Stub() {
                override fun onStateChanged(state: Int, error: String?) {
                    synchronized(callbackLock) {
                        if (callback !== this) return
                        _status.value = TunnelStatus(TunnelState.fromOrdinal(state), error)
                        receivedStatus = true
                    }
                }
            }
            synchronized(callbackLock) {
                receivedStatus = false
                callback = listener
            }
            service = remote
            connectedService.value = remote
            call(remote) { it.registerCallback(listener) }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            // ":core" died; BIND_AUTO_CREATE brings it back and we reconnect automatically.
            service = null
            connectedService.value = null
            resetStatus()
        }

        override fun onBindingDied(name: ComponentName?) {
            if (!bound) return
            unbind()
            bind()
        }
    }

    fun bind() {
        if (bound) return
        bound = context.bindService(
            Intent(context, ChumpyVpnService::class.java),
            connection,
            Context.BIND_AUTO_CREATE,
        )
    }

    fun unbind() {
        if (!bound) return
        service?.let { remote -> call(remote) { it.unregisterCallback(callback) } }
        context.unbindService(connection)
        service = null
        connectedService.value = null
        resetStatus()
        bound = false
    }

    /**
     * Whether the binder is live: a connected link means the registration's own push has
     * already answered, so [status] holds the core's truth rather than the seed. The
     * launcher widget waits on this before trusting the flow's first value.
     */
    fun isServiceConnected(): Boolean = service != null && receivedStatus

    /**
     * Connect (or reload, if already up) using the config the caller just wrote with
     * [CoreConfigFile]. The caller must hold the VPN consent already.
     */
    fun connect() = ChumpyVpnService.startConnect(context)

    fun disconnect() = ChumpyVpnService.startDisconnect(context)

    /** Wall-clock millis of the last transition to UP, or null while not bound. */
    fun connectedAtMillis(): Long? {
        val remote = service ?: return null
        return try {
            remote.connectedAtMillis()
        } catch (_: RemoteException) {
            null
        }
    }

    fun trafficBytes(): LongArray? {
        val remote = service ?: return null
        return try {
            remote.trafficBytes()
        } catch (_: RemoteException) {
            null
        }
    }

    /**
     * A real delay measurement through [configJson], performed by a one-off core instance
     * in the ":probe" process. Null when unreachable.
     */
    suspend fun measureDelay(configJson: String, testUrl: String, retryTimeout: Boolean = true): Long? {
        val first = probeOnce(configJson, testUrl)
        if (first != DelayProbe.RETRY_TIMEOUT || !retryTimeout) return first?.takeIf { it >= 0 }
        currentCoroutineContext().ensureActive()
        return probeOnce(configJson, DelayProbe.BACKUP_URL)?.takeIf { it >= 0 }
    }

    private suspend fun awaitService(timeoutMillis: Long = 5_000L): ITunnelService? {
        service?.let { return it }
        if (!bound) return null
        return withTimeoutOrNull(timeoutMillis) {
            connectedService.first { it != null }
        }
    }

    private suspend fun probeOnce(configJson: String, testUrl: String): Long? {
        val remote = awaitService() ?: return null
        val binder = remote.asBinder()
        val result = CompletableDeferred<Long?>()
        val deathRecipient = IBinder.DeathRecipient { result.complete(null) }
        val callback = object : IDelayResult.Stub() {
            override fun onResult(delayMillis: Long) {
                result.complete(delayMillis)
            }
        }
        return try {
            binder.linkToDeath(deathRecipient, 0)
            try {
                remote.measureDelay(configJson, testUrl, callback)
                // Cancellation releases the caller's slot. Native work stays bounded by
                // LatencyProbeService's executor and late replies only reach this deferred.
                withTimeoutOrNull(60_000L) { result.await() }
            } finally {
                runCatching { binder.unlinkToDeath(deathRecipient, 0) }
            }
        } catch (_: RemoteException) {
            null
        }
    }

    /**
     * Delay through the *running* tunnel (the probe path for Home's ping chip and the
     * stats screen's loss buckets). Null while not bound or the core is down.
     */
    fun measureLiveDelay(testUrl: String): Long? {
        val remote = service ?: return null
        return try {
            remote.measureLiveDelay(testUrl).takeIf { it >= 0 }
        } catch (_: RemoteException) {
            null
        }
    }

    /** The Xray core version, or null while the core process is unreachable. */
    fun coreVersion(): String? {
        val remote = service ?: return null
        return try {
            remote.coreVersion()
        } catch (_: RemoteException) {
            null
        }
    }

    /** The core's captured log tail, or null while the core process is unreachable. */
    fun coreLogs(): String? {
        val remote = service ?: return null
        return try {
            remote.coreLogs()
        } catch (_: RemoteException) {
            null
        }
    }

    private fun call(remote: ITunnelService, action: (ITunnelService) -> Unit) {
        try {
            action(remote)
        } catch (_: RemoteException) {
            // onServiceDisconnected will follow.
        }
    }
}
