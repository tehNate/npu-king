package com.batchdaddy.net

import com.batchdaddy.DEFAULT_SERVER
import com.batchdaddy.FALLBACK_SERVER
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class ApiException(val status: Int, message: String) : IOException(message)

data class NpuSpec(
    val chipset: String,
    val vendor: String,
    val driver: String,
    val apiLevel: String,
    val computeUnits: Float,
    val maxMemoryMB: Float,
    val supportedOps: List<String>,
)

data class RegisterResult(val workerId: String, val apiToken: String, val assetId: String?)

data class RemoteTask(
    val jobId: String,
    val taskId: String,
    val payloadB64: String,
    val inputB64: String,
    val timeoutS: Int,
    /** Optional hint from the tracker ("MATMUL_I32", "INFERENCE", "CUSTOM"). */
    val jobType: String = "",
)

data class WorkerStats(val pendingBatch: Double, val uptimeSeconds: Double, val online: Boolean)

/** Raw HTTP result for chat / plan / project endpoints (never throws on HTTP errors). */
data class RawResponse(val status: Int, val body: JSONObject) {
    val ok: Boolean get() = status in 200..299
}

/**
 * Acknowledgement for `POST /api/worker/result`.
 *
 * The live tracker verifies MATMUL_I32 against the payload's dimensions/seed and
 * returns `verified` + `verification_error`; old trackers omit those fields, so
 * [verified] is nullable (absent = not reported, not "false").
 */
data class ResultAck(
    val received: Boolean,
    val jobComplete: Boolean,
    val verified: Boolean?,
    val resultSha256: String,
    val verificationError: String,
    val raw: JSONObject? = null,
)

/**
 * REST client for the BatchDaddy tracker (batch.coco.cc, with a network-level
 * fallback to batch.cocoio.cc for existing deployments).
 * Shared OkHttp client so creating a client per screen is cheap.
 */
