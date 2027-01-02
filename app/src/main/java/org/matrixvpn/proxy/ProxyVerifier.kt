package org.matrixvpn.proxy

import java.net.HttpURLConnection
import java.net.URL

data class VerifiedProxy(
    val candidate: ProxyCandidate,
    val exitIp: String,
    val latencyMs: Long
)

/**
 * Verifies an actual HTTPS request through the proxy and checks that the observed exit IP
 * differs from the direct connection. This is a connectivity check, not a security guarantee.
 */
class ProxyVerifier(
    private val timeoutMs: Int = 5_000,
    private val ipCheckUrl: String = "https://api.ipify.org"
) {
    fun directIp(): String? = requestIp(null)

    fun verify(candidate: ProxyCandidate, directIp: String?): VerifiedProxy? {
        val started = System.nanoTime()
        val exitIp = requestIp(candidate.toJavaProxy()) ?: return null
        if (directIp != null && exitIp == directIp) return null
        return VerifiedProxy(candidate, exitIp, (System.nanoTime() - started) / 1_000_000)
    }

    private fun requestIp(proxy: java.net.Proxy?): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (if (proxy == null) URL(ipCheckUrl).openConnection() else URL(ipCheckUrl).openConnection(proxy))
                as HttpURLConnection
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("Accept", "text/plain")
            connection.setRequestProperty("Cache-Control", "no-cache")
            if (connection.responseCode !in 200..299) return null
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText().trim() }
                .takeIf { it.matches(Regex("""[0-9a-fA-F:.]{3,64}""")) }
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }
}
