package com.batchdaddy.worker

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.Base64
import android.util.Log
import com.batchdaddy.compute.LegacyXor
import com.batchdaddy.compute.MatMulI32
import com.batchdaddy.compute.MatMulSpec
import com.batchdaddy.inference.InferenceResult
import com.batchdaddy.inference.InferenceRunner
import com.batchdaddy.llm.ModelManager
import com.batchdaddy.llm.QwenRuntime
import com.batchdaddy.net.RemoteTask
import com.batchdaddy.ocr.OcrEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import kotlin.math.max
import kotlin.math.min

enum class JobKind(val wire: String) {
    MATMUL_I32("MATMUL_I32"),
    INFERENCE("INFERENCE"),
    DOC_OCR_ANALYZE("DOC_OCR_ANALYZE"),
    LEGACY_XOR("CUSTOM_BINARY"),
}

data class TaskExecution(
    /** Base64 uploaded as `data_b64`; empty when [error] is set. */
    val dataB64: String,
    /** Hex SHA-256 for history/UI. For MATMUL this is the verifier hash. */
    val resultSha256: String,
    val jobKind: JobKind,
    /** VERIFIED / NNAPI / CPU / LEGACY / DOC_OCR / DOC_OCR_QWEN / ERROR */
    val kind: String,
    val latencyMs: Double,
    val detail: String,
    val error: String = "",
) {
    companion object {
        fun error(kind: JobKind, message: String, latencyMs: Double = 0.0): TaskExecution =
            TaskExecution(
                dataB64 = "",
                resultSha256 = "",
                jobKind = kind,
                kind = "ERROR",
                latencyMs = latencyMs,
                detail = message.take(200),
                error = message,
            )
    }
}

/**
 * Executes one tracker task on the phone.
 *
 * Job type resolution: an explicit tracker `job_type` hint wins, otherwise the
 * payload JSON is inspected. Unknown jobs fall back to the 0.3.x XOR path so old
 * CUSTOM_BINARY work keeps completing.
 */
class TaskRunner(private val context: Context) {

    companion object {
        private const val TAG = "NpuKingTask"
        private const val DOC_JOB_TYPE = "DOC_OCR_ANALYZE"
        private const val MAX_PAGE_CHARS = 50_000
        private const val MAX_PROMPT_CHARS = 8_000
        private const val MAX_REDUCE_CHARS = 7_000
    }

    fun classify(task: RemoteTask): JobKind {
        val hint = task.jobType.uppercase()
        when {
            hint.contains("DOC_OCR") || hint.contains("DOCUMENT") || hint.contains("OCR") ||
                hint.contains("ANALYZE") -> return JobKind.DOC_OCR_ANALYZE
            hint.contains("INFERENCE") || hint.contains("MODEL") -> return JobKind.INFERENCE
            hint.contains("MATMUL") || hint.contains("TENSOR") -> return JobKind.MATMUL_I32
            hint.contains("CUSTOM") || hint.contains("BINARY") || hint.contains("XOR") ||
                hint.contains("LEGACY") -> return JobKind.LEGACY_XOR
        }
        val json = resolveJson(task) ?: return JobKind.LEGACY_XOR
        return when {
            json.optString("kind").equals(DOC_JOB_TYPE, ignoreCase = true) ||
                (json.has("page_start") && json.has("ocr")) -> JobKind.DOC_OCR_ANALYZE
            json.has("model") || json.has("image") || json.has("expected_top1") ->
                JobKind.INFERENCE
            json.has("m") && json.has("n") && json.has("k") -> JobKind.MATMUL_I32
            else -> JobKind.LEGACY_XOR
        }
    }

