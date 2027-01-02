package org.matrixvpn.proxy

import java.net.InetSocketAddress
import java.net.Proxy

/** A public proxy candidate. It is not a VPN tunnel and does not change device-wide routing. */
data class ProxyCandidate(
    val scheme: Scheme,
    val host: String,
    val port: Int
) {
    enum class Scheme { HTTP, HTTPS, SOCKS4, SOCKS5 }

    fun toJavaProxy(): Proxy = Proxy(
        if (scheme == Scheme.SOCKS4 || scheme == Scheme.SOCKS5) Proxy.Type.SOCKS else Proxy.Type.HTTP,
        InetSocketAddress.createUnresolved(host, port)
    )

    fun displayAddress(): String = "${scheme.name.lowercase()}://$host:$port"

    companion object {
        private val linePattern = Regex(
            """(?i)^(?:(https?|socks4a?|socks5h?)://)?(\[[0-9a-f:]+]|[a-z0-9._-]+):(\d{1,5})$"""
        )

        fun parseLine(line: String): ProxyCandidate? {
            val value = line.trim().removePrefix("﻿")
            if (value.isEmpty() || value.startsWith("#") || value.startsWith("//")) return null
            val match = linePattern.matchEntire(value) ?: return null
            val schemeText = match.groupValues[1].lowercase()
            val host = match.groupValues[2].removePrefix("[").removeSuffix("]")
            val port = match.groupValues[3].toIntOrNull() ?: return null
            if (port !in 1..65535 || host.isBlank()) return null
            val scheme = when (schemeText) {
                "https" -> Scheme.HTTPS
                "socks4", "socks4a" -> Scheme.SOCKS4
                "socks5", "socks5h" -> Scheme.SOCKS5
                else -> Scheme.HTTP
            }
            return ProxyCandidate(scheme, host, port)
        }

        fun parseFeed(text: String): List<ProxyCandidate> {
            val unique = linkedMapOf<String, ProxyCandidate>()
            text.lineSequence().take(100_000).forEach { line ->
                parseLine(line)?.let { unique[it.displayAddress()] = it }
            }
            return unique.values.toList()
        }
    }
}
