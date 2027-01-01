package org.matrixvpn.network

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

data class Socks5ProxyCandidate(val host: String, val port: Int, val latencyMs: Long) {
    val displayAddress: String get() = "$host:$port"
}

/** Discovers SOCKS5-only lists and verifies a real SOCKS5 CONNECT handshake. */
object PublicSocks5ProxyScout {
    private val sources = listOf(
        "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/socks5.txt",
        "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/socks5.txt"
    )
    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    fun discoverAndCheck(limit: Int = 16): List<Socks5ProxyCandidate> {
        val endpoints = sources.flatMap { url ->
            runCatching {
                val request = Request.Builder().url(url).header("User-Agent", "MATRIX-VPN/0.9").build()
                http.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) emptyList()
                    else response.body?.string().orEmpty().lineSequence()
                        .map(String::trim)
                        .filter { it.isNotEmpty() && !it.startsWith("#") }
                        .mapNotNull(::parseEndpoint).toList()
                }
            }.getOrDefault(emptyList())
        }.distinct().take(100)

        return endpoints.mapNotNull { (host, port) ->
            test(host, port)
        }.sortedBy { it.latencyMs }.take(limit)
    }

    private fun parseEndpoint(line: String): Pair<String, Int>? {
        val parts = line.split(':')
        if (parts.size != 2) return null
        val host = parts[0].trim()
        val port = parts[1].trim().toIntOrNull() ?: return null
        if (port !in 1..65535 || host.length !in 7..45) return null
        if (!host.matches(Regex("[0-9.]+")) || host.split('.').size != 4) return null
        val octets = host.split('.').map { it.toIntOrNull() ?: return null }
        if (octets.any { it !in 0..255 }) return null
        return host to port
    }

    private fun test(host: String, port: Int): Socks5ProxyCandidate? {
        val started = System.nanoTime()
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), 3500)
                socket.soTimeout = 3500
                val input = BufferedInputStream(socket.getInputStream())
                val output = BufferedOutputStream(socket.getOutputStream())

                // SOCKS5 greeting: version 5, one method, no-auth.
                output.write(byteArrayOf(0x05, 0x01, 0x00))
                output.flush()
                if (readByte(input) != 0x05 || readByte(input) != 0x00) return null

                // CONNECT example.com:443 using a domain-name address.
                val domain = "example.com".toByteArray(StandardCharsets.US_ASCII)
                output.write(byteArrayOf(0x05, 0x01, 0x00, 0x03, domain.size.toByte()))
                output.write(domain)
                output.write(byteArrayOf(0x01, 0xBB.toByte()))
                output.flush()

                val version = readByte(input)
                val result = readByte(input)
                readByte(input) // reserved
                val addressType = readByte(input)
                if (version != 0x05 || result != 0x00) return null
                when (addressType) {
                    0x01 -> repeat(4) { readByte(input) }
                    0x03 -> repeat(readByte(input)) { readByte(input) }
                    0x04 -> repeat(16) { readByte(input) }
                    else -> return null
                }
                readByte(input)
                readByte(input)
                val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                Socks5ProxyCandidate(host, port, elapsed)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun readByte(input: BufferedInputStream): Int {
        val value = input.read()
        if (value < 0) throw IllegalStateException("Unexpected end of SOCKS5 response")
        return value
    }
}
