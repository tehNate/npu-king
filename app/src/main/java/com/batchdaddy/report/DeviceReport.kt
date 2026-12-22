package com.batchdaddy.report

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/**
 * Stable, shareable device report. It intentionally excludes API tokens,
 * device secrets, and any private key material.
 */
data class ReportDevice(
    val manufacturer: String,
    val model: String,
    val device: String,
    val hardware: String,
    val board: String,
    val socManufacturer: String,
    val socModel: String,
    val androidVersion: String,
    val apiLevel: Int,
)

data class ReportNpu(
    val chipset: String,
    val vendor: String,
    val driver: String,
    val apiLevel: String,
    val computeUnits: Float,
    val maxMemoryMB: Float,
    val supportedOps: List<String>,
    val available: Boolean,
)

data class ReportBenchmark(
    val size: Int,
    val threads: Int,
    val warmupRuns: Int,
    val runMs: List<Double>,
    val bestMs: Double,
    val medianMs: Double,
    val gflops: Double,
    val deviceScore: Int,
    val checksum: Double,
)

data class ReportWorker(
    val mode: String,
    val serverUrl: String,
    val companySlug: String,
    val workerId: String,
    val running: Boolean,
    val state: String,
    val status: String,
    val pendingBatch: Double,
    val uptimeSeconds: Double,
    val lastTask: String,
    val pendingResults: Int,
    val payoutAddress: String,
)

data class ReportHistory(
    val taskId: String,
    val jobType: String,
    val kind: String,
    val resultSha256: String,
    val latencyMs: Double,
    val detail: String,
    val createdAt: Long,
)

data class DeviceReportInput(
    val appVersion: String,
    val appVersionCode: Long,
    val packageName: String,
    val device: ReportDevice,
    val npu: ReportNpu,
    val benchmark: ReportBenchmark?,
    val inferenceSummary: String,
    val inferenceNnapiJson: String?,
    val inferenceCpuJson: String?,
    val inferenceError: String,
    val worker: ReportWorker,
    val history: List<ReportHistory>,
    val aiReportJson: String? = null,
)

object DeviceReport {
    const val SCHEMA = 1

    fun build(input: DeviceReportInput, generatedAt: Long = System.currentTimeMillis()): String {
        val root = JSONObject()
            .put("schema", SCHEMA)
            .put("generated_at", Instant.ofEpochMilli(generatedAt).toString())
            .put("generated_at_ms", generatedAt)
            .put("app", JSONObject()
                .put("package", input.packageName)
                .put("version", input.appVersion)
                .put("version_code", input.appVersionCode))
            .put("device", JSONObject()
                .put("manufacturer", input.device.manufacturer)
                .put("model", input.device.model)
                .put("device", input.device.device)
                .put("hardware", input.device.hardware)
                .put("board", input.device.board)
                .put("soc_manufacturer", input.device.socManufacturer)
                .put("soc_model", input.device.socModel)
                .put("android_version", input.device.androidVersion)
                .put("android_api", input.device.apiLevel))
            .put("npu", JSONObject()
                .put("chipset", input.npu.chipset)
                .put("vendor", input.npu.vendor)
                .put("driver", input.npu.driver)
                .put("api_level", input.npu.apiLevel)
                .put("compute_units", finite(input.npu.computeUnits.toDouble()))
                .put("max_memory_mb", finite(input.npu.maxMemoryMB.toDouble()))
                .put("supported_ops", JSONArray(input.npu.supportedOps))
                .put("available", input.npu.available)
                .put("npu_claimed", false))
            .put("benchmark", input.benchmark?.let { benchmarkJson(it) } ?: JSONObject.NULL)
            .put("inference", JSONObject()
                .put("summary", input.inferenceSummary)
                .put("nnapi", parseOrText(input.inferenceNnapiJson))
                .put("cpu", parseOrText(input.inferenceCpuJson))
                .put("error", input.inferenceError)
                .put("npu_claimed", false))
            .put("worker", JSONObject()
                .put("mode", input.worker.mode)
                .put("server_url", input.worker.serverUrl)
                .put("company_slug", input.worker.companySlug)
                .put("worker_id", input.worker.workerId)
                .put("running", input.worker.running)
                .put("state", input.worker.state)
                .put("status", input.worker.status)
                .put("pending_batch", finite(input.worker.pendingBatch))
                .put("uptime_seconds", finite(input.worker.uptimeSeconds))
                .put("last_task", input.worker.lastTask)
                .put("pending_results", input.worker.pendingResults)
                .put("payout_address", input.worker.payoutAddress))
            .put("history", JSONArray().apply {
                input.history.forEach { entry ->
                    put(JSONObject()
                        .put("task_id", entry.taskId)
                        .put("job_type", entry.jobType)
                        .put("kind", entry.kind)
                        .put("sha256", entry.resultSha256)
                        .put("latency_ms", finite(entry.latencyMs))
                        .put("detail", entry.detail)
                        .put("created_at", entry.createdAt))
                }
            })
            .put("ai", parseOrText(input.aiReportJson))
            .put("notes", JSONArray()
                .put("Qwen runs on CPU (llama.cpp); npu_claimed is always false.")
                .put("NNAPI is a delegate path; npu_claimed is always false.")
                .put("delegate=nnapi does not prove an NPU executed the model.")
                .put("The report contains no API tokens, device secrets, or keys."))
        return root.toString(2)
    }

    private fun benchmarkJson(result: ReportBenchmark): JSONObject = JSONObject()
        .put("size", result.size)
        .put("threads", result.threads)
        .put("warmup_runs", result.warmupRuns)
        .put("run_ms", JSONArray(result.runMs.map { finite(it) }))
        .put("best_ms", finite(result.bestMs))
        .put("median_ms", finite(result.medianMs))
        .put("gflops", finite(result.gflops))
        .put("device_score", result.deviceScore)
        .put("checksum", finite(result.checksum))

    private fun finite(value: Double): Double =
        if (value.isFinite()) value else 0.0

    private fun parseOrText(text: String?): Any {
        if (text.isNullOrBlank()) return JSONObject.NULL
        return try {
            JSONObject(text)
        } catch (_: Exception) {
            text
        }
    }
}