class BatchApi(baseUrl: String) {
    private val root = baseUrl.trim().trimEnd('/')
    private val fallbackRoot: String? = when (root) {
        DEFAULT_SERVER -> FALLBACK_SERVER
        else -> null
    }

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val client: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .build()
        }
    }

    private fun postAt(base: String, path: String, body: JSONObject): JSONObject {
        val req = Request.Builder()
            .url(base + path)
            .post(body.toString().toRequestBody(JSON))
            .build()
        client.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val detail = try {
                    JSONObject(text).optString("detail", text)
                } catch (_: Exception) {
                    text
                }
                throw ApiException(resp.code, "HTTP ${resp.code}: ${detail.take(300)}")
            }
            return if (text.isBlank()) JSONObject() else JSONObject(text)
        }
    }

    private fun post(path: String, body: JSONObject): JSONObject {
        return try {
            postAt(root, path, body)
        } catch (e: IOException) {
            if (fallbackRoot != null && e !is ApiException) postAt(fallbackRoot, path, body) else throw e
        }
    }

    private fun getAt(base: String, path: String): JSONObject {
        val req = Request.Builder().url(base + path).get().build()
        client.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val detail = try {
                    JSONObject(text).optString("detail", text)
                } catch (_: Exception) {
                    text
                }
                throw ApiException(resp.code, "HTTP ${resp.code}: ${detail.take(300)}")
            }
            return if (text.isBlank()) JSONObject() else JSONObject(text)
        }
    }

    private fun get(path: String): JSONObject {
        return try {
            getAt(root, path)
        } catch (e: IOException) {
            if (fallbackRoot != null && e !is ApiException) getAt(fallbackRoot, path) else throw e
        }
    }

    fun register(
        deviceId: String,
        deviceSecret: String,
        deviceName: String,
        npu: NpuSpec,
        batteryPct: Float,
        charging: Boolean,
        androidVersion: String,
        payoutAddress: String,
        capabilities: List<String> = emptyList(),
        appVersion: String = "",
        models: Map<String, Boolean> = emptyMap(),
        accountToken: String = "",
    ): RegisterResult {
        val npuJson = JSONObject()
            .put("chipset", npu.chipset)
            .put("vendor", npu.vendor)
            .put("driver", npu.driver)
            .put("api_level", npu.apiLevel)
            .put("compute_units", npu.computeUnits.toDouble())
            .put("max_memory_mb", npu.maxMemoryMB.toDouble())
            .put("supported_ops", org.json.JSONArray(npu.supportedOps))
        val body = JSONObject()
            .put("device_id", deviceId)
            .put("device_secret", deviceSecret)
            .put("device_name", deviceName)
            .put("npu", npuJson)
            .put("battery_pct", batteryPct.toDouble())
            .put("charging", charging)
            .put("android_version", androidVersion)
            .put("payout_address", payoutAddress)
            .put("capabilities", org.json.JSONArray(capabilities))
            .put("app_version", appVersion)
            .put("models", JSONObject(models as Map<*, *>))
        if (accountToken.isNotBlank()) body.put("account_token", accountToken)
        val out = post("/api/worker/register", body)
        return RegisterResult(
            workerId = out.optString("worker_id"),
            apiToken = out.optString("api_token"),
            assetId = out.optString("asset_id").ifBlank { null },
        )
    }

    /** Quick connectivity check used by the Connect screen. */
    fun health(): JSONObject = get("/api/health")

    /** Stream a GET path to a local file (used by ModelDock downloads). */
    fun downloadFile(path: String, dest: java.io.File, headers: Map<String, String> = emptyMap()): Long {
        fun once(base: String): Long {
            val builder = Request.Builder().url(base + path)
            for ((k, v) in headers) builder.header(k, v)
            client.newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val detail = resp.body?.string().orEmpty().take(300)
                    throw ApiException(resp.code, "HTTP ${resp.code}: $detail")
                }
                dest.parentFile?.mkdirs()
                val tmp = java.io.File(dest.parentFile, dest.name + ".part")
                resp.body!!.byteStream().use { input ->
                    tmp.outputStream().use { output -> input.copyTo(output) }
                }
                if (dest.exists()) dest.delete()
                if (!tmp.renameTo(dest)) {
                    tmp.copyTo(dest, overwrite = true)
                    tmp.delete()
                }
                return dest.length()
            }
        }
        return try {
            once(root)
        } catch (e: IOException) {
            if (fallbackRoot != null && e !is ApiException) once(fallbackRoot) else throw e
        }
    }

    /**
     * Generic REST call returning status + JSON body without throwing on HTTP errors.
     * Used by ChatPanel for /api/chat, /api/plans, /api/projects and /api/credits endpoints.
     */
    fun rawRequest(
        method: String,
        path: String,
        body: JSONObject? = null,
        headers: Map<String, String> = emptyMap(),
    ): RawResponse {
        fun once(base: String): RawResponse {
            val builder = Request.Builder().url(base + path)
            for ((k, v) in headers) builder.header(k, v)
            when (method.uppercase()) {
                "POST" -> builder.post((body ?: JSONObject()).toString().toRequestBody(JSON))
                "PUT" -> builder.put((body ?: JSONObject()).toString().toRequestBody(JSON))
                "DELETE" -> builder.delete()
                else -> builder.get()
            }
            client.newCall(builder.build()).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val obj = try {
                    if (text.isBlank()) JSONObject() else JSONObject(text)
                } catch (_: Exception) {
                    JSONObject().put("raw", text)
                }
                return RawResponse(resp.code, obj)
            }
        }
        return try {
            once(root)
        } catch (e: IOException) {
            if (fallbackRoot != null && e !is ApiException) once(fallbackRoot) else throw e
        }
    }

    /**
     * Opt this worker into a company pool. The tracker verifies the worker
     * token and the SS58 payout address before accepting the membership.
     */
    fun joinCompany(slug: String, workerId: String, token: String, payoutAddress: String) {
        val safeSlug = slug.trim().lowercase()
        if (safeSlug.isBlank()) return
        val body = JSONObject()
            .put("worker_id", workerId)
            .put("token", token)
            .put("payout_address", payoutAddress)
        post("/api/companies/$safeSlug/join", body)
    }

    fun heartbeat(
        workerId: String,
        token: String,
        batteryPct: Float,
        charging: Boolean,
        status: String,
        capabilities: List<String> = emptyList(),
        appVersion: String = "",
        models: Map<String, Boolean> = emptyMap(),
        accountToken: String = "",
    ) {
        val body = JSONObject()
            .put("worker_id", workerId)
            .put("token", token)
            .put("battery_pct", batteryPct.toDouble())
            .put("charging", charging)
            .put("cpu_load", 0.0)
            .put("npu_load", 0.0)
            .put("memory_used_mb", 0)
            .put("status", status)
            .put("capabilities", org.json.JSONArray(capabilities))
            .put("app_version", appVersion)
            .put("models", JSONObject(models as Map<*, *>))
        if (accountToken.isNotBlank()) body.put("account_token", accountToken)
        post("/api/worker/heartbeat", body)
    }

    /**
     * Fetch the private input for an assigned document task.
     * Returns raw bytes for map tasks (PDF/image) or a JSON chunk-results
     * document for reduce tasks. Follows a tracker 302 redirect to R2 when
     * configured, and retries the secondary host on network failure.
     */
    fun taskInput(taskId: String, workerId: String, token: String): ByteArray {
        val path = "/api/worker/task-input/" + taskId
        val downloadClient = client.newBuilder()
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
        fun fetch(base: String): ByteArray {
            val req = Request.Builder()
                .url(base + path)
                .header("X-Worker-Id", workerId)
                .header("X-Worker-Token", token)
                .get()
                .build()
            downloadClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val text = resp.body?.string().orEmpty()
                    val detail = try {
                        JSONObject(text).optString("detail", text)
                    } catch (_: Exception) {
                        text
                    }
                    throw ApiException(resp.code, "HTTP ${resp.code}: ${detail.take(300)}")
                }
                return resp.body?.bytes() ?: ByteArray(0)
            }
        }
        return try {
            fetch(root)
        } catch (e: IOException) {
            if (fallbackRoot != null && e !is ApiException) fetch(fallbackRoot) else throw e
        }
    }

    fun nextTask(workerId: String, token: String): RemoteTask? {
        val body = JSONObject()
            .put("worker_id", workerId)
            .put("token", token)
            .put("max_tasks", 1)
        val out = post("/api/worker/next-task", body)
        val task = out.optJSONObject("task") ?: out
        val taskId = task.optString("task_id")
        if (taskId.isBlank()) return null
        return RemoteTask(
            jobId = task.optString("job_id"),
            taskId = taskId,
            payloadB64 = task.optString("payload_b64"),
            inputB64 = task.optString("input_b64"),
            timeoutS = task.optInt("timeout_s", 300),
            jobType = task.optString("job_type").ifBlank { task.optString("type") },
        )
    }

    fun result(
        workerId: String,
        token: String,
        jobId: String,
        taskId: String,
        dataB64: String,
        computeTimeMs: Double,
        error: String = "",
    ): ResultAck {
        val body = JSONObject()
            .put("worker_id", workerId)
            .put("token", token)
            .put("job_id", jobId)
            .put("task_id", taskId)
            .put("data_b64", dataB64)
            .put("compute_time_ms", computeTimeMs)
            .put("error", error)
        val out = post("/api/worker/result", body)
        // Treat explicit JSON null as absent. org.json's optString would turn
        // JSONObject.NULL into the literal string "null" and a null `verified`
        // into false, which would falsely mark an unverified job as rejected.
        val verified = when (val flag = out.opt("verified")) {
            is Boolean -> flag
            is Number -> flag.toInt() != 0
            else -> null
        }
        return ResultAck(
            received = out.optBoolean("received", false),
            jobComplete = out.optBoolean("job_complete", false),
            verified = verified,
            resultSha256 = out.optString("result_sha256").takeUnless { it == "null" }.orEmpty(),
            verificationError = out.optString("verification_error").takeUnless { it == "null" }.orEmpty(),
            raw = out,
        )
    }

    fun worker(workerId: String): WorkerStats {
        val out = get("/api/workers/" + workerId)
        return WorkerStats(
            pendingBatch = out.optDouble("pending_batch", 0.0),
            uptimeSeconds = out.optDouble("uptime_seconds", 0.0),
            online = out.optBoolean("online", false),
        )
    }
}
