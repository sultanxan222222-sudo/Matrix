package org.matrixvpn.recovery

import org.junit.Assert.assertTrue
import org.junit.Test

class NodeHealthScorerTest {
    @Test
    fun recentFastSuccessfulProfileOutranksUntestedProfile() {
        val fast = NodeHealthScorer.score(8, 1, 180, 5 * 60 * 1000L, 8_000, 1)
        val unknown = NodeHealthScorer.score(0, 0, 0, Long.MAX_VALUE, 0, 0)
        assertTrue(fast > unknown)
    }

    @Test
    fun repeatedFailuresReduceProfileScore() {
        val mostlyWorking = NodeHealthScorer.score(9, 1, 400, 30 * 60 * 1000L, 2_000, 1)
        val mostlyFailing = NodeHealthScorer.score(1, 9, 400, 30 * 60 * 1000L, 2_000, 1)
        assertTrue(mostlyWorking > mostlyFailing)
    }

    @Test
    fun highDownloadThroughputOutranksNearZeroThroughput() {
        val fastDownload = NodeHealthScorer.score(8, 1, 500, 5 * 60 * 1000L, 12_000, 1)
        val stalledDownload = NodeHealthScorer.score(8, 1, 500, 5 * 60 * 1000L, 0, 1)
        assertTrue(fastDownload > stalledDownload)
    }

    @Test
    fun missingDownloadMeasurementDoesNotPenalizeUntestedProfile() {
        val noDownloadSample = NodeHealthScorer.score(8, 1, 500, 5 * 60 * 1000L, 0, 0)
        val zeroDownloadSample = NodeHealthScorer.score(8, 1, 500, 5 * 60 * 1000L, 0, 1)
        assertTrue(noDownloadSample > zeroDownloadSample)
    }
}
