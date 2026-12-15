package org.matrixvpn.network

import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks whether an external HTTPS request succeeds while MATRIX has a tunnel active.
 * A successful response alone does not prove the peer identity or guarantee that every
 * app's traffic is routed through the tunnel; it is a practical connectivity signal.
 */
data class TunnelProbeResult(
    val reachable: Boolean,
    val httpCode: Int?,
    val warpStatus: String?,
    val message: String
)

data class YouTubeProbeResult(
    val reachable: Boolean,
    val httpCode: Int?,
    val message: String
)

object TunnelConnectivityProbe {
    /**
     * A WireGuard/AmneziaWG interface can be created before its first peer handshake
     * and usable return route are ready. A single immediate HTTPS probe therefore
     * produces false negatives and can trigger needless profile switching.
     */
    fun checkAfterStartup(maxAttempts: Int = 2, retryDelayMs: Long = 800L): TunnelProbeResult {
        require(maxAttempts in 1..4) { "Количество попыток должно быть от 1 до 4." }
        require(retryDelayMs in 250L..5_000L) { "Интервал повторной проверки недопустим." }
        var result = check(timeoutMs = 2_500)
        repeat(maxAttempts - 1) {
            if (result.reachable) return result
            try {
                Thread.sleep(retryDelayMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return result
            }
            result = check(timeoutMs = 2_500)
        }
        return result
    }

    /**
     * Uses two independent HTTPS reachability endpoints. A single Cloudflare
     * hostname failure is not treated as proof that the tunnel is unusable.
     */
    fun check(timeoutMs: Int = 3_500): TunnelProbeResult {
        require(timeoutMs in 1_000..15_000) { "Тайм-аут проверки недопустим." }
        val endpoints = listOf(
            "https://www.cloudflare.com/cdn-cgi/trace" to "Cloudflare",
            "https://connectivitycheck.gstatic.com/generate_204" to "Google"
        )
        val failures = mutableListOf<String>()
        for ((endpoint, label) in endpoints) {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = timeoutMs
                    readTimeout = timeoutMs
                    instanceFollowRedirects = false
                    useCaches = false
                    setRequestProperty("Cache-Control", "no-cache")
                    setRequestProperty("User-Agent", "MATRIX-VPN/0.8.5")
                    setRequestProperty("Accept", "*/*")
                }
                val code = connection.responseCode
                if (code in 200..299) {
                    val body = if (label == "Cloudflare") {
                        runCatching {
                            connection!!.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText().take(32_000) }
                        }.getOrDefault("")
                    } else ""
                    val warp = body.lineSequence().firstOrNull { it.startsWith("warp=") }?.substringAfter('=')
                    return TunnelProbeResult(
                        true,
                        code,
                        warp,
                        if (warp == "on" || warp == "plus") {
                            "Внешний HTTPS доступен; статус Cloudflare WARP: " + warp + "."
                        } else {
                            "Внешний HTTPS доступен через контрольный узел " + label +
                                ". Статус Cloudflare WARP: " + (warp ?: "не сообщён") + "."
                        }
                    )
                }
                failures.add(label + ": HTTP " + code)
            } catch (error: Exception) {
                failures.add(label + ": " + (error.message ?: error.javaClass.simpleName))
            } finally {
                connection?.disconnect()
            }
        }
        return TunnelProbeResult(
            false,
            null,
            null,
            "Обе контрольные HTTPS-проверки не прошли. Это не доказывает отсутствие peer-handshake. " +
                failures.joinToString("; ")
        )
    }

    /**
     * Tests the YouTube web endpoint from the app process while the Android VPN is active.
     * This is a reachability diagnostic only; it does not certify video CDN throughput.
     */
    fun checkYouTube(): YouTubeProbeResult {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL("https://www.youtube.com/generate_204").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 8_000
                instanceFollowRedirects = true
                useCaches = false
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) MATRIX-VPN/0.7")
                setRequestProperty("Accept", "*/*")
            }
            val code = connection.responseCode
            val reachable = code in 200..299
            YouTubeProbeResult(
                reachable,
                code,
                if (reachable) "YouTube endpoint responded." else "YouTube endpoint returned HTTP $code."
            )
        } catch (error: Exception) {
            YouTubeProbeResult(
                false,
                null,
                "YouTube endpoint could not be reached: ${error.message ?: error.javaClass.simpleName}"
            )
        } finally {
            connection?.disconnect()
        }
    }


}
