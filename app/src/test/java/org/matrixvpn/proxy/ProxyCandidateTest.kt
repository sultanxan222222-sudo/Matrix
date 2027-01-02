package org.matrixvpn.proxy

import org.junit.Assert.*
import org.junit.Test

class ProxyCandidateTest {
    @Test fun parsesSupportedProxySchemes() {
        assertEquals(ProxyCandidate.Scheme.HTTP, ProxyCandidate.parseLine("1.2.3.4:8080")?.scheme)
        assertEquals(ProxyCandidate.Scheme.HTTPS, ProxyCandidate.parseLine("https://proxy.example:443")?.scheme)
        assertEquals(ProxyCandidate.Scheme.SOCKS4, ProxyCandidate.parseLine("socks4://1.2.3.4:1080")?.scheme)
        assertEquals(ProxyCandidate.Scheme.SOCKS5, ProxyCandidate.parseLine("socks5://1.2.3.4:1080")?.scheme)
    }

    @Test fun rejectsMalformedCandidatesAndDeduplicates() {
        assertNull(ProxyCandidate.parseLine("not-a-proxy"))
        assertNull(ProxyCandidate.parseLine("1.2.3.4:99999"))
        assertEquals(1, ProxyCandidate.parseFeed("1.2.3.4:8080\n1.2.3.4:8080\n# comment").size)
    }
}
