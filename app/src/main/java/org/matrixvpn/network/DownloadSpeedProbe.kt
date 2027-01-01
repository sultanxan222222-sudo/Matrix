package org.matrixvpn.network

import java.net.HttpURLConnection
import java.net.URL
import android.os.SystemClock

data class DownloadProbeResult(
    val downloadedBytes: Long,
    val elapsedMs: Long,
    val kilobitsPerSecond: Long?
)

/**
 * Bounded real-download probe. It measures bytes received by this app through
 * Android's active routing (including the VPN when it is the default route).
 * A failed speed probe is diagnostic only and must not mark a tunnel unreachable.
 */
object DownloadSpeedProbe {
    private const val TEST_BYTES = 524_288
    private const val MAX_DURATION_MS = 12_000L

    fun measure(): DownloadProbeResult {
        var connection: HttpURLConnection? = null
        val started = SystemClock.elapsedRealtime()
        var received = 0L
        return try {
            connection = (URL("https://speed.cloudflare.com/__down?bytes=$TEST_BYTES")
                .openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5_000
                readTimeout = 5_000
                instanceFollowRedirects = false
                useCaches = false
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("User-Agent", "MATRIX-VPN/0.8")
            }
            val code = connection.responseCode
            require(code in 200..299) { "Speed test HTTP $code" }
            connection.inputStream.use { input ->
                val buffer = ByteArray(16 * 1024)
                while (received < TEST_BYTES && SystemClock.elapsedRealtime() - started < MAX_DURATION_MS) {
                    val count = input.read(buffer, 0, minOf(buffer.size.toLong(), TEST_BYTES - received).toInt())
                    if (count < 0) break
                    received += count
                }
            }
            val elapsed = (SystemClock.elapsedRealtime() - started).coerceAtLeast(1L)
            val speed = if (received > 0L) (received * 8L) / elapsed else 0L
            DownloadProbeResult(received, elapsed, speed)
        } catch (_: Exception) {
            val elapsed = (SystemClock.elapsedRealtime() - started).coerceAtLeast(1L)
            val partialSpeed = if (received > 0L) (received * 8L) / elapsed else 0L
            DownloadProbeResult(received, elapsed, partialSpeed)
        } finally {
            connection?.disconnect()
        }
    }
}
