package com.batchdaddy.inference

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.nnapi.NnApiDelegate
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min
import kotlin.math.roundToInt

/** Device identity for inference reports. Never contains a stable hardware ID. */
data class InferenceDevice(
    val deviceManufacturer: String,
    val deviceModel: String,
    val socManufacturer: String,
    val socModel: String,
    val hardware: String,
    val board: String,
    val androidVersion: String,
    val apiLevel: Int,
    val socSource: String,
) {
    fun json(): JSONObject = JSONObject()
        .put("device_manufacturer", deviceManufacturer)
        .put("device_model", deviceModel)
        .put("soc_manufacturer", socManufacturer)
        .put("soc_model", socModel)
        .put("hardware", hardware)
        .put("board", board)
        .put("android_version", androidVersion)
        .put("android_api", apiLevel)
        .put("soc_source", socSource)

    companion object {
        fun detect(): InferenceDevice {
            val api = Build.VERSION.SDK_INT
            // Keep the SDK check directly around the field access: lint and the
            // Android verifier both need to see the guard.
            val socManufacturer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Build.SOC_MANUFACTURER.orEmpty()
            } else {
                ""
            }
            val socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Build.SOC_MODEL.orEmpty()
            } else {
                ""
            }
            val hasSocFields = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
            val hardware = Build.HARDWARE.orEmpty()
            val board = Build.BOARD.orEmpty()
            return InferenceDevice(
                deviceManufacturer = Build.MANUFACTURER.orEmpty(),
                deviceModel = Build.MODEL.orEmpty(),
                socManufacturer = socManufacturer.ifBlank { inferVendor(hardware, board) },
                socModel = socModel.ifBlank { hardware.ifBlank { board } },
                hardware = hardware,
                board = board,
                androidVersion = Build.VERSION.RELEASE.orEmpty(),
                apiLevel = api,
                socSource = if (hasSocFields && socManufacturer.isNotBlank() && socModel.isNotBlank()) {
                    "Build.SOC_MANUFACTURER/SOC_MODEL"
                } else {
                    "Build.HARDWARE/BOARD fallback"
                },
            )
        }

        /** Best-effort vendor label for pre-API-31 devices. */
        fun inferVendor(hardware: String, board: String): String {
            val s = "$hardware $board".lowercase()
            return when {
                s.contains("qcom") || s.contains("snapdragon") || s.contains("sm8") ||
                    s.contains("sm7") || s.contains("sm6") -> "Qualcomm"
                s.contains("mt") || s.contains("mediatek") || s.contains("dimensity") -> "MediaTek"
                s.contains("exynos") || s.contains("s5e") || s.contains("universal") -> "Samsung"
                s.contains("tensor") || s.contains("gs1") || s.contains("gs2") -> "Google"
                s.contains("kirin") || s.contains("hi3") -> "HiSilicon"
                s.contains("rk") || s.contains("rockchip") -> "Rockchip"
                else -> "unknown"
            }
        }
    }
}

data class Prediction(val index: Int, val label: String, val score: Int) {
    fun json(): JSONObject = JSONObject()
        .put("index", index)
        .put("label", label)
        .put("score", score)
}

