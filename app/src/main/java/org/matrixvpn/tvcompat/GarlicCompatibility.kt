package org.matrixvpn.ai

import android.content.Context
import android.net.Uri
import java.io.Closeable
import java.io.File
import java.util.concurrent.CompletableFuture
import org.matrixvpn.profile.SavedVpnProfile

/**
 * Tiny TV-only compatibility bridge.
 *
 * The full Garlic model, tokenizer, inference engine and model installer are excluded
 * from the TCL TV Lite source set. MATRIX's VPN workflow remains manual and its
 * measured-health recovery remains host-controlled without an on-device LLM.
 */
class GarlicProfileSelector(context: Context) : Closeable {
    @Volatile private var stopped = false
    @Volatile private var generation = 1L

    val isReady: Boolean = false
    @Volatile var lastDecisionSummary: String =
        "Локальная AI-модель отключена в облегчённой TV-сборке."

    fun restoreAutopilot(): Long {
        stopped = false
        return generation
    }

    fun beginAutopilot(): Long {
        stopped = false
        generation += 1L
        lastDecisionSummary = "TV Lite использует ручной выбор и измеренную историю соединений."
        return generation
    }

    fun isActive(token: Long): Boolean = !stopped && token > 0L

    fun emergencyStop(): Long {
        stopped = true
        generation += 1L
        return generation
    }

    data class InitializationResult(
        val ready: Boolean = false,
        val deviceAbi: String = "disabled-in-tv-lite"
    )

    fun initialize(modelDirectory: File): CompletableFuture<InitializationResult> =
        CompletableFuture.completedFuture(InitializationResult())

    fun recommend(
        suppliedProfiles: List<SavedVpnProfile>,
        tunnelActive: Boolean,
        currentProfileId: String?,
        excludedProfileIds: Set<String>,
        token: Long
    ): CompletableFuture<SavedVpnProfile?> =
        CompletableFuture.completedFuture(null)

    fun chat(message: String): CompletableFuture<String> =
        CompletableFuture.completedFuture("Локальная AI-модель отключена в версии TV Lite.")

    override fun close() {
        // No model, native runtime or background worker is loaded in TV Lite.
    }
}

/** No model-pack installer is shipped in the lightweight TV variant. */
class GarlicModelPackInstaller(context: Context) {
    data class InstallResult(
        val directory: String,
        val modelName: String
    )

    fun install(uri: Uri): CompletableFuture<InstallResult> {
        val result = CompletableFuture<InstallResult>()
        result.completeExceptionally(
            UnsupportedOperationException("Установка Garlic отключена в версии MATRIX TV Lite.")
        )
        return result
    }
}
