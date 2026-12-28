package com.batchdaddy.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.batchdaddy.DEFAULT_COMPANY_SLUG
import com.batchdaddy.Prefs
import com.batchdaddy.compute.Benchmark
import com.batchdaddy.compute.BenchmarkResult
import com.batchdaddy.inference.InferenceComparison
import com.batchdaddy.inference.InferenceResult
import com.batchdaddy.inference.InferenceRunner
import com.batchdaddy.net.BatchApi
import com.batchdaddy.npu.NpuDetector
import com.batchdaddy.npu.NpuInfo
import com.batchdaddy.report.DeviceReport
import com.batchdaddy.report.DeviceReportInput
import com.batchdaddy.report.ReportBenchmark
import com.batchdaddy.report.ReportDevice
import com.batchdaddy.report.ReportHistory
import com.batchdaddy.report.ReportNpu
import com.batchdaddy.report.ReportWorker
import com.batchdaddy.worker.HistoryEntry
import com.batchdaddy.worker.TaskHistory
import com.batchdaddy.worker.WorkerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class MainActivity : ComponentActivity() {

    private lateinit var prefs: Prefs

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)

        // Debug/test hook for emulator and device-farm automation. A normal
        // launch has no extras and ignores this block.
        intent?.getStringExtra("server_url")?.takeIf { it.isNotBlank() }?.let { prefs.serverUrl = it }
        intent?.getStringExtra("company_slug")?.takeIf { it.isNotBlank() }?.let { prefs.companySlug = it }
        intent?.getStringExtra("payout_address")?.takeIf { it.isNotBlank() }?.let { prefs.payoutAddress = it }
        val autoStart = intent?.getBooleanExtra("autostart", false) == true
        if (autoStart) prefs.mode = "connect"

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        val npuInfo = NpuDetector(this).detect()

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                NpuKingScreen(
                    prefs = prefs,
                    npuInfo = npuInfo,
                    onStart = { startWorker() },
                    onStop = { stopWorker() },
                )
            }
        }
        if (autoStart) startWorker()
    }

    private fun startWorker() {
        val intent = Intent(this, WorkerService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun stopWorker() {
        stopService(Intent(this, WorkerService::class.java))
        prefs.resetStatus()
    }
}

private val Gold = Color(0xFFF5C518)
private val Green = Color(0xFF3FB950)
private val Red = Color(0xFFF85149)
private val Dim = Color(0xFF8B949E)
private val CardBg = Color(0xFF161B22)

@Composable
fun NpuKingScreen(
    prefs: Prefs,
    npuInfo: NpuInfo,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val taskHistory = remember { TaskHistory(context) }

    var mode by remember { mutableStateOf(prefs.mode) }
    var serverUrl by remember { mutableStateOf(prefs.serverUrl) }
    var companySlug by remember { mutableStateOf(prefs.companySlug) }
    var payout by remember { mutableStateOf(prefs.payoutAddress) }
    var running by remember { mutableStateOf(prefs.running) }
    var state by remember { mutableStateOf(prefs.statusState) }
    var status by remember { mutableStateOf(prefs.statusText) }
    var workerId by remember { mutableStateOf(prefs.workerId) }
    var pending by remember { mutableStateOf(prefs.pendingBatch) }
    var uptime by remember { mutableStateOf(prefs.uptimeSeconds) }
    var lastTask by remember { mutableStateOf(prefs.lastTask) }
    var pendingResults by remember { mutableStateOf(prefs.pendingResults) }
    var batteryPolicy by remember { mutableStateOf(prefs.batteryPolicy) }
    var batteryThreshold by remember { mutableStateOf(prefs.batteryThreshold.toFloat()) }
    var history by remember { mutableStateOf<List<HistoryEntry>>(emptyList()) }
    var error by remember { mutableStateOf("") }
    var testResult by remember { mutableStateOf("") }
    var probeInfo by remember { mutableStateOf(npuInfo) }
    var benchmark by remember { mutableStateOf<BenchmarkResult?>(null) }
    var benchmarkRunning by remember { mutableStateOf(false) }
    var benchmarkError by remember { mutableStateOf("") }
    var inferenceReport by remember { mutableStateOf("") }
    var inferenceRunning by remember { mutableStateOf(false) }
    var inferenceComparison by remember { mutableStateOf<InferenceComparison?>(null) }
    var reportStatus by remember { mutableStateOf("") }
    val packageInfo = remember { context.packageManager.getPackageInfo(context.packageName, 0) }
    val appVersion = packageInfo.versionName ?: "0.8.1"
    val appVersionCode = if (Build.VERSION.SDK_INT >= 28) {
        packageInfo.longVersionCode
    } else {
        packageInfo.versionCode.toLong()
    }

    LaunchedEffect(Unit) {
        while (true) {
            running = prefs.running
            state = prefs.statusState
            status = prefs.statusText
            workerId = prefs.workerId
            pending = prefs.pendingBatch
            uptime = prefs.uptimeSeconds
            lastTask = prefs.lastTask
            pendingResults = prefs.pendingResults
            batteryPolicy = prefs.batteryPolicy
            history = taskHistory.list()
            if (workerId.isNotBlank() && prefs.mode == "connect") {
                try {
                    val stats = withContext(Dispatchers.IO) {
                        BatchApi(prefs.serverUrl).worker(workerId)
                    }
                    pending = stats.pendingBatch
                    uptime = stats.uptimeSeconds
                    state = prefs.statusState
                } catch (_: Exception) {
                    // The status card already shows connection errors.
                }
            }
            delay(3_000)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("NPU King", fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Gold)
        Text("Verified compute + TFLite/NNAPI worker", fontSize = 12.sp, color = Dim)
        Spacer(Modifier.height(16.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = mode == "standalone",
                onClick = {
                    mode = "standalone"
                    prefs.mode = "standalone"
                    error = ""
                    testResult = ""
                },
                label = { Text("Standalone") },
                enabled = !running,
            )
            FilterChip(
                selected = mode == "connect",
                onClick = {
                    mode = "connect"
                    prefs.mode = "connect"
                    error = ""
                    testResult = ""
                },
                label = { Text("Connect") },
                enabled = !running,
            )
        }

        Spacer(Modifier.height(14.dp))

        if (mode == "standalone") {
            StandalonePanel(
                npuInfo = probeInfo,
                onProbe = {
                    probeInfo = NpuDetector(context).detect()
                    testResult = "Probe refreshed at ${Build.MODEL}"
                },
            )
        } else {
            StatusCard(
                state = state,
                status = status,
                workerId = workerId,
                pending = pending,
                uptime = uptime,
                lastTask = lastTask,
                pendingResults = pendingResults,
            )

            Spacer(Modifier.height(14.dp))

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = CardBg),
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text("Connection", fontWeight = FontWeight.Bold, color = Color.White)
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = serverUrl,
                        onValueChange = { serverUrl = it },
                        label = { Text("Tracker URL") },
                        enabled = !running,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = companySlug,
                        onValueChange = { companySlug = it.trim().lowercase() },
                        label = { Text("Company pool (optional)") },
                        placeholder = { Text("$DEFAULT_COMPANY_SLUG — blank = platform dev pool") },
                        enabled = !running,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = payout,
                        onValueChange = { payout = it.trim() },
                        label = { Text("Payout address (SS58)") },
                        placeholder = { Text("5…") },
                        enabled = !running,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "Rewards are paid in BATCH to this address.",
                            fontSize = 11.sp,
                            color = Dim,
                            modifier = Modifier.weight(1f).padding(top = 6.dp),
                        )
                        TextButton(
                            enabled = !running && serverUrl.isNotBlank(),
                            onClick = {
                                testResult = "Testing…"
                                scope.launch {
                                    testResult = try {
                                        val health = withContext(Dispatchers.IO) {
                                            BatchApi(serverUrl.trim()).health()
                                        }
                                        "Reachable: ${health.optString("service", "tracker")} · asset #${health.optString("asset_id", "—")}"
                                    } catch (e: Exception) {
                                        "Unreachable: ${e.message}"
                                    }
                                }
                            },
                        ) { Text("Test") }
                    }
                    if (testResult.isNotBlank()) {
                        Text(
                            testResult,
                            color = if (testResult.startsWith("Reachable")) Green else Dim,
                            fontSize = 11.sp,
                        )
                    }
                    if (serverUrl.trim().startsWith("http://")) {
                        Text(
                            "Beta warning: this tracker is using plain HTTP. Do not use a valuable payout address until HTTPS is live.",
                            color = Gold,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                    if (error.isNotBlank()) {
                        Text(error, color = Red, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            BatteryPolicyCard(
                enabled = batteryPolicy,
                threshold = batteryThreshold,
                onEnabledChange = {
                    batteryPolicy = it
                    prefs.batteryPolicy = it
                },
                onThresholdChange = {
                    batteryThreshold = it
                    prefs.batteryThreshold = it.toInt()
                },
            )

            Spacer(Modifier.height(14.dp))

            Button(
                onClick = {
                    error = ""
                    if (running) {
                        onStop()
                        running = false
                    } else {
                        val url = serverUrl.trim().trimEnd('/')
                        val slug = companySlug.trim().lowercase()
                        val address = payout.trim()
                        when {
                            !url.startsWith("http://") && !url.startsWith("https://") ->
                                error = "Tracker URL must start with http:// or https://"
                            slug.isNotEmpty() && !slug.matches(Regex("[a-z0-9_-]+")) ->
                                error = "Company slug may contain only a-z, 0-9, - and _"
                            !looksLikeSs58(address) ->
                                error = "Enter a valid CoCo SS58 address (starts with 5)"
                            else -> {
                                prefs.serverUrl = url
                                prefs.companySlug = slug
                                prefs.payoutAddress = address
                                prefs.mode = "connect"
                                onStart()
                                running = true
                                state = "CONNECTING"
                                status = "Starting…"
                            }
                        }
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = if (running) Red else Green),
                modifier = Modifier.fillMaxWidth().height(54.dp),
            ) {
                Text(
                    if (running) "STOP WORKER" else "START WORKER",
                    fontWeight = FontWeight.Bold,
                    fontSize = 17.sp,
                )
            }
        }

        Spacer(Modifier.height(14.dp))

        ComputePanel(
            benchmark = benchmark,
            benchmarkRunning = benchmarkRunning,
            benchmarkError = benchmarkError,
            inferenceReport = inferenceReport,
            inferenceRunning = inferenceRunning,
            onBenchmark = {
                benchmarkRunning = true
                benchmarkError = ""
                scope.launch {
                    try {
                        benchmark = withContext(Dispatchers.Default) { Benchmark.run() }
                    } catch (e: Exception) {
                        benchmark = null
                        benchmarkError = "Benchmark failed: ${e.message ?: e.javaClass.simpleName}"
                    }
                    benchmarkRunning = false
                }
            },
            onInference = {
                inferenceRunning = true
                inferenceComparison = null
                inferenceReport = "Running NNAPI and CPU passes…"
                scope.launch {
                    inferenceReport = try {
                        val comparison = withContext(Dispatchers.Default) {
                            InferenceRunner(context).compare()
                        }
                        inferenceComparison = comparison
                        formatInferenceReport(comparison)
                    } catch (e: Exception) {
                        inferenceComparison = null
                        "Inference failed: ${e.message ?: e.javaClass.simpleName}"
                    }
                    inferenceRunning = false
                }
            },
        )

        Spacer(Modifier.height(14.dp))

        OcrQwenPanel(prefs)

        Spacer(Modifier.height(14.dp))

        ChatPanel(prefs)

        Spacer(Modifier.height(14.dp))

        MarketPanel(prefs)

        Spacer(Modifier.height(14.dp))

        NpuCard(probeInfo)
        Spacer(Modifier.height(14.dp))
        DeviceCard(appVersion)
        Spacer(Modifier.height(14.dp))
        ReportCard(
            status = reportStatus,
            onExport = {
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
                val report = DeviceReport.build(
                    DeviceReportInput(
                        appVersion = appVersion,
                        appVersionCode = appVersionCode,
                        packageName = context.packageName,
                        device = ReportDevice(
                            manufacturer = Build.MANUFACTURER.orEmpty(),
                            model = Build.MODEL.orEmpty(),
                            device = Build.DEVICE.orEmpty(),
                            hardware = Build.HARDWARE.orEmpty(),
                            board = Build.BOARD.orEmpty(),
                            socManufacturer = socManufacturer,
                            socModel = socModel,
                            androidVersion = Build.VERSION.RELEASE.orEmpty(),
                            apiLevel = Build.VERSION.SDK_INT,
                        ),
                        npu = ReportNpu(
                            chipset = probeInfo.chipset,
                            vendor = probeInfo.vendor,
                            driver = probeInfo.driver,
                            apiLevel = probeInfo.apiLevel,
                            computeUnits = probeInfo.computeUnits,
                            maxMemoryMB = probeInfo.maxMemoryMB,
                            supportedOps = probeInfo.supportedOps,
                            available = probeInfo.available,
                        ),
                        benchmark = benchmark?.let {
                            ReportBenchmark(
                                size = it.size,
                                threads = it.threads,
                                warmupRuns = it.warmupRuns,
                                runMs = it.runMs,
                                bestMs = it.bestMs,
                                medianMs = it.medianMs,
                                gflops = it.gflops,
                                deviceScore = it.deviceScore,
                                checksum = it.checksum,
                            )
                        },
                        inferenceSummary = inferenceReport,
                        inferenceNnapiJson = inferenceComparison?.nnapi?.json()?.toString(),
                        inferenceCpuJson = inferenceComparison?.cpu?.json()?.toString(),
                        inferenceError = inferenceComparison?.nnapiError.orEmpty(),
                        worker = ReportWorker(
                            mode = mode,
                            serverUrl = serverUrl,
                            companySlug = companySlug,
                            workerId = workerId,
                            running = running,
                            state = state,
                            status = status,
                            pendingBatch = pending,
                            uptimeSeconds = uptime,
                            lastTask = lastTask,
                            pendingResults = pendingResults,
                            payoutAddress = payout,
                        ),
                        history = history.map {
                            ReportHistory(
                                taskId = it.taskId,
                                jobType = it.jobType,
                                kind = it.kind,
                                resultSha256 = it.resultSha256,
                                latencyMs = it.latencyMs,
                                detail = it.detail,
                                createdAt = it.createdAt,
                            )
                        },
                        aiReportJson = prefs.aiReportJson,
                    )
                )
                val file = File(context.filesDir, "device-report.json")
                try {
                    file.writeText(report)
                    reportStatus = "Saved ${file.absolutePath}"
                    val share = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, "NPU King device report")
                        putExtra(Intent.EXTRA_TEXT, report)
                    }
                    context.startActivity(Intent.createChooser(share, "Share NPU King device report"))
                } catch (e: Exception) {
                    reportStatus = "Saved ${file.absolutePath} (share failed: ${e.message ?: e.javaClass.simpleName})"
                }
            },
        )

        if (mode == "connect") {
            Spacer(Modifier.height(14.dp))
            HistoryCard(
                entries = history,
                onClear = {
                    taskHistory.clear()
                    history = emptyList()
                },
            )
        }

        Spacer(Modifier.height(16.dp))
        Text(
            "0.8.1: self-healing model Verify (auto-repairs SHA/size mismatch and re-downloads), explicit Installed state. " +
                "0.10.0: BatchBay (joinable projects, private invite codes, cart/queue, pools) + ModelDock downloads. " +
                "0.9.0: BatchDaddy Chat (local Qwen + BATCH-paid tracker turns) and AI BatchPlan deploy. " +
                "0.8.0: document OCR + Qwen analysis jobs (PDF/image input over the worker API). " +
                "0.7.1: Qwen model downloads fall back to the GitHub npu-king-models backup. " +
                "0.7.0: deterministic int32 matmul (verifiable hash), TFLite MobileNet with an " +
                "NNAPI attempt and honest CPU fallback, on-device ML Kit OCR, Qwen3.5-0.8B via llama.cpp " +
                "(CPU; optional vision projector), durable result outbox and battery policy. " +
                "delegate=nnapi means the Android NNAPI path was used; npu_claimed is always false. " +
                "BATCH and company coins are CoCo assets; payouts are signed by the pool owner, not by this phone.",
            fontSize = 11.sp,
            color = Dim,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun StandalonePanel(npuInfo: NpuInfo, onProbe: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = CardBg),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text("Standalone", fontWeight = FontWeight.Bold, color = Color.White)
            Spacer(Modifier.height(6.dp))
            Text(
                "No tracker connection. Inspect the NPU profile, run the 256³ f32 benchmark, " +
                    "and exercise the bundled TFLite model with NNAPI + CPU. Switch to Connect " +
                    "when you want to work in a BatchDaddy pool.",
                fontSize = 12.sp,
                color = Dim,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "Detected: ${npuInfo.chipset} · ${npuInfo.vendor}",
                fontSize = 12.sp,
                color = Gold,
            )
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = onProbe,
                colors = ButtonDefaults.buttonColors(containerColor = Gold),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("RUN DEVICE PROBE", color = Color.Black, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun BatteryPolicyCard(
    enabled: Boolean,
    threshold: Float,
    onEnabledChange: (Boolean) -> Unit,
    onThresholdChange: (Float) -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = CardBg),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Battery policy", fontWeight = FontWeight.Bold, color = Color.White)
                    Text(
                        "Pause new claims below ${threshold.toInt()}% when not charging. " +
                            "Heartbeats continue as PAUSED. Off by default for testing.",
                        fontSize = 11.sp,
                        color = Dim,
                    )
                }
                Switch(checked = enabled, onCheckedChange = onEnabledChange)
            }
            if (enabled) {
                Spacer(Modifier.height(8.dp))
                Slider(
                    value = threshold,
                    onValueChange = onThresholdChange,
                    valueRange = 5f..50f,
                    steps = 8,
                )
            }
        }
    }
}

@Composable
private fun StatusCard(
    state: String,
    status: String,
    workerId: String,
    pending: Double,
    uptime: Double,
    lastTask: String,
    pendingResults: Int,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = CardBg),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Worker", fontWeight = FontWeight.Bold, color = Color.White)
                Text(
                    state,
                    color = when (state) {
                        "ONLINE", "WORKING" -> Green
                        "PAUSED" -> Gold
                        "ERROR" -> Red
                        else -> Dim
                    },
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp,
                )
            }
            Spacer(Modifier.height(8.dp))
            InfoRow("Status", status)
            InfoRow("Worker ID", workerId.ifBlank { "not registered" })
            InfoRow("Pending rewards", formatAmount(pending), Gold)
            InfoRow("Phone uptime", formatUptime(uptime))
            InfoRow("Last task", lastTask.ifBlank { "—" })
            InfoRow(
                "Queued results",
                pendingResults.toString(),
                if (pendingResults > 0) Gold else Color(0xFFE6EDF3),
            )
        }
    }
}

