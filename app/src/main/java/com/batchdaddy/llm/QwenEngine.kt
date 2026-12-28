package com.batchdaddy.llm

import org.json.JSONObject

data class QwenLoadInfo(
    val ok: Boolean,
    val error: String,
    val rawJson: String,
    val description: String = "",
    val paramsB: Double = 0.0,
    val nCtx: Int = 0,
    val threads: Int = 0,
    val vision: Boolean = false,
)

data class QwenGeneration(
    val ok: Boolean,
    val text: String,
    val error: String,
    val promptTokens: Int = 0,
    val generatedTokens: Int = 0,
    val promptMs: Double = 0.0,
    val genMs: Double = 0.0,
    val tokensPerSec: Double = 0.0,
    val backend: String = "CPU",
    val vision: Boolean = false,
    val rawJson: String = "",
)

/** Streaming callback: return false to cancel generation. Called on the generation thread. */
fun interface QwenTokenCallback {
    fun onToken(delta: String): Boolean
}

/**
 * JNI wrapper around libcoco_qwen (llama.cpp v1.2.0 + libmtmd).
 * CPU-only inference; this class never claims NPU execution.
 */
class QwenEngine {
    private external fun nativeLoad(modelPath: String, mmprojPath: String, nCtx: Int, nThreads: Int, nBatch: Int): String
    private external fun nativeFree()
    private external fun nativeGenerate(
        prompt: String, systemPrompt: String, maxTokens: Int,
        temperature: Float, topP: Float, withImage: Boolean, imagePath: String,
    ): String
    private external fun nativeChat(
        roles: Array<String>, contents: Array<String>, maxTokens: Int,
        temperature: Float, topP: Float, callback: QwenTokenCallback?,
    ): String
    private external fun nativeBackend(): String
    private external fun nativeLoaded(): Boolean
    private external fun nativeVisionAvailable(): Boolean

    fun load(
        modelPath: String,
        mmprojPath: String = "",
        nCtx: Int = 4096,
        threads: Int = Runtime.getRuntime().availableProcessors().coerceIn(2, 6),
        nBatch: Int = 512,
    ): QwenLoadInfo {
        val raw = try {
            nativeLoad(modelPath, mmprojPath, nCtx, threads, nBatch)
        } catch (e: Throwable) {
            return QwenLoadInfo(false, e.message ?: "native load failed", "")
        }
        return try {
            val j = JSONObject(raw)
            if (j.optBoolean("ok", false)) {
                QwenLoadInfo(
                    ok = true,
                    error = "",
                    rawJson = raw,
                    description = j.optString("description"),
                    paramsB = j.optDouble("params_b", 0.0),
                    nCtx = j.optInt("n_ctx", nCtx),
                    threads = j.optInt("n_threads", threads),
                    vision = j.optBoolean("vision", false),
                )
            } else {
                QwenLoadInfo(false, j.optString("error", "load failed"), raw)
            }
        } catch (_: Exception) {
            QwenLoadInfo(false, raw.ifBlank { "invalid native response" }, raw)
        }
    }

    fun free() {
        try { nativeFree() } catch (_: Throwable) {}
    }

    fun generate(
        prompt: String,
        systemPrompt: String = "",
        maxTokens: Int = 256,
        temperature: Float = 0.35f,
        topP: Float = 0.9f,
        withImage: Boolean = false,
        imagePath: String = "",
    ): QwenGeneration {
        val raw = try {
            nativeGenerate(prompt, systemPrompt, maxTokens, temperature, topP, withImage, imagePath)
        } catch (e: Throwable) {
            return QwenGeneration(false, "", e.message ?: "native generation failed")
        }
        return try {
            val j = JSONObject(raw)
            QwenGeneration(
                ok = j.optBoolean("ok", false),
                text = j.optString("text", ""),
                error = j.optString("error", ""),
                promptTokens = j.optInt("prompt_tokens", 0),
                generatedTokens = j.optInt("generated_tokens", 0),
                promptMs = j.optDouble("prompt_ms", 0.0),
                genMs = j.optDouble("gen_ms", 0.0),
                tokensPerSec = j.optDouble("tokens_per_sec", 0.0),
                backend = j.optString("backend", "CPU"),
                vision = j.optBoolean("vision", false),
                rawJson = raw,
            )
        } catch (_: Exception) {
            QwenGeneration(false, "", raw.ifBlank { "invalid native response" }, rawJson = raw)
        }
    }

    /**
     * Multi-turn chat with optional token streaming and cancellation.
     * Messages are (role, content) pairs: system / user / assistant.
     */
    fun chat(
        messages: List<Pair<String, String>>,
        maxTokens: Int = 512,
        temperature: Float = 0.3f,
        topP: Float = 0.9f,
        onToken: QwenTokenCallback? = null,
    ): QwenGeneration {
        val roles = Array(messages.size) { messages[it].first }
        val contents = Array(messages.size) { messages[it].second }
        val raw = try {
            nativeChat(roles, contents, maxTokens, temperature, topP, onToken)
        } catch (e: Throwable) {
            return QwenGeneration(false, "", e.message ?: "native chat failed")
        }
        return try {
            val j = JSONObject(raw)
            QwenGeneration(
                ok = j.optBoolean("ok", false),
                text = j.optString("text", ""),
                error = j.optString("error", ""),
                promptTokens = j.optInt("prompt_tokens", 0),
                generatedTokens = j.optInt("generated_tokens", 0),
                promptMs = j.optDouble("prompt_ms", 0.0),
                genMs = j.optDouble("gen_ms", 0.0),
                tokensPerSec = j.optDouble("tokens_per_sec", 0.0),
                backend = j.optString("backend", "CPU"),
                vision = false,
                rawJson = raw,
            )
        } catch (_: Exception) {
            QwenGeneration(false, "", raw.ifBlank { "invalid native chat response" }, rawJson = raw)
        }
    }

    val isLoaded: Boolean get() = try { nativeLoaded() } catch (_: Throwable) { false }
    val visionAvailable: Boolean get() = try { nativeVisionAvailable() } catch (_: Throwable) { false }
    val backend: String get() = try { nativeBackend() } catch (_: Throwable) { "CPU" }

    companion object {
        init {
            System.loadLibrary("coco_qwen")
        }
    }
}
