package com.batchdaddy.llm

/**
 * Process-wide, serialized access to the single native Qwen engine.
 *
 * The JNI layer has one global llama.cpp model/context, so the worker service
 * (document jobs) and the interactive OCR/Qwen panel must never load or
 * generate concurrently. All calls go through this object's monitor.
 */
object QwenRuntime {
    private val engine = QwenEngine()

    @Synchronized
    fun loadIfNeeded(
        modelPath: String,
        mmprojPath: String = "",
        needVision: Boolean = false,
        nCtx: Int = 4096,
        nBatch: Int = 512,
    ): QwenLoadInfo {
        if (engine.isLoaded && (!needVision || engine.visionAvailable)) {
            return QwenLoadInfo(ok = true, error = "", rawJson = "", nCtx = nCtx)
        }
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
        return engine.load(modelPath, mmprojPath, nCtx, threads, nBatch)
    }

    @Synchronized
    fun generate(
        prompt: String,
        systemPrompt: String = "",
        maxTokens: Int = 256,
        temperature: Float = 0.3f,
        topP: Float = 0.9f,
        withImage: Boolean = false,
        imagePath: String = "",
    ): QwenGeneration = engine.generate(
        prompt = prompt,
        systemPrompt = systemPrompt,
        maxTokens = maxTokens,
        temperature = temperature,
        topP = topP,
        withImage = withImage,
        imagePath = imagePath,
    )

    /**
     * Multi-turn chat (same serialized engine monitor as generate/load).
     * [onToken] is invoked on the calling thread; return false to stop.
     */
    @Synchronized
    fun chat(
        messages: List<Pair<String, String>>,
        maxTokens: Int = 512,
        temperature: Float = 0.3f,
        topP: Float = 0.9f,
        onToken: QwenTokenCallback? = null,
    ): QwenGeneration = engine.chat(messages, maxTokens, temperature, topP, onToken)

    @Synchronized
    fun backend(): String = engine.backend

    @Synchronized
    fun isLoaded(): Boolean = engine.isLoaded

    @Synchronized
    fun visionAvailable(): Boolean = engine.visionAvailable
}
