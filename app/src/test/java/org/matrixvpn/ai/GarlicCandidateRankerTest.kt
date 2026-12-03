package org.matrixvpn.ai

import org.junit.Assert.assertEquals
import org.junit.Test

class GarlicCandidateRankerTest {
    @Test
    fun prefersTheBestMeasuredHealthScore() {
        val ranked = GarlicCandidateRanker.rank(
            listOf(
                GarlicCandidateEvidence("slow", 62, 900, 8, 1800, 100),
                GarlicCandidateEvidence("healthy", 94, 800, 4, 240, 90),
                GarlicCandidateEvidence("unknown", 45, 0, 0, 0, 200)
            )
        )
        assertEquals(listOf("healthy", "slow", "unknown"), ranked)
    }

    @Test
    fun breaksEqualScoresByRecentSuccessThenSampleCountAndLatency() {
        val ranked = GarlicCandidateRanker.rank(
            listOf(
                GarlicCandidateEvidence("old", 80, 100, 20, 120, 100),
                GarlicCandidateEvidence("fresh", 80, 300, 2, 500, 90),
                GarlicCandidateEvidence("fast", 80, 300, 2, 100, 80),
                GarlicCandidateEvidence("more-samples", 80, 300, 8, 600, 70)
            )
        )
        assertEquals(listOf("more-samples", "fast", "fresh", "old"), ranked)
    }

    @Test
    fun emptyCandidateSetProducesNoRecommendation() {
        assertEquals(emptyList<String>(), GarlicCandidateRanker.rank(emptyList()))
    }
}
