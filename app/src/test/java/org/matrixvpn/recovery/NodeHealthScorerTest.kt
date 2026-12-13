package org.matrixvpn.recovery

import org.junit.Assert.assertTrue
import org.junit.Test

class NodeHealthScorerTest {
    @Test
    fun recentFastSuccessfulProfileOutranksUntestedProfile() {
        val fast = NodeHealthScorer.score(8, 1, 180, 5 * 60 * 1000L, 8_000)
        val unknown = NodeHealthScorer.score(0, 0, 0, Long.MAX_VALUE, 0)
        assertTrue(fast > unknown)
    }

    @Test
    fun repeatedFailuresReduceProfileScore() {
        val mostlyWorking = NodeHealthScorer.score(9, 1, 400, 30 * 60 * 1000L, 2_000)
        val mostlyFailing = NodeHealthScorer.score(1, 9, 400, 30 * 60 * 1000L, 2_000)
        assertTrue(mostlyWorking > mostlyFailing)
    }

    @Test
    fun highDownloadThroughputOutranksNearZeroThroughput() {
        val fastDownload = NodeHealthScorer.score(8, 1, 500, 5 * 60 * 1000L, 12_000)
        val stalledDownload = NodeHealthScorer.score(8, 1, 500, 5 * 60 * 1000L, 40)
        assertTrue(fastDownload > stalledDownload)
    }
}
