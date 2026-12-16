package org.matrixvpn.ai

import android.content.Context
import java.io.Closeable
import java.io.File
import java.util.concurrent.CompletableFuture
import org.json.JSONArray
import org.json.JSONObject
import org.matrixvpn.profile.SavedVpnProfile
import org.matrixvpn.profile.SecureProfileVault
import org.matrixvpn.recovery.NodeHealthStore

/**
 * Host-owned bridge between the Garlic model and MATRIX's saved VPN profile pool.
 * Garlic can rank only profiles supplied by the host; it never receives configuration
 * text, credentials, private keys, raw endpoints or arbitrary network tools.
 */
class GarlicProfileSelector(context: Context) : Closeable {
    private val app = context.applicationContext
    private val latch = AutopilotSafetyLatch()
    private val preferences = app.getSharedPreferences("matrix_garlic_controller", Context.MODE_PRIVATE)

    @Volatile private var policy: GarlicMatrixPolicy? = null
    @Volatile var isReady: Boolean = false
        private set
    @Volatile var lastDecisionSummary: String = "AI ожидает сетевое событие."
        private set

    fun restoreAutopilot(): Long {
        val enabled = preferences.getBoolean("autopilot_enabled", false)
        val stopped = preferences.getBoolean("emergency_stop", false)
        return if (enabled && !stopped) latch.enable() else 0L
    }

    fun beginAutopilot(): Long {
        preferences.edit()
            .putBoolean("autopilot_enabled", true)
            .putBoolean("emergency_stop", false)
            .apply()
        lastDecisionSummary = "Автопилот включён; анализ при выборе профиля и проблемах канала."
        return latch.enable()
    }

    fun isActive(token: Long): Boolean = token != 0L && latch.isActive(token)

    fun emergencyStop(): Long {
        preferences.edit()
            .putBoolean("autopilot_enabled", false)
            .putBoolean("emergency_stop", true)
            .apply()
        lastDecisionSummary = "Автопилот остановлен пользователем."
        return latch.emergencyStop()
    }

    fun initialize(modelDirectory: File): CompletableFuture<GarlicMatrixPolicy.InitializationResult> {
        val next = GarlicMatrixPolicy(app, modelDirectory)
        val previous = policy
        policy = next
        isReady = false
        previous?.close()
        return next.initialize().thenApply { result ->
            if (policy === next) {
                isReady = result.ready
                lastDecisionSummary = if (result.ready) {
                    "Garlic готов; ожидает выбор профиля или событие качества VPN."
                } else "Garlic не прошёл инициализацию."
            }
            result
        }
    }