data class InferenceResult(
    val modelAsset: String,
    val imageAsset: String,
    val delegate: String,
    val nnapiAvailable: Boolean,
    val nnapiAttempted: Boolean,
    val nnapiUsed: Boolean,
    val nnapiErrno: Int,
    val fallbackReason: String,
    val initMs: Double,
    val latencyMs: Double,
    val runMs: List<Double>,
    val top1: Prediction?,
    val top5: List<Prediction>,
    val expectedTop1: Int?,
    val expectedLabel: String?,
    val match: Boolean?,
    val threads: Int,
    val device: InferenceDevice,
) {
    /** Human-readable report used by the standalone TFLite test card. */
    fun summary(): String {
        val t1 = top1
        val head = if (t1 == null) {
            "top1: none"
        } else {
            "top1: #${t1.index} ${t1.label} (${t1.score}/255)"
        }
        val exp = when {
            expectedTop1 == null -> "expected: n/a"
            match == true -> "expected: #$expectedTop1 ${expectedLabel.orEmpty()} -> MATCH"
            else -> "expected: #$expectedTop1 ${expectedLabel.orEmpty()} -> MISMATCH"
        }
        val npu = when {
            delegate == "nnapi" && nnapiUsed -> "delegate: nnapi (NNAPI path; not a claim of NPU use)"
            delegate == "cpu" && nnapiAttempted -> "delegate: cpu (NNAPI failed/fallback)"
            else -> "delegate: cpu"
        }
        return buildString {
            append("${head}\n")
            append("$exp\n")
            append("$npu\n")
            append("latency: ${"%.1f".format(latencyMs)} ms · init ${"%.1f".format(initMs)} ms\n")
            append("nnapi_available=$nnapiAvailable · errno=$nnapiErrno")
            if (fallbackReason.isNotBlank()) append(" · ${fallbackReason.take(120)}")
            append("\n")
            append("soc: ${device.socManufacturer} ${device.socModel} · hw ${device.hardware} · Android ${device.androidVersion} (API ${device.apiLevel})")
        }
    }

    fun json(): JSONObject {
        val obj = JSONObject()
            .put("type", "INFERENCE")
            .put("model", modelAsset)
            .put("image", imageAsset)
            .put("delegate", delegate)
            .put("nnapi_available", nnapiAvailable)
            .put("nnapi_attempted", nnapiAttempted)
            .put("nnapi_used", nnapiUsed)
            .put("nnapi_errno", nnapiErrno)
            .put("nnapi_cpu_fallback_disabled", Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            .put("fallback_reason", fallbackReason)
            // NNAPI is a delegate path, not proof that an NPU executed the model.
            .put("npu_claimed", false)
            .put("latency_ms", latencyMs)
            .put("init_ms", initMs)
            .put("threads", threads)
            .put("top1", top1?.index ?: -1)
            .put("top1_label", top1?.label.orEmpty())
            .put("top1_score", top1?.score ?: 0)
            .put("top5", JSONArray().apply { top5.forEach { put(it.json()) } })
            .put("expected_top1", expectedTop1 ?: JSONObject.NULL)
            .put("expected_label", expectedLabel ?: JSONObject.NULL)
            .put("match", match ?: JSONObject.NULL)
        val dev = device.json()
        dev.keys().forEach { key -> obj.put(key, dev.get(key)) }
        return obj
    }
}

data class InferenceComparison(
    val nnapi: InferenceResult?,
    val cpu: InferenceResult,
    val nnapiError: String,
)

/**
 * Runs the bundled MobileNetV1 0.25 224 quantized model through TFLite.
 *
 * NNAPI policy:
 *  - API 27+ and a constructible [NnApiDelegate]: attempt NNAPI first.
 *  - API 29+: `setUseNnapiCpu(false)` prevents NNAPI's reference CPU device
 *    from being the selected backend. Unsupported ops still run on TFLite CPU.
 *  - Any NNAPI exception, `delegate.hasErrors()`, or missing model input shape
 *    falls back to a fresh CPU interpreter and reports `delegate=cpu`.
 *
 * `delegate=nnapi` means "went through Android NNAPI", not "ran on the NPU".
 * The worker never reports `npu_used=true`; NNAPI does not expose which
 * accelerator partition ran a node.
 */
class InferenceRunner(private val context: Context) {

    companion object {
        const val DEFAULT_MODEL = "mobilenet_v1_0.25_224_quant.tflite"
        const val DEFAULT_IMAGE = "test_image.jpg"
        const val LABELS = "imagenet_labels.txt"
        const val INPUT_SIZE = 224
        const val OUTPUT_CLASSES = 1001
        private const val TAG = "NpuKingInference"

        /** Fixed expected result for the bundled test image + labels. */
        const val EXPECTED_TOP1 = 934 // cheeseburger
        const val EXPECTED_LABEL = "cheeseburger"

        fun defaultThreads(): Int =
            Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
    }

    private val labels: List<String> by lazy { loadLabels() }

    fun nnapiAvailable(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 && nnapiClassPresent()

    /** Resolve the limited set of bundled model aliases; reject arbitrary paths. */
    fun resolveModel(alias: String): String {
        val key = alias.trim().lowercase()
        return when (key) {
            "", "default", "mobilenet", "mobilenet_v1", "mobilenetv1",
            "mobilenet_v1_0.25_224_quant", "mobilenet_v1_0.25_224_quant.tflite" -> DEFAULT_MODEL
            else -> throw IllegalArgumentException(
                "Unsupported model '$alias'. This build bundles only $DEFAULT_MODEL."
            )
        }
    }

    fun resolveImage(alias: String): String {
        val key = alias.trim().lowercase()
        return when (key) {
            "", "default", "test", "test_image", "test_image.jpg", "burger", "burger.jpg" -> DEFAULT_IMAGE
            else -> throw IllegalArgumentException(
                "Unsupported image '$alias'. This build bundles only $DEFAULT_IMAGE."
            )
        }
    }

    /** Label index by English ImageNet name, case-insensitive. */
    fun labelIndex(label: String): Int? {
        val needle = label.trim().lowercase()
        if (needle.isBlank()) return null
        return labels.indexOfFirst { it.lowercase() == needle }.takeIf { it >= 0 }
    }

    fun labelName(index: Int): String? = labels.getOrNull(index)

    /**
     * Run the model. [warmupRuns] are excluded from latency; [runs] timed runs
     * are reported individually and `latency_ms` is the best one.
     */
    fun run(
        modelAlias: String = DEFAULT_MODEL,
        imageAlias: String = DEFAULT_IMAGE,
        expectedTop1: Int? = null,
        expectedLabel: String? = null,
        preferNnapi: Boolean = true,
        threads: Int = defaultThreads(),
        warmupRuns: Int = 0,
        runs: Int = 1,
    ): InferenceResult {
        val modelAsset = resolveModel(modelAlias)
        val imageAsset = resolveImage(imageAlias)
        val expected = expectedTop1
            ?: expectedLabel?.let { labelIndex(it) }
        val input = loadInput(imageAsset)
        val device = InferenceDevice.detect()
        val canNnapi = preferNnapi && nnapiAvailable()

        val initStart = System.nanoTime()
        val primary = runAttempt(
            modelAsset = modelAsset,
            imageAsset = imageAsset,
            input = input,
            device = device,
            useNnapi = canNnapi,
            threads = threads.coerceIn(1, 8),
            warmupRuns = warmupRuns,
            runs = runs.coerceAtLeast(1),
            expectedTop1 = expected,
            expectedLabel = expected?.let { labelName(it) } ?: expectedLabel,
            nnapiAvailable = nnapiAvailable(),
        )
        val initMs = (System.nanoTime() - initStart) / 1_000_000.0
        return primary.copy(initMs = initMs)
    }

    /** CPU baseline first, then an NNAPI attempt for an apples-to-apples report. */
    fun compare(
        modelAlias: String = DEFAULT_MODEL,
        imageAlias: String = DEFAULT_IMAGE,
        expectedTop1: Int? = EXPECTED_TOP1,
        expectedLabel: String? = EXPECTED_LABEL,
        threads: Int = defaultThreads(),
        warmupRuns: Int = 1,
        runs: Int = 2,
    ): InferenceComparison {
        val cpu = run(
            modelAlias = modelAlias,
            imageAlias = imageAlias,
            expectedTop1 = expectedTop1,
            expectedLabel = expectedLabel,
            preferNnapi = false,
            threads = threads,
            warmupRuns = warmupRuns,
            runs = runs,
        )
        var nnapi: InferenceResult? = null
        var error = ""
        if (nnapiAvailable()) {
            try {
                nnapi = run(
                    modelAlias = modelAlias,
                    imageAlias = imageAlias,
                    expectedTop1 = expectedTop1,
                    expectedLabel = expectedLabel,
                    preferNnapi = true,
                    threads = threads,
                    warmupRuns = warmupRuns,
                    runs = runs,
                )
            } catch (t: Throwable) {
                error = t.message ?: t.javaClass.simpleName
                Log.w(TAG, "NNAPI comparison failed", t)
            }
        }
        return InferenceComparison(nnapi = nnapi, cpu = cpu, nnapiError = error)
    }

    private fun runAttempt(
        modelAsset: String,
        imageAsset: String,
        input: ByteArray,
        device: InferenceDevice,
        useNnapi: Boolean,
        threads: Int,
        warmupRuns: Int,
        runs: Int,
        expectedTop1: Int?,
        expectedLabel: String?,
        nnapiAvailable: Boolean,
    ): InferenceResult {
        var delegate: NnApiDelegate? = null
        var interpreter: Interpreter? = null
        var attached = false
        try {
            if (useNnapi) {
                delegate = createNnapiDelegate()
                attached = delegate != null
            }
            val options = Interpreter.Options().setNumThreads(threads)
            if (delegate != null) options.addDelegate(delegate)
            interpreter = Interpreter(loadModelBuffer(modelAsset), options)
            interpreter.allocateTensors()

            val inputTensor = interpreter.getInputTensor(0)
            val inputShape = inputTensor.shape()
            if (inputShape.size != 4 || inputShape[1] != INPUT_SIZE ||
                inputShape[2] != INPUT_SIZE || inputShape[3] != 3
            ) {
                throw IllegalStateException("Unexpected model input shape ${inputShape.contentToString()}")
            }

            val output = ByteArray(OUTPUT_CLASSES)
            repeat(warmupRuns) { interpreter.run(input, output) }

            val samples = ArrayList<Double>(runs)
            repeat(runs) {
                val start = System.nanoTime()
                interpreter.run(input, output)
                samples += (System.nanoTime() - start) / 1_000_000.0
            }

            // A delegate can report configuration/delegation errors after run.
            // Treat that as a real fallback rather than claiming NNAPI.
            if (attached && delegate != null && delegate.hasErrors()) {
                val errno = delegate.getNnapiErrno()
                throw NnapiFailed("NNAPI delegate error (errno=$errno)")
            }

            val ranked = topK(output, 5)
            val top1 = ranked.firstOrNull()
            val match = if (expectedTop1 == null || top1 == null) null else top1.index == expectedTop1
            return InferenceResult(
                modelAsset = modelAsset,
                imageAsset = imageAsset,
                delegate = if (attached) "nnapi" else "cpu",
                nnapiAvailable = nnapiAvailable,
                nnapiAttempted = useNnapi,
                nnapiUsed = attached,
                nnapiErrno = delegate?.getNnapiErrno() ?: 0,
                fallbackReason = if (useNnapi && !attached) {
                    "NNAPI delegate could not be created; used TFLite CPU"
                } else {
                    ""
                },
                initMs = 0.0,
                latencyMs = samples.minOrNull() ?: 0.0,
                runMs = samples,
                top1 = top1,
                top5 = ranked,
                expectedTop1 = expectedTop1,
                expectedLabel = expectedLabel,
                match = match,
                threads = threads,
                device = device,
            )
        } catch (t: Throwable) {
            if (attached) {
                val reason = (t.message ?: t.javaClass.simpleName).take(240)
                Log.w(TAG, "NNAPI attempt failed, falling back to CPU: $reason")
                return runAttempt(
                    modelAsset = modelAsset,
                    imageAsset = imageAsset,
                    input = input,
                    device = device,
                    useNnapi = false,
                    threads = threads,
                    warmupRuns = warmupRuns,
                    runs = runs,
                    expectedTop1 = expectedTop1,
                    expectedLabel = expectedLabel,
                    nnapiAvailable = nnapiAvailable,
                ).copy(
                    nnapiAttempted = true,
                    nnapiUsed = false,
                    fallbackReason = "NNAPI failed: $reason",
                )
            }
            throw t
        } finally {
            try {
                interpreter?.close()
            } catch (_: Throwable) {
            }
            try {
                delegate?.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun createNnapiDelegate(): NnApiDelegate? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) return null
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val opts = NnApiDelegate.Options()
                    .setUseNnapiCpu(false)
                    .setExecutionPreference(NnApiDelegate.Options.EXECUTION_PREFERENCE_SUSTAINED_SPEED)
                    .setAllowFp16(true)
                NnApiDelegate(opts)
            } else {
                NnApiDelegate()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "NnApiDelegate unavailable: ${t.message}")
            null
        }
    }

    private fun nnapiClassPresent(): Boolean = try {
        Class.forName("org.tensorflow.lite.nnapi.NnApiDelegate")
        true
    } catch (_: Throwable) {
        false
    }

    private fun loadModelBuffer(asset: String): ByteBuffer {
        val bytes = context.assets.open(asset).use { it.readBytes() }
        return ByteBuffer.allocateDirect(bytes.size)
            .order(ByteOrder.nativeOrder())
            .apply {
                put(bytes)
                rewind()
            }
    }

    private fun loadInput(asset: String): ByteArray {
        val source = context.assets.open(asset).use { BitmapFactory.decodeStream(it) }
            ?: throw IllegalStateException("Cannot decode $asset")
        val square = centerCrop(source)
        val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)
        square.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
        val out = ByteArray(INPUT_SIZE * INPUT_SIZE * 3)
        var o = 0
        for (pixel in pixels) {
            out[o++] = ((pixel shr 16) and 0xff).toByte()
            out[o++] = ((pixel shr 8) and 0xff).toByte()
            out[o++] = (pixel and 0xff).toByte()
        }
        if (square !== source) square.recycle()
        source.recycle()
        return out
    }

    /** Scale shortest side to 224, then center crop; matches PIL reference preprocessing. */
    private fun centerCrop(source: Bitmap): Bitmap {
        val shortSide = min(source.width, source.height)
        if (shortSide <= 0) throw IllegalStateException("Empty bitmap")
        val scale = INPUT_SIZE.toFloat() / shortSide
        val targetW = (source.width * scale).roundToInt().coerceAtLeast(INPUT_SIZE)
        val targetH = (source.height * scale).roundToInt().coerceAtLeast(INPUT_SIZE)
        val scaled = Bitmap.createScaledBitmap(source, targetW, targetH, true)
        val x = (targetW - INPUT_SIZE) / 2
        val y = (targetH - INPUT_SIZE) / 2
        val cropped = Bitmap.createBitmap(scaled, x, y, INPUT_SIZE, INPUT_SIZE)
        if (scaled !== source && scaled !== cropped) scaled.recycle()
        return cropped
    }

    private fun topK(scores: ByteArray, k: Int): List<Prediction> {
        val n = scores.size
        val order = (0 until n).sortedByDescending { scores[it].toInt() and 0xff }
        return order.take(k).map { index ->
            Prediction(
                index = index,
                label = labels.getOrNull(index) ?: "class $index",
                score = scores[index].toInt() and 0xff,
            )
        }
    }

    private fun loadLabels(): List<String> {
        return context.assets.open(LABELS).use { stream ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8 * 1024)
            while (true) {
                val read = stream.read(buf)
                if (read <= 0) break
                out.write(buf, 0, read)
            }
            out.toString("UTF-8")
                .lineSequence()
                .map { it.trimEnd('\r') }
                .filter { it.isNotBlank() }
                .toList()
        }
    }

    private class NnapiFailed(message: String) : IllegalStateException(message)
}
