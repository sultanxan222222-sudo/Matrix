package org.matrixvpn.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PublicHttpConnectProxyScoutTest {
    @Test fun parsesAndDeduplicatesPublicHostPortRows() {
        val result = PublicHttpConnectProxyScout.parseCandidates(
            """
            203.0.113.10:8080
            203.0.113.10:8080
            proxy.example:3128
            http://proxy.example:8080
            localhost:8888
            127.0.0.1:8080
            192.168.1.5:8080
            proxy.example:99999
            user:pass@proxy.example:8080
            """.trimIndent()
        )
        assertEquals(3, result.size)
        assertTrue(result.contains("203.0.113.10" to 8080))
        assertTrue(result.contains("proxy.example" to 3128))
        assertTrue(result.contains("proxy.example" to 8080))
    }

    @Test fun rejectsMalformedRowsAndPrivateRanges() {
        val result = PublicHttpConnectProxyScout.parseCandidates(
            "not-an-address\n10.0.0.2:80\n172.20.1.2:8080\n169.254.1.1:3128\nexample.com:0"
        )
        assertTrue(result.isEmpty())
        assertFalse(result.contains("10.0.0.2" to 80))
    }

    @Test fun rejectsInvalidProbePortWithoutOpeningSocket() {
        assertEquals(null, PublicHttpConnectProxyScout.probe("127.0.0.1", 0))
        assertEquals(null, PublicHttpConnectProxyScout.probe("127.0.0.1", 65536))
    }
}