    fun recommend(
        suppliedProfiles: List<SavedVpnProfile>,
        tunnelActive: Boolean,
        currentProfileId: String?,
        excludedProfileIds: Set<String>,
        token: Long
    ): CompletableFuture<SavedVpnProfile?> {
        val currentPolicy = policy
        if (!isReady || currentPolicy == null || !isActive(token)) {
            lastDecisionSummary = "Модель или автопилот не готовы; автоматический выбор не выполнялся."
            return CompletableFuture.completedFuture(null)
        }

        val candidates = suppliedProfiles
            .filter { it.id !in excludedProfileIds && it.id != currentProfileId }
            .distinctBy { it.id }
            .take(12)
        if (candidates.isEmpty()) {
            lastDecisionSummary = "Нет разрешённых резервных профилей для анализа."
            return CompletableFuture.completedFuture(null)
        }

        val allowedIds = candidates.map { it.id }.toSet()
        val now = System.currentTimeMillis()
        val descriptors = JSONArray()
        val health = JSONArray()

        for (profile in candidates) {
            val sample = NodeHealthStore.snapshot(app, profile.id)
            val total = sample.sampleCount
            val failurePercent = if (total > 0) sample.failures * 100 / total else -1
            val ageSeconds = if (sample.lastTestAt > 0L) {
                (now - sample.lastTestAt).coerceAtLeast(0L) / 1000L
            } else {
                -1L
            }

            descriptors.put(
                JSONObject()
                    .put("profile_id", profile.id)
                    .put("provider", profile.provider.take(40))
                    .put("format", profile.format.take(24))
                    .put("health_score", NodeHealthStore.score(app, profile.id))
                    .put("sample_count", total)
            )
            health.put(
                JSONObject()
                    .put("profile_id", profile.id)
                    .put("success_count", sample.successes)
                    .put("failure_count", sample.failures)
                    .put("probe_failure_percent", failurePercent)
                    .put("https_average_ms", sample.averageLatencyMs)
                    .put("download_average_kbps", sample.averageDownloadKbps)
                    .put("download_sample_count", sample.downloadSampleCount)
                    .put("sample_count", total)
                    .put("age_seconds", ageSeconds)
            )
        }

        val observation = JSONObject()
            .put("policy_scope", if (tunnelActive) "vpn_failover" else "vpn_candidate_selection")
            .put("automatic_connection_authorized", true)
            .put("failover_required", tunnelActive)
            .put("current_tunnel_health", if (tunnelActive) "UNREACHABLE" else "DISCONNECTED")
            .put(
                "selection_objective",
                "Choose only among MATRIX-authorized saved profiles. Prefer recent successful HTTPS checks, fewer failures, lower measured HTTPS duration, and higher measured download throughput. Never infer unmeasured performance."
            )
            .put("tunnel_active", tunnelActive)
            .put("current_profile_id", currentProfileId ?: JSONObject.NULL)
            .put(
                "connectivity_known",
                currentProfileId?.let { NodeHealthStore.snapshot(app, it).sampleCount > 0 } ?: false
            )
            .put("candidate_count", candidates.size)
            .put("candidate_profile_ids", JSONArray().apply { candidates.forEach { put(it.id) } })
            .put("candidate_descriptors", descriptors)
            .put("candidate_health", health)
            .put("failed_profile_ids", JSONArray().apply { excludedProfileIds.forEach { put(it) } })
            .toString()

        // The model is the primary decision-maker. If its output is malformed or inference
        // fails, MATRIX still makes progress using measured local history; the VPN host then
        // performs a real connection + HTTPS verification before accepting any failover.
        return currentPolicy.assess(observation).handle { raw, inferenceError ->
            if (!isActive(token)) return@handle null
            val modelAttempt: Result<SavedVpnProfile?> = if (inferenceError == null) {
                runCatching {
                    val advice = GarlicPolicyOutputGate.validateForTunnelState(
                        raw = raw,
                        allowedCandidateIds = allowedIds,
                        tunnelActive = tunnelActive,
                        currentProfileId = currentProfileId
                    )
                    require(advice.confidence >= 0.60) {
                        "Garlic confidence below 0.60."
                    }
                    val expectedAction = if (tunnelActive) {
                        GarlicPolicyOutputGate.Action.PROPOSE_FAILOVER
                    } else {
                        GarlicPolicyOutputGate.Action.CONNECT_PROFILE
                    }
                    require(advice.action == expectedAction) {
                        "Garlic returned ${advice.action}; expected $expectedAction."
                    }
                    candidates.firstOrNull { it.id == advice.profileId }
                }
            } else {
                Result.failure(inferenceError)
            }
            val modelChoice = modelAttempt.getOrNull()

            if (modelChoice != null) {
                lastDecisionSummary = "Garlic AI выбрал ${modelChoice.name} по сетевым показателям."
                modelChoice
            } else {
                val detail = generateSequence(modelAttempt.exceptionOrNull()) { it.cause }
                    .mapNotNull { it.message?.takeIf(String::isNotBlank) }
                    .lastOrNull()
                    ?: "модель вернула пустое решение"
                val fallback = rankByMeasuredHistory(candidates)
                lastDecisionSummary = if (fallback != null) {
                    "Резервный выбор MATRIX по истории проверок: ${fallback.name}. Причина: ${detail.take(120)}."
                } else {
                    "Garlic не дал безопасного решения: ${detail.take(150)}."
                }
                fallback
            }
        }
    }

    fun chat(message: String): CompletableFuture<String> {
        val currentPolicy = policy
        if (!isReady || currentPolicy == null) {
            return CompletableFuture.completedFuture(
                "Модель Garlic ещё не готова. Нажмите «MATRIX AI • ПРОБУДИТЬ» и дождитесь GARLIC ONLINE."
            )
        }
        return currentPolicy.chat(message)
    }

    private fun rankByMeasuredHistory(candidates: List<SavedVpnProfile>): SavedVpnProfile? {
        val evidence = candidates.map { profile ->
            val sample = NodeHealthStore.snapshot(app, profile.id)
            GarlicCandidateEvidence(
                profileId = profile.id,
                healthScore = NodeHealthStore.score(app, profile.id),
                lastSuccessAt = sample.lastSuccessAt,
                sampleCount = sample.sampleCount,
                averageLatencyMs = sample.averageLatencyMs,
                createdAt = profile.createdAt
            )
        }
        val firstId = GarlicCandidateRanker.rank(evidence).firstOrNull() ?: return null
        return candidates.firstOrNull { it.id == firstId }
    }

    override fun close() {
        latch.emergencyStop()
        val old = policy
        policy = null
        isReady = false
        old?.close()
    }
}