@Composable
private fun ComputePanel(
    benchmark: BenchmarkResult?,
    benchmarkRunning: Boolean,
    benchmarkError: String,
    inferenceReport: String,
    inferenceRunning: Boolean,
    onBenchmark: () -> Unit,
    onInference: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = CardBg),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text("Verified compute", fontWeight = FontWeight.Bold, color = Color.White)
            Spacer(Modifier.height(6.dp))
            Text(
                "256×256×256 f32 matmul, warmup + 3 timed runs. Separate from the " +
                    "deterministic MATMUL_I32 task, which uploads only a SHA-256.",
                fontSize = 11.sp,
                color = Dim,
            )
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = onBenchmark,
                enabled = !benchmarkRunning,
                colors = ButtonDefaults.buttonColors(containerColor = Gold),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    if (benchmarkRunning) "BENCHMARKING…" else "RUN 256³ BENCHMARK",
                    color = Color.Black,
                    fontWeight = FontWeight.Bold,
                )
            }
            if (benchmarkError.isNotBlank()) {
                Text(
                    benchmarkError,
                    color = Red,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            benchmark?.let { result ->
                Spacer(Modifier.height(8.dp))
                InfoRow("Best run", formatMs(result.bestMs), Color(0xFFE6EDF3), mono = true)
                InfoRow("Median", formatMs(result.medianMs), Color(0xFFE6EDF3), mono = true)
                InfoRow("Throughput", String.format(Locale.US, "%.3f GFLOPS", result.gflops), Green)
                InfoRow(
                    "Device score",
                    "${result.deviceScore} · ${result.threads} threads",
                    Gold,
                )
                InfoRow(
                    "Timed runs",
                    result.runMs.joinToString(", ") { String.format(Locale.US, "%.1f", it) } + " ms",
                    mono = true,
                )
            }

            Spacer(Modifier.height(16.dp))
            HorizontalDivider(color = Color(0xFF30363D))
            Spacer(Modifier.height(12.dp))

            Text("TFLite inference", fontWeight = FontWeight.Bold, color = Color.White)
            Spacer(Modifier.height(6.dp))
            Text(
                "MobileNetV1 0.25 224 quantized + fixed burger test image (expected top1 " +
                    "934 cheeseburger). Runs a CPU baseline, then an NNAPI attempt on API 27+. " +
                    "Unsupported ops still run on CPU; NNAPI is not a promise of NPU use.",
                fontSize = 11.sp,
                color = Dim,
            )
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = onInference,
                enabled = !inferenceRunning,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1F6FEB)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    if (inferenceRunning) "RUNNING INFERENCE…" else "RUN NNAPI + CPU TEST",
                    fontWeight = FontWeight.Bold,
                )
            }
            if (inferenceReport.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    inferenceReport,
                    fontSize = 11.sp,
                    color = Color(0xFFE6EDF3),
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun HistoryCard(entries: List<HistoryEntry>, onClear: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = CardBg),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Task history (last 20)", fontWeight = FontWeight.Bold, color = Color.White)
                TextButton(onClick = onClear) { Text("Clear", fontSize = 11.sp) }
            }
            if (entries.isEmpty()) {
                Text("No tasks yet.", fontSize = 12.sp, color = Dim)
            } else {
                entries.take(20).forEachIndexed { index, entry ->
                    if (index > 0) HorizontalDivider(color = Color(0xFF21262D))
                    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                "${entry.jobType} · ${entry.kind}",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = kindColor(entry.kind),
                            )
                            Text(
                                formatMs(entry.latencyMs),
                                fontSize = 11.sp,
                                color = Dim,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                        Text(
                            "${entry.taskId.take(24)} · ${entry.resultSha256.take(12).ifBlank { "no hash" }}",
                            fontSize = 10.sp,
                            color = Dim,
                            fontFamily = FontFamily.Monospace,
                        )
                        if (entry.detail.isNotBlank()) {
                            Text(
                                entry.detail,
                                fontSize = 10.sp,
                                color = Dim,
                                modifier = Modifier.padding(top = 1.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NpuCard(npuInfo: NpuInfo) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = CardBg),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text("NPU", fontWeight = FontWeight.Bold, color = Color.White)
            Spacer(Modifier.height(8.dp))
            InfoRow("Chipset", npuInfo.chipset)
            InfoRow("Vendor", npuInfo.vendor)
            InfoRow("Driver", npuInfo.driver)
            InfoRow("API", npuInfo.apiLevel)
            InfoRow("Compute units", npuInfo.computeUnits.toString())
            InfoRow("Max memory", "${npuInfo.maxMemoryMB.toInt()} MB")
            InfoRow(
                "Available",
                if (npuInfo.available) "YES (surface)" else "NO",
                if (npuInfo.available) Green else Red,
            )
        }
    }
}

@Composable
private fun DeviceCard(appVersion: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = CardBg),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text("Device", fontWeight = FontWeight.Bold, color = Color.White)
            Spacer(Modifier.height(8.dp))
            InfoRow("Model", "${Build.MANUFACTURER} ${Build.MODEL}")
            InfoRow("Android", Build.VERSION.RELEASE)
            InfoRow("API level", "${Build.VERSION.SDK_INT}")
            InfoRow("App", appVersion)
            InfoRow("Package", "com.batchdaddy")
        }
    }
}

