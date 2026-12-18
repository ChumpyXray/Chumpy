package slop.miho.chumpy.core

import slop.miho.chumpy.xray.XrayConfigBuilder

internal object DelayProbe {
    // Only the default endpoint can request a second attempt from the client.
    const val RETRY_TIMEOUT = -2L
    const val BACKUP_URL = "https://cp.cloudflare.com/generate_204"

    fun measure(url: String, deferTimeout: Boolean = false, probe: (String) -> Long): Long {
        try { return probe(url) }
        catch (first: Exception) {
            val causes = generateSequence(first as Throwable?) { it.cause }.take(8)
            if (url != XrayConfigBuilder.DEFAULT_TEST_URL) throw first
            val timeout = causes.any {
                val message = it.message.orEmpty().lowercase()
                it is java.net.SocketTimeoutException || "timeout" in message || "context deadline exceeded" in message
            }
            if (timeout && deferTimeout) return RETRY_TIMEOUT
            if (!timeout && causes.none {
                    val message = it.message.orEmpty().lowercase()
                    "connection reset" in message || "no such host" in message || "network is unreachable" in message
                }) throw first
            return probe(BACKUP_URL)
        }
    }
}
