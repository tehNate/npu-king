package com.batchdaddy.report

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceReportTest {

    private fun sampleInput() = DeviceReportInput(
        appVersion = "0.5.1",
        appVersionCode = 7,
        packageName = "com.batchdaddy",
        device = ReportDevice(
            manufacturer = "samsung",
            model = "SM-A556B",
            device = "a55x",
            hardware = "s5e8845",
            board = "exynos1480",
            socManufacturer = "Samsung",
            socModel = "s5e8845",
            androidVersion = "15",
            apiLevel = 35,
        ),
        npu = ReportNpu(
            chipset = "s5e8845",
            vendor = "samsung",
            driver = "NNAPI (paths: 1)",
            apiLevel = "NNAPI 1",
            computeUnits = 4f,
            maxMemoryMB = 4096f,
            supportedOps = listOf("ADD", "MUL", "CONV_2D"),
            available = true,
        ),
        benchmark = ReportBenchmark(
            size = 256,
            threads = 4,
            warmupRuns = 1,
            runMs = listOf(120.0, 118.0, 119.0),
            bestMs = 118.0,
            medianMs = 119.0,
            gflops = 0.284,
            deviceScore = 28,
            checksum = 123.5,
        ),
        inferenceSummary = "top1: #934 cheeseburger",
        inferenceNnapiJson = """{"delegate":"nnapi","npu_claimed":false}""",
        inferenceCpuJson = """{"delegate":"cpu"}""",
        inferenceError = "",
        worker = ReportWorker(
            mode = "connect",
            serverUrl = "https://batch.cocoio.cc",
            companySlug = "batchdaddy-mainnet",
            workerId = "worker-1",
            running = true,
            state = "ONLINE",
            status = "Ready",
            pendingBatch = 0.5,
            uptimeSeconds = 120.0,
            lastTask = "MATMUL_I32",
            pendingResults = 0,
            payoutAddress = "5GrwvaEF5zXb26Fz9rcQpDWS57CtERHpNehXCPcNoHGKutQY",
        ),
        history = listOf(
            ReportHistory(
                taskId = "task-1",
                jobType = "MATMUL_I32",
                kind = "VERIFIED",
                resultSha256 = "85fcdc39",
                latencyMs = 4.2,
                detail = "tracker verified",
                createdAt = 1_796_000_000_000,
            ),
        ),
    )

    @Test
    fun reportHasStableShapeAndNoSecrets() {
        val report = DeviceReport.build(sampleInput(), generatedAt = 1_796_000_000_000)
        val json = JSONObject(report)

        assertEquals(1, json.getInt("schema"))
        assertEquals("0.5.1", json.getJSONObject("app").getString("version"))
        assertEquals(7, json.getJSONObject("app").getLong("version_code"))
        assertEquals("s5e8845", json.getJSONObject("device").getString("soc_model"))
        assertEquals(false, json.getJSONObject("npu").getBoolean("npu_claimed"))
        assertEquals(28, json.getJSONObject("benchmark").getInt("device_score"))
        assertEquals("nnapi", json.getJSONObject("inference").getJSONObject("nnapi").getString("delegate"))
        assertEquals("connect", json.getJSONObject("worker").getString("mode"))
        assertEquals(1, json.getJSONArray("history").length())
        assertEquals("VERIFIED", json.getJSONArray("history").getJSONObject(0).getString("kind"))
        assertTrue(json.getJSONArray("notes").length() >= 3)

        assertFalse(report.contains("api_token"))
        assertFalse(report.contains("device_secret"))
        assertFalse(report.contains("private_key"))
        assertNotNull(json.getJSONObject("inference").get("cpu"))
    }

    @Test
    fun nullBenchmarkAndInferenceSerializeSafely() {
        val input = sampleInput().copy(
            benchmark = null,
            inferenceSummary = "",
            inferenceNnapiJson = null,
            inferenceCpuJson = null,
        )
        val json = JSONObject(DeviceReport.build(input, generatedAt = 1))
        assertTrue(json.isNull("benchmark"))
        assertTrue(json.getJSONObject("inference").isNull("nnapi"))
        assertTrue(json.getJSONObject("inference").isNull("cpu"))
    }
}
