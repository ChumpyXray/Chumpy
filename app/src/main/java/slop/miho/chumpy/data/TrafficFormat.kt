package slop.miho.chumpy.data

import java.util.Locale
import kotlin.math.ceil

/**
 * Shared human-readable byte rate formatting ("730 B/s", "12,4 KB/s", "3,1 MB/s") used by
 * Home's live speed chip and the optional foreground VPN notification line.
 */
object TrafficFormat {
    fun formatRate(bytesPerSec: Long): String = formatBytes(bytesPerSec.coerceAtLeast(0L)) + "/s"

    fun formatDualRate(downBps: Long, upBps: Long): String =
        "↓ ${formatRate(downBps)} · ↑ ${formatRate(upBps)}"

    private fun formatBytes(bytes: Long): String {
        val value = bytes.toDouble()
        return when {
            bytes >= 999_999_999L -> trimDecimal(value / 1e9) + " GB"
            bytes >= 999_999L -> trimDecimal(value / 1e6) + " MB"
            bytes >= 999L -> trimDecimal(value / 1e3) + " KB"
            else -> "$bytes B"
        }
    }

    private fun trimDecimal(value: Double): String =
        if (value < 10.0) {
            String.format(Locale.getDefault(), "%.1f", value)
        } else {
            ceil(value).toInt().toString()
        }
}
