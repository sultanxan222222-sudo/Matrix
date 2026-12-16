package org.matrixvpn.ai

/** Sanitized, local-only evidence used when on-device model inference cannot return a valid decision. */
data class GarlicCandidateEvidence(
    val profileId: String,
    val healthScore: Int,
    val lastSuccessAt: Long,
    val sampleCount: Int,
    val averageLatencyMs: Long,
    val createdAt: Long
)

/** Deterministic fallback ordering; it never opens a tunnel or authorizes a profile. */
object GarlicCandidateRanker {
    fun rank(candidates: List<GarlicCandidateEvidence>): List<String> =
        candidates.sortedWith(
            compareByDescending<GarlicCandidateEvidence> { it.healthScore.coerceIn(0, 100) }
                .thenByDescending { it.lastSuccessAt }
                .thenByDescending { it.sampleCount.coerceAtLeast(0) }
                .thenBy {
                    it.averageLatencyMs.takeIf { latency -> latency > 0L } ?: Long.MAX_VALUE
                }
                .thenByDescending { it.createdAt }
        ).map { it.profileId }
}
