package org.matrixvpn.network

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Finds public HTTP CONNECT relays and accepts only endpoints that complete a
 * verified TLS handshake through CONNECT. This is intentionally not a generic
 * SOCKS/UDP proxy: MATRIX currently injects HTTP CONNECT into TCP OpenVPN profiles.
 *
 * Public relays are untrusted. Never use them for sensitive traffic.
 */
data class WorkingHttpProxy(
    val host: String,
    val port: Int,
    val latencyMs: Long
) {
    val displayAddress: String get() = "$host:$port"
}

object PublicHttpConnectProxyScout {
    private const val MAX_SOURCE_BYTES = 2 * 1024 * 1024
    private const val MAX_CANDIDATES = 360
    private const val TEST_HOST = "www.cloudflare.com"
    private const val TEST_PORT = 443
    private const val MAX_PARALLEL_PROBES = 12
    private const val PROBE_BATCH_TIMEOUT_SECONDS = 28L

    // Public community lists; no paid API, account, or subscription is required.
    private val sources = listOf(
        // HTTP-only feeds. The old /proxies/all/ feed was mostly SOCKS5,
        // which this HTTP CONNECT scanner cannot use.
        "https://raw.githubusercontent.com/proxifly/free-proxy-list/main/proxies/protocols/http/data.txt",
        "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/http.txt",
        "https://raw.githubusercontent.com/clarketm/proxy-list/master/proxy-list-raw.txt",
        "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/http.txt"
    )

    fun discoverAndCheck(maxResults: Int = 12): List<WorkingHttpProxy> {
        require(maxResults in 1..30)
        val candidates = linkedSetOf<Pair<String, Int>>()
        val sourceReport = mutableListOf<String>()
        for (source in sources) {
            if (candidates.size >= MAX_CANDIDATES) break
            val fromSource = runCatching { downloadCandidates(source) }.getOrDefault(emptyList())
            sourceReport += "${source.substringAfter("raw.githubusercontent.com/").take(48)}=${fromSource.size}"
            fromSource.take(120).forEach { candidates.add(it) }
        }
        if (candidates.isEmpty()) return emptyList()

        // Probe concurrently: serial 3s connect + 4s read timeouts for 160
        // endpoints could otherwise keep the UI waiting for many minutes.
        val executor = Executors.newFixedThreadPool(MAX_PARALLEL_PROBES)
        val checked = try {
            val tasks = candidates.take(MAX_CANDIDATES).map { (host, port) ->
                Callable { probe(host, port) }
            }
            executor.invokeAll(tasks, PROBE_BATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .mapNotNull { future -> runCatching { future.get() }.getOrNull() }
        } finally {
            executor.shutdownNow()
        }
        return checked.sortedBy { it.latencyMs }.take(maxResults)
    }

    /** Parses host:port rows and ignores malformed, credential-bearing and private endpoints. */
    fun parseCandidates(text: String): List<Pair<String, Int>> {
        val result = linkedSetOf<Pair<String, Int>>()
        text.lineSequence().take(20_000).forEach { raw ->
            val row = raw.trim().substringBefore('#').trim()
            val match = Regex("^(?:https?://)?([^:/\\s]+):(\\d{1,5})$", RegexOption.IGNORE_CASE)
                .matchEntire(row) ?: return@forEach
            val host = match.groupValues[1].lowercase()
            val port = match.groupValues[2].toIntOrNull() ?: return@forEach
            if (port !in 1..65535 || host.length > 253) return@forEach
            if (host == "localhost" || host.endsWith(".local") ||
                host.startsWith("127.") || host.startsWith("10.") ||
                host.startsWith("192.168.") || host.startsWith("169.254.") ||
                host.matches(Regex("172\\.(1[6-9]|2[0-9]|3[01])\\..*"))) return@forEach
            result.add(host to port)
        }
        return result.toList()
    }

    private fun downloadCandidates(source: String): List<Pair<String, Int>> {
        val connection = (URL(source).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 8_000
            requestMethod = "GET"
            setRequestProperty("User-Agent", "MATRIX-VPN/0.9")
            instanceFollowRedirects = true
        }
        try {
            if (connection.responseCode !in 200..299) return emptyList()
            val text = connection.inputStream.use { input ->
                val out = StringBuilder()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_SOURCE_BYTES) throw IllegalStateException("Proxy list too large")
                    out.append(String(buffer, 0, count, Charsets.UTF_8))
                }
                out.toString()
            }
            return parseCandidates(text)
        } finally {
            connection.disconnect()
        }
    }

    /**
     * A TCP port check is not enough: this performs HTTP CONNECT and then a
     * platform-trust-store TLS handshake to the test host through that socket.
     */
    fun probe(host: String, port: Int): WorkingHttpProxy? {
        if (port !in 1..65535) return null
        val started = System.nanoTime()
        var raw: Socket? = null
        var tls: SSLSocket? = null
        return try {
            raw = Socket()
            raw.connect(InetSocketAddress(host, port), 3_000)
            raw.soTimeout = 4_000

            // HTTP requires real CRLF line endings. Literal backslash-r/backslash-n
            // made some proxy servers wait forever and caused every probe to fail.
            val crlf = 13.toChar().toString() + 10.toChar()
            val request =
                "CONNECT $TEST_HOST:$TEST_PORT HTTP/1.1" + crlf +
                    "Host: $TEST_HOST:$TEST_PORT" + crlf +
                    "Proxy-Connection: Keep-Alive" + crlf + crlf
            raw.getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
            raw.getOutputStream().flush()

            val reader = BufferedReader(InputStreamReader(raw.getInputStream(), Charsets.US_ASCII))
            val status = reader.readLine().orEmpty()
            if (!status.matches(Regex("HTTP/1\\.[01] 200(?: .*)?"))) return null
            var headerBytes = status.length
            while (true) {
                val line = reader.readLine() ?: return null
                headerBytes += line.length
                if (headerBytes > 16_384) return null
                if (line.isEmpty()) break
            }
            tls = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(raw, TEST_HOST, TEST_PORT, true) as SSLSocket
            tls.soTimeout = 4_000
            tls.startHandshake() // verifies the remote certificate; no trust-all fallback
            val elapsed = (System.nanoTime() - started) / 1_000_000L
            WorkingHttpProxy(host, port, elapsed)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { tls?.close() }
            runCatching { raw?.close() }
        }
    }
}