    /**
     * Synchronous compute; the caller wraps this in `withTimeout` and supplies
     * [isActive] so long matrix work stops when the task deadline expires.
     * [inputData] is the private task input fetched by WorkerService for
     * DOC_OCR_ANALYZE tasks (PDF/image bytes for map, chunk JSON for reduce).
     */
    fun execute(task: RemoteTask, isActive: () -> Boolean, inputData: ByteArray? = null): TaskExecution {
        val started = System.nanoTime()
        val kind = classify(task)
        val json = if (kind == JobKind.LEGACY_XOR) null else resolveJson(task)
        val outcome = try {
            when (kind) {
                JobKind.MATMUL_I32 -> runMatMul(json, isActive)
                JobKind.INFERENCE -> runInference(json, isActive)
                JobKind.DOC_OCR_ANALYZE -> runDocument(json, inputData, isActive)
                JobKind.LEGACY_XOR -> runLegacy(task)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(TAG, "Task ${task.taskId} (${kind.wire}) failed", e)
            TaskExecution.error(kind, e.message ?: e.javaClass.simpleName)
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000.0
        val withTime = outcome.copy(latencyMs = elapsedMs)
        Log.i(
            TAG,
            "Task ${task.taskId} ${withTime.jobKind.wire} ${withTime.kind} " +
                "in ${"%.1f".format(elapsedMs)}ms sha=${withTime.resultSha256.take(16)} err=${withTime.error}",
        )
        return withTime
    }

    private fun runMatMul(json: JSONObject?, isActive: () -> Boolean): TaskExecution {
        if (json == null) {
            return TaskExecution.error(
                JobKind.MATMUL_I32,
                "MATMUL_I32 payload is not JSON; expected {\"m\":..,\"n\":..,\"k\":..,\"seed\":..}",
            )
        }
        val m = requiredInt(json, "m") ?: return missing(json, "m")
        val n = requiredInt(json, "n") ?: return missing(json, "n")
        val k = requiredInt(json, "k") ?: return missing(json, "k")
        // Seed is a full Int32; Int.MIN_VALUE is valid and must not be mistaken
        // for "missing". Absent seed keeps the historical 0 default.
        val seed = if (json.has("seed") && !json.isNull("seed")) json.optInt("seed", 0) else 0
        val spec = try {
            MatMulSpec(m, n, k, seed).also { it.validate() }
        } catch (e: IllegalArgumentException) {
            return TaskExecution.error(JobKind.MATMUL_I32, e.message ?: "invalid dimensions")
        }

        val started = System.nanoTime()
        val result = MatMulI32.compute(spec) {
            if (!isActive()) throw CancellationException("task cancelled")
        }
        val computeMs = (System.nanoTime() - started) / 1_000_000.0

        // Frozen worker result format: the tracker only needs the digest and
        // dimensions; the C matrix is never uploaded.
        val body = JSONObject()
            .put("sha256", result.sha256)
            .put("m", m)
            .put("n", n)
            .put("k", k)
            .put("compute_ms", computeMs)
        val bytes = body.toString().toByteArray(StandardCharsets.UTF_8)
        return TaskExecution(
            dataB64 = Base64.encodeToString(bytes, Base64.NO_WRAP),
            resultSha256 = result.sha256,
            jobKind = JobKind.MATMUL_I32,
            kind = "VERIFIED",
            latencyMs = computeMs,
            detail = "${m}x${n}x${k} seed=$seed sha=${result.sha256.take(16)}",
        )
    }

    private fun runInference(json: JSONObject?, isActive: () -> Boolean): TaskExecution {
        if (json == null) {
            return TaskExecution.error(JobKind.INFERENCE, "INFERENCE payload is not JSON")
        }
        val runner = InferenceRunner(context)
        val model = json.optString("model", InferenceRunner.DEFAULT_MODEL)
        val image = json.optString("image", InferenceRunner.DEFAULT_IMAGE)
        val expected = parseExpected(json, runner)
        if (!isActive()) throw CancellationException("task cancelled")

        val result: InferenceResult = runner.run(
            modelAlias = model,
            imageAlias = image,
            expectedTop1 = expected.index,
            expectedLabel = expected.label,
            preferNnapi = true,
            warmupRuns = 0,
            runs = 1,
        )
        if (!isActive()) throw CancellationException("task cancelled")
        if (result.top1 == null) {
            return TaskExecution.error(JobKind.INFERENCE, "Inference produced no scores")
        }

        val body = result.json().put("compute_ms", result.latencyMs)
        val bytes = body.toString().toByteArray(StandardCharsets.UTF_8)
        val digest = MatMulI32.sha256Hex(bytes)
        return TaskExecution(
            dataB64 = Base64.encodeToString(bytes, Base64.NO_WRAP),
            resultSha256 = digest,
            jobKind = JobKind.INFERENCE,
            kind = result.delegate.uppercase(),
            latencyMs = result.latencyMs,
            detail = "top1 #${result.top1.index} ${result.top1.label} " +
                "(${result.top1.score}/255) delegate=${result.delegate}" +
                if (result.fallbackReason.isNotBlank()) " fallback=${result.fallbackReason.take(60)}" else "",
        )
    }

    /** Document OCR (ML Kit) + optional Qwen analysis, map or reduce stage. */
    private fun runDocument(json: JSONObject?, inputData: ByteArray?, isActive: () -> Boolean): TaskExecution {
        if (json == null) {
            return TaskExecution.error(JobKind.DOC_OCR_ANALYZE, "DOC_OCR_ANALYZE payload is not JSON")
        }
        val stage = json.optString("stage", "map").lowercase()
        val analyze = json.optJSONObject("analyze") ?: JSONObject().put("mode", "none")
        val mode = analyze.optString("mode", "none").lowercase()
        val started = System.nanoTime()
        var ocrMs = 0.0
        var llmMs = 0.0
        var promptTokens = 0
        var generatedTokens = 0
        var tokensPerSec = 0.0

        val body = JSONObject()
            .put("version", 1)
            .put("job_type", DOC_JOB_TYPE)
            .put("stage", stage)
            .put("npu_claimed", false)

        val engineInfo = JSONObject()
        var pageStart = 0
        var pageEnd = 0

        if (stage == "reduce") {
            if (inputData == null || inputData.isEmpty()) {
                throw IllegalStateException("reduce task input missing")
            }
            val inputJson = JSONObject(String(inputData, StandardCharsets.UTF_8))
            val contextText = buildReduceContext(inputJson)
            if (contextText.isBlank()) throw IllegalStateException("no chunk results to reduce")
            val outcome = if (mode != "none") {
                runQwenAnalysis(mode, analyze, contextText, isReduce = true, isActive = isActive)
            } else null
            if (outcome != null) {
                llmMs += outcome.llmMs
                promptTokens += outcome.promptTokens
                generatedTokens += outcome.generatedTokens
                tokensPerSec = outcome.tokensPerSec
                body.put("analysis", outcome.analysis)
            } else {
                body.put("analysis", JSONObject.NULL)
            }
            engineInfo.put("ocr", "none").put("pdf", "none").put("llm", "qwen.cpp-cpu")
        } else {
            if (inputData == null || inputData.isEmpty()) {
                throw IllegalStateException("map task input missing")
            }
            val input = json.optJSONObject("input") ?: throw IllegalStateException("input metadata missing")
            val expectedSha = input.optString("sha256", "")
            val gotSha = MatMulI32.sha256Hex(inputData)
            if (expectedSha.isBlank() || !gotSha.equals(expectedSha, ignoreCase = true)) {
                throw IllegalStateException("input sha256 mismatch")
            }
            pageStart = json.optInt("page_start", 0)
            pageEnd = json.optInt("page_end", pageStart + 1)
            val mime = input.optString("mime", "")
            val ocr = ocrPages(inputData, mime, pageStart, pageEnd, isActive)
            ocrMs = ocr.ocrMs
            val pages = JSONArray()
            for (p in ocr.pages) {
                pages.put(JSONObject()
                    .put("page", p.index)
                    .put("text", p.text)
                    .put("chars", p.text.length)
                    .put("ocr_ms", p.latencyMs))
            }
            body.put("input_sha256", expectedSha)
                .put("page_start", pageStart)
                .put("page_end", pageEnd)
                .put("page_count", json.optInt("page_count", pageEnd))
                .put("pages", pages)
                .put("full_text_sha256", canonicalPagesHash(ocr.texts))
            if (mode != "none") {
                val docText = ocr.texts.joinToString("\n\n").take(MAX_PROMPT_CHARS)
                val outcome = runQwenAnalysis(mode, analyze, docText, isReduce = false, isActive = isActive)
                llmMs += outcome.llmMs
                promptTokens += outcome.promptTokens
                generatedTokens += outcome.generatedTokens
                tokensPerSec = outcome.tokensPerSec
                body.put("analysis", outcome.analysis)
            } else {
                body.put("analysis", JSONObject.NULL)
            }
            engineInfo.put("ocr", "mlkit-text-recognition-v2-latin").put("pdf", "android-pdf-renderer")
            if (mode != "none") engineInfo.put("llm", "qwen.cpp-cpu")
        }

        val totalMs = (System.nanoTime() - started) / 1_000_000.0
        val modelInfo = JSONObject()
            .put("name", ModelManager.QWEN_TEXT.name)
            .put("sha256", ModelManager.QWEN_TEXT.sha256)
            .put("backend", "CPU")
            .put("npu_claimed", false)
        body.put("engine", engineInfo)
            .put("model", modelInfo)
            .put("metrics", JSONObject()
                .put("ocr_ms", ocrMs)
                .put("llm_ms", llmMs)
                .put("total_ms", totalMs)
                .put("prompt_tokens", promptTokens)
                .put("generated_tokens", generatedTokens)
                .put("tokens_per_sec", tokensPerSec))
        val bytes = body.toString().toByteArray(StandardCharsets.UTF_8)
        val digest = MatMulI32.sha256Hex(bytes)
        val detail = if (stage == "reduce") {
            "reduce mode=$mode tokens=$generatedTokens"
        } else {
            val modePart = if (mode != "none") " +qwen($mode)" else ""
            "pages $pageStart..$pageEnd ocr${modePart} tokens=$generatedTokens"
        }
        return TaskExecution(
            dataB64 = Base64.encodeToString(bytes, Base64.NO_WRAP),
            resultSha256 = digest,
            jobKind = JobKind.DOC_OCR_ANALYZE,
            kind = if (mode != "none") "DOC_OCR_QWEN" else "DOC_OCR",
            latencyMs = totalMs,
            detail = detail,
        )
    }

    private data class OcrPage(val index: Int, val text: String, val latencyMs: Double)
    private data class OcrPages(val pages: List<OcrPage>, val texts: List<String>, val ocrMs: Double)

    private fun ocrPages(
        inputData: ByteArray,
        mime: String,
        pageStart: Int,
        pageEnd: Int,
        isActive: () -> Boolean,
    ): OcrPages {
        val pages = ArrayList<OcrPage>()
        val texts = ArrayList<String>()
        var ocrMs = 0.0
        if (mime.startsWith("image/")) {
            if (!isActive()) throw CancellationException("task cancelled")
            val bmp = decodeImage(inputData)
            try {
                val result = runBlocking { OcrEngine.recognize(bmp) }
                val text = result.text.trim().take(MAX_PAGE_CHARS)
                pages.add(OcrPage(pageStart, text, result.latencyMs))
                texts.add(text)
                ocrMs += result.latencyMs
            } finally {
                bmp.recycle()
            }
            return OcrPages(pages, texts, ocrMs)
        }
        // PDF: render requested page range with Android PdfRenderer, OCR each page.
        val tmp = File(context.cacheDir, "doc-${System.currentTimeMillis()}.pdf")
        tmp.outputStream().use { it.write(inputData) }
        var pfd: ParcelFileDescriptor? = null
        var renderer: PdfRenderer? = null
        try {
            pfd = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY)
            renderer = PdfRenderer(pfd)
            if (pageStart < 0 || pageEnd > renderer.pageCount || pageStart >= pageEnd) {
                throw IllegalArgumentException("page range $pageStart..$pageEnd invalid for ${renderer.pageCount} pages")
            }
            for (i in pageStart until pageEnd) {
                if (!isActive()) throw CancellationException("task cancelled")
                if (i >= renderer.pageCount) throw IllegalArgumentException("page $i out of range")
                val page = renderer.openPage(i)
                val scale = min(2.5f, 1600f / max(page.width, page.height).coerceAtLeast(1))
                val w = max(1, (page.width * scale).toInt())
                val h = max(1, (page.height * scale).toInt())
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                try {
                    bmp.eraseColor(Color.WHITE)
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    val result = runBlocking { OcrEngine.recognize(bmp) }
                    val text = result.text.trim().take(MAX_PAGE_CHARS)
                    pages.add(OcrPage(i, text, result.latencyMs))
                    texts.add(text)
                    ocrMs += result.latencyMs
                } finally {
                    bmp.recycle()
                    page.close()
                }
            }
        } finally {
            try { renderer?.close() } catch (_: Exception) {}
            try { pfd?.close() } catch (_: Exception) {}
            tmp.delete()
        }
        return OcrPages(pages, texts, ocrMs)
    }

    private fun decodeImage(bytes: ByteArray): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw IllegalArgumentException("unsupported or corrupt image")
        }
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / sample > 2048) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            ?: throw IllegalArgumentException("unable to decode image")
    }

    private data class QwenOutcome(
        val analysis: JSONObject,
        val llmMs: Double,
        val promptTokens: Int,
        val generatedTokens: Int,
        val tokensPerSec: Double,
    )

    private fun runQwenAnalysis(
        mode: String,
        analyze: JSONObject,
        sourceText: String,
        isReduce: Boolean,
        isActive: () -> Boolean,
    ): QwenOutcome {
        if (!isActive()) throw CancellationException("task cancelled")
        val manager = ModelManager(context)
        val state = manager.state(ModelManager.QWEN_TEXT)
        if (!state.verified) {
            throw IllegalStateException("Qwen text model missing or unverified on this worker")
        }
        val load = QwenRuntime.loadIfNeeded(state.file.absolutePath)
        if (!load.ok) throw IllegalStateException("Qwen load failed: ${load.error}")

        val promptExtra = analyze.optString("prompt", "").trim()
        val schema = analyze.optJSONObject("fields_schema")
        val maxTokens = analyze.optInt("max_tokens", 200).coerceIn(32, 512)
        val sourceLabel = if (isReduce) "Section notes:" else "Document text:"
        val truncated = sourceText.take(if (isReduce) MAX_REDUCE_CHARS else MAX_PROMPT_CHARS)
        val prompt = when (mode) {
            "fields" -> {
                val schemaText = schema?.toString() ?: "{}"
                val instruction = if (isReduce) {
                    "Merge the partial field extractions into one JSON object matching this JSON schema."
                } else {
                    "Extract structured fields from the document text and return one JSON object matching this JSON schema."
                }
                "$instruction\nSchema: $schemaText\nRules: return ONLY valid JSON (no prose or markdown fences). Missing values may be null.\n" +
                    (if (promptExtra.isNotEmpty()) "Extra instruction: $promptExtra\n" else "") +
                    "\n$sourceLabel\n$truncated"
            }
            "classify" -> {
                val instruction = promptExtra.ifBlank {
                    if (isReduce) "Combine the section notes into one final classification label."
                    else "Classify this document with one short label."
                }
                "$instruction\nRules: return only the short label.\n\n$sourceLabel\n$truncated"
            }
            else -> {
                val instruction = promptExtra.ifBlank {
                    if (isReduce) "Combine the per-section notes into one concise final summary."
                    else "Summarize this document concisely."
                }
                "$instruction\nRules: return plain text only; do not invent facts.\n\n$sourceLabel\n$truncated"
            }
        }
        if (!isActive()) throw CancellationException("task cancelled")
        val gen = QwenRuntime.generate(
            prompt = prompt,
            systemPrompt = "You are a precise on-device document assistant. Use only the provided text.",
            maxTokens = maxTokens,
            temperature = 0.2f,
            topP = 0.9f,
        )
        if (!gen.ok) throw IllegalStateException("Qwen generation failed: ${gen.error}")
        val cleaned = cleanQwenText(gen.text)
        if (cleaned.isBlank()) throw IllegalStateException("Qwen returned empty output")
        val analysis = JSONObject()
        if (mode == "fields") {
            val obj = parseFieldsJson(cleaned, schema)
            analysis.put("text", cleaned.take(4000)).put("json", obj)
        } else {
            analysis.put("text", cleaned.take(4000))
        }
        return QwenOutcome(
            analysis = analysis,
            llmMs = gen.promptMs + gen.genMs,
            promptTokens = gen.promptTokens,
            generatedTokens = gen.generatedTokens,
            tokensPerSec = gen.tokensPerSec,
        )
    }

    private fun buildReduceContext(input: JSONObject): String {
        val results = input.optJSONArray("results") ?: JSONArray()
        val parts = ArrayList<String>()
        for (i in 0 until results.length()) {
            val row = results.optJSONObject(i) ?: continue
            val res = row.optJSONObject("result") ?: continue
            val analysis = res.optJSONObject("analysis")
            val sb = StringBuilder()
            val txt = analysis?.optString("text", "").orEmpty().trim()
            if (txt.isNotEmpty()) sb.append(txt)
            val json = analysis?.optJSONObject("json")
            if (json != null) {
                if (sb.isNotEmpty()) sb.append("\n")
                sb.append(json.toString())
            }
            if (sb.isEmpty()) {
                val pages = res.optJSONArray("pages")
                if (pages != null) {
                    val pageTexts = ArrayList<String>()
                    for (j in 0 until pages.length()) {
                        val t = pages.optJSONObject(j)?.optString("text", "").orEmpty().trim()
                        if (t.isNotEmpty()) pageTexts.add(t)
                    }
                    sb.append(pageTexts.joinToString("\n"))
                }
            }
            if (sb.isNotEmpty()) parts.add(sb.toString())
            if (parts.joinToString("\n").length > MAX_REDUCE_CHARS * 2) break
        }
        return parts.joinToString("\n").take(MAX_REDUCE_CHARS)
    }

    private fun parseFieldsJson(raw: String, schema: JSONObject?): JSONObject {
        var text = raw.trim()
        text = text.replace(Regex("(?s)^```(?:json)?\\s*"), "").replace(Regex("(?s)\\s*```$"), "").trim()
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) throw IllegalStateException("Qwen did not return a JSON object: ${text.take(120)}")
        val obj = try {
            JSONObject(text.substring(start, end + 1))
        } catch (e: Exception) {
            throw IllegalStateException("Qwen returned invalid JSON: ${e.message}")
        }
        val required = schema?.optJSONArray("required")
        if (required != null) {
            val missing = ArrayList<String>()
            for (i in 0 until required.length()) {
                val key = required.optString(i, "")
                if (key.isNotEmpty() && !obj.has(key)) missing.add(key)
            }
            if (missing.isNotEmpty()) {
                throw IllegalStateException("Qwen JSON missing required fields: ${missing.joinToString(",")}")
            }
        }
        return obj
    }

    private fun cleanQwenText(raw: String): String =
        raw.replace(Regex("(?s)<think>.*?</think>\\s*"), "").trim()

    private fun canonicalPagesHash(texts: List<String>): String =
        MatMulI32.sha256Hex(texts.joinToString("\n\u000C\n").toByteArray(StandardCharsets.UTF_8))

    private fun runLegacy(task: RemoteTask): TaskExecution {
        val input = decode(task.inputB64)
        val payload = decode(task.payloadB64)
        val out = LegacyXor.compute(input, payload)
        return TaskExecution(
            dataB64 = Base64.encodeToString(out, Base64.NO_WRAP),
            resultSha256 = MatMulI32.sha256Hex(out),
            jobKind = JobKind.LEGACY_XOR,
            kind = "LEGACY",
            latencyMs = 0.0,
            detail = "xor ${input.size}B input / ${payload.size}B payload",
        )
    }

    private data class Expected(val index: Int?, val label: String?)

    private fun parseExpected(json: JSONObject, runner: InferenceRunner): Expected {
        if (!json.has("expected_top1") || json.isNull("expected_top1")) {
            return Expected(null, null)
        }
        return when (val value = json.get("expected_top1")) {
            is Number -> Expected(value.toInt(), null)
            is String -> {
                val trimmed = value.trim()
                val numeric = trimmed.toIntOrNull()
                if (numeric != null) {
                    Expected(numeric, null)
                } else {
                    Expected(runner.labelIndex(trimmed), trimmed)
                }
            }
            else -> Expected(null, null)
        }
    }

    private fun resolveJson(task: RemoteTask): JSONObject? {
        for (b64 in listOf(task.payloadB64, task.inputB64)) {
            val bytes = decode(b64)
            if (bytes.isEmpty()) continue
            try {
                val text = String(bytes, StandardCharsets.UTF_8).trim().trimStart('\uFEFF')
                if (text.startsWith("{")) return JSONObject(text)
            } catch (_: Exception) {
                // Not JSON; try the next field.
            }
        }
        return null
    }

    private fun requiredInt(json: JSONObject, key: String): Int? {
        if (!json.has(key)) return null
        return json.optInt(key, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }
    }

    private fun missing(json: JSONObject, key: String): TaskExecution =
        TaskExecution.error(
            JobKind.MATMUL_I32,
            "MATMUL_I32 payload missing '$key' (keys: ${json.keys().asSequence().toList()})",
        )

    private fun decode(b64: String): ByteArray = try {
        if (b64.isBlank()) ByteArray(0) else Base64.decode(b64, Base64.DEFAULT)
    } catch (_: Exception) {
        ByteArray(0)
    }
}