@Composable
private fun ReportCard(status: String, onExport: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = CardBg),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text("Device report", fontWeight = FontWeight.Bold, color = Color.White)
            Spacer(Modifier.height(6.dp))
            Text(
                "Saves device/NPU/benchmark/inference/task-history JSON to app storage and opens " +
                    "the share sheet. No API token or device secret is included.",
                fontSize = 11.sp,
                color = Dim,
            )
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = onExport,
                colors = ButtonDefaults.buttonColors(containerColor = Gold),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("SAVE + SHARE DEVICE REPORT", color = Color.Black, fontWeight = FontWeight.Bold)
            }
            if (status.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(status, fontSize = 10.sp, color = Dim, fontFamily = FontFamily.Monospace)
            }
        }
    }
}

private fun formatInferenceReport(comparison: InferenceComparison): String {
    val sb = StringBuilder()
    val nnapi = comparison.nnapi
    sb.append("CPU baseline:\n")
    sb.append(indent(comparison.cpu.summary()))
    sb.append("\n\nNNAPI attempt:\n")
    if (nnapi == null) {
        sb.append("  unavailable")
        if (comparison.nnapiError.isNotBlank()) sb.append(": ${comparison.nnapiError.take(160)}")
    } else {
        sb.append(indent(nnapi.summary()))
        if (nnapi.delegate == "cpu" && nnapi.nnapiAttempted) {
            sb.append("\n  fell back to CPU; no NPU claim")
        }
        val nn = nnapi.top1?.index
        val cpu = comparison.cpu.top1?.index
        if (nn != null && cpu != null) {
            sb.append("\n  top1 agreement: ${if (nn == cpu) "yes" else "NO ($nn vs $cpu)"}")
        }
        sb.append("\n  info: ${formatDeviceLine(nnapi)}")
    }
    return sb.toString()
}

