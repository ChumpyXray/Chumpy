package slop.miho.chumpy.core

import android.app.Application
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class TunnelClientRegressionTest {
    @Test
    fun `failed native delay is reported as a lost probe`() = runBlocking {
        var delay = -1L
        val remote = object : ITunnelService.Stub() {
            override fun connect() = Unit
            override fun disconnect() = Unit
            override fun connectedAtMillis() = 0L
            override fun trafficBytes() = longArrayOf(0, 0, 1)
            override fun measureDelay(configJson: String?, testUrl: String?, result: IDelayResult?) {
                result?.onResult(delay)
            }
            override fun measureLiveDelay(testUrl: String?) = delay
            override fun coreVersion() = "test"
            override fun coreLogs() = ""
            override fun registerCallback(callback: ITunnelCallback?) = Unit
            override fun unregisterCallback(callback: ITunnelCallback?) = Unit
        }
        val client = TunnelClient(RuntimeEnvironment.getApplication())
        TunnelClient::class.java.getDeclaredField("service").apply { isAccessible = true }.set(client, remote)
        assertNull(client.measureLiveDelay("https://example.com"))
        assertNull(client.measureDelay("{}", "https://example.com"))
        delay = 0L
        assertEquals(0L, client.measureLiveDelay("https://example.com"))
        delay = 123L
        assertEquals(123L, client.measureLiveDelay("https://example.com"))
    }

    @Test
    fun `measureDelay cancels immediately without staying stuck on a stalled callback`() = runBlocking {
        val remote = object : ITunnelService.Stub() {
            override fun connect() = Unit
            override fun disconnect() = Unit
            override fun connectedAtMillis() = 0L
            override fun trafficBytes() = longArrayOf(0, 0, 1)
            override fun measureDelay(configJson: String?, testUrl: String?, result: IDelayResult?) {
                // Intentionally never answers to simulate a stalled remote probe.
            }
            override fun measureLiveDelay(testUrl: String?) = -1L
            override fun coreVersion() = "test"
            override fun coreLogs() = ""
            override fun registerCallback(callback: ITunnelCallback?) = Unit
            override fun unregisterCallback(callback: ITunnelCallback?) = Unit
        }
        val client = TunnelClient(RuntimeEnvironment.getApplication())
        TunnelClient::class.java.getDeclaredField("service").apply { isAccessible = true }.set(client, remote)
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val job = launch(Dispatchers.Default) {
            started.complete(Unit)
            client.measureDelay("{}", "https://example.com")
        }
        started.await()
        kotlinx.coroutines.delay(50)
        val t0 = System.nanoTime()
        job.cancel()
        job.join()
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000
        assertTrue("Cancellation should be immediate, took ${elapsedMs}ms", elapsedMs < 1_000)
    }
}
