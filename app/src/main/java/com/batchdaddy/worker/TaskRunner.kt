package com.batchdaddy.worker

import android.content.Context
import android.util.Base64
import android.util.Log
import com.batchdaddy.compute.LegacyXor
import com.batchdaddy.compute.MatMulI32
import com.batchdaddy.compute.MatMulSpec
import com.batchdaddy.inference.InferenceResult
import com.batchdaddy.inference.InferenceRunner
import com.batchdaddy.net.RemoteTask
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.util.concurrent.CancellationException

enum class JobKind(val wire: String) {
    MATMUL_I32("MATMUL_I32"),
    INFERENCE("INFERENCE"),
    LEGACY_XOR("CUSTOM_BINARY"),
}

data class TaskExecution(
    /** Base64 uploaded as `data_b64`; empty when [error] is set. */
    val dataB64: String,
    /** Hex SHA-256 for history/UI. For MATMUL this is the verifier hash. */
    val resultSha256: String,
    val jobKind: JobKind,
    /** VERIFIED / NNAPI / CPU / LEGACY / ERROR */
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
    }

    fun classify(task: RemoteTask): JobKind {
        val hint = task.jobType.uppercase()
        when {
            hint.contains("INFERENCE") || hint.contains("MODEL") -> return JobKind.INFERENCE
            hint.contains("MATMUL") || hint.contains("TENSOR") -> return JobKind.MATMUL_I32
            hint.contains("CUSTOM") || hint.contains("BINARY") || hint.contains("XOR") ||
                hint.contains("LEGACY") -> return JobKind.LEGACY_XOR
        }
        val json = resolveJson(task) ?: return JobKind.LEGACY_XOR
        return when {
            json.has("model") || json.has("image") || json.has("expected_top1") ->
                JobKind.INFERENCE
            json.has("m") && json.has("n") && json.has("k") -> JobKind.MATMUL_I32
            else -> JobKind.LEGACY_XOR
        }
    }

    /**
     * Synchronous compute; the caller wraps this in `withTimeout` and supplies
     * [isActive] so long matrix work stops when the task deadline expires.
     */
    fun execute(task: RemoteTask, isActive: () -> Boolean): TaskExecution {
        val started = System.nanoTime()
        val kind = classify(task)
        val json = if (kind == JobKind.LEGACY_XOR) null else resolveJson(task)
        val outcome = try {
            when (kind) {
                JobKind.MATMUL_I32 -> runMatMul(json, isActive)
                JobKind.INFERENCE -> runInference(json, isActive)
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