private fun formatDeviceLine(result: InferenceResult): String =
    "${result.device.socManufacturer} ${result.device.socModel} · hw ${result.device.hardware} · " +
        "Android ${result.device.androidVersion} (API ${result.device.apiLevel}) · " +
        "nnapi_available=${result.nnapiAvailable}"

private fun indent(text: String): String =
    text.lineSequence().joinToString("\n") { "  $it" }

private fun kindColor(kind: String): Color = when (kind) {
    "VERIFIED", "NNAPI", "CPU", "LEGACY" -> Green
    "REJECTED", "ERROR", "REFUSED" -> Red
    else -> Dim
}

private fun looksLikeSs58(value: String): Boolean {
    if (value.length !in 47..48) return false
    if (!value.startsWith("5")) return false
    return value.all { it in "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz" }
}

@Composable
private fun InfoRow(
    label: String,
    value: String,
    valueColor: Color = Color(0xFFE6EDF3),
    mono: Boolean = false,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, color = Dim, fontSize = 12.sp)
        Text(
            value,
            color = valueColor,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
            modifier = Modifier.padding(start = 12.dp),
        )
    }
}

private fun formatAmount(value: Double): String = String.format(Locale.US, "%.4f", value)

private fun formatUptime(seconds: Double): String {
    val total = seconds.toLong().coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    return if (h > 0) "${h}h ${m}m" else "${m}m"
}

private fun formatMs(value: Double): String = String.format(Locale.US, "%.1f ms", value)
