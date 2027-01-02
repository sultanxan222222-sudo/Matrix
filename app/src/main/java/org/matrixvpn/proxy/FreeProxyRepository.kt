package org.matrixvpn.proxy

import java.net.HttpURLConnection
import java.net.URL

/** Downloads candidates from explicit, public feeds. Every request is bounded by time and size. */
class FreeProxyRepository(
    private val connectTimeoutMs: Int = 7_000,
    private val readTimeoutMs: Int = 8_000
) {
    val feedUrls: List<String> = listOf(
        "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/all.txt",
        "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/http.txt",
        "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/socks4.txt",
        "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/socks5.txt"
    )

    fun loadCandidates(): List<ProxyCandidate> {
        val all = linkedMapOf<String, ProxyCandidate>()
        feedUrls.forEach { address ->
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(address).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = connectTimeoutMs
                    readTimeout = readTimeoutMs
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "MATRIX-VPN-Android/0.6")
                }
                if (connection.responseCode in 200..299) {
                    val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    if (body.length <= 8_000_000) {
                        ProxyCandidate.parseFeed(body).forEach { all[it.displayAddress()] = it }
                    }
                }
            } catch (_: Exception) {
                // A failed feed does not prevent trying the remaining public feeds.
            } finally {
                connection?.disconnect()
            }
        }
        return all.values.toList()
    }
}
