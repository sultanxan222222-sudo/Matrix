package org.matrixvpn.ai

import android.content.Context
import android.os.Build
import java.io.Closeable
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * On-demand MATRIX policy adapter backed by the local Garlic Qwen3.5 engine.
 *
 * The model is deliberately not kept resident. Each chat/assessment creates a native
 * engine for that single operation and closes it in finally, releasing the CPU pool,
 * tokenizer allocations and OpenCL/Vulkan resources before the future is completed.
 */
class GarlicMatrixPolicy(
    context: Context,
    private val modelDirectory: File
) : Closeable {
    private val appContext = context.applicationContext
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "matrix-garlic-on-demand").apply { isDaemon = true }
    }
    private val closed = AtomicBoolean(false)
    @Volatile private var prepared = false

    /**
     * Prepares the app-private model location and native libraries only.
     * It does NOT load model weights or reserve RAM/GPU memory.
     */
    fun initialize(): CompletableFuture<InitializationResult> = submit {
        require(modelDirectory.isDirectory || modelDirectory.mkdirs()) {
            "Cannot create private model directory."
        }
        require(modelDirectory.usableSpace > 600L * 1024L * 1024L) {
            "Для распаковки встроенной модели Garlic нужно не менее 600 МиБ свободного места."
        }
        System.loadLibrary("OpenCL")
        System.loadLibrary("matrix_garlic")
        prepared = true
        InitializationResult(
            ready = true,
            modelDirectory = modelDirectory.absolutePath,
            deviceAbi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
        )
    }

    /** One bounded policy decision; the native engine is destroyed before completion. */
    fun assess(observationJson: String): CompletableFuture<String> = submit {
        require(observationJson.isNotBlank() && observationJson.length <= 64 * 1024) {
            "Network observation is empty or too large."
        }
        withEngine { handle -> nativeEvaluate(handle, observationJson) }
    }

    /** One bounded chat turn; no Garlic model remains resident after the answer. */
    fun chat(message: String): CompletableFuture<String> = submit {
        require(message.isNotBlank() && message.length <= 6000) {
            "Сообщение пустое или слишком длинное."
        }
        withEngine { handle -> nativeChat(handle, message) }
    }

    private fun <T> withEngine(action: (Long) -> T): T {
        check(prepared) { "Garlic MATRIX policy is not prepared." }
        val handle = nativeCreate(appContext.assets, modelDirectory.absolutePath)
        check(handle != 0L) {
            val reason = runCatching { nativeGetLastError() }.getOrNull()?.takeIf(String::isNotBlank)
            reason ?: "Garlic could not initialize. Check the model pack and Vulkan/OpenCL runtime."
        }
        return try {
            action(handle)
        } finally {
            // nativeClose drains the OpenCL queue, releases GPU objects, frees the
            // model pool/tokenizer and destroys the per-request engine.
            nativeClose(handle)
        }
    }

    private fun <T> submit(action: () -> T): CompletableFuture<T> {
        val future = CompletableFuture<T>()
        if (closed.get()) {
            future.completeExceptionally(IllegalStateException("Garlic MATRIX policy is closed."))
            return future
        }
        try {
            executor.execute {
                if (closed.get()) {
                    future.completeExceptionally(IllegalStateException("Garlic MATRIX policy is closed."))
                } else {
                    try {
                        future.complete(action())
                    } catch (error: Throwable) {
                        future.completeExceptionally(error)
                    }
                }
            }
        } catch (error: RuntimeException) {
            future.completeExceptionally(error)
        }
        return future
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            // The executor serializes requests. An in-flight answer is allowed to finish
            // and its finally block releases Garlic before the worker terminates.
            executor.shutdown()
        }
    }

    private external fun nativeCreate(assetManager: android.content.res.AssetManager, modelDirectory: String): Long
    private external fun nativeGetLastError(): String
    private external fun nativeEvaluate(handle: Long, observationJson: String): String
    private external fun nativeChat(handle: Long, userMessage: String): String
    private external fun nativeClose(handle: Long)

    data class InitializationResult(
        val ready: Boolean,
        val modelDirectory: String,
        val deviceAbi: String
    )
}
