package com.batchdaddy.worker

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.batchdaddy.Prefs
import com.batchdaddy.llm.ModelManager
import com.batchdaddy.net.ApiException
import com.batchdaddy.net.BatchApi
import com.batchdaddy.net.NpuSpec
import com.batchdaddy.net.RemoteTask
import com.batchdaddy.npu.NpuDetector
import com.batchdaddy.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * NPU King foreground worker.
 *
 * Three independent loops keep the phone honest under long compute:
 *  - the registration/poll loop claims one task at a time and posts results;
 *  - a heartbeat coroutine runs every 30 s even while a 256^3 matmul or TFLite
 *    run is occupying the CPU, so the tracker does not mark the phone offline;
 *  - the result outbox is drained on every poll cycle, surviving airplane mode
 *    and process death.
 *
 * Rewards are accrued server-side; payouts are signed by the pool owner. No
 * chain keys exist on the phone.
 */
class WorkerService : Service() {

    companion object {
        private const val TAG = "NpuKingWorker"
        private const val CHANNEL_ID = "npuking_worker"
        private const val NOTIF_ID = 1
        private const val HEARTBEAT_MS = 30_000L
        private const val POLL_MS = 5_000L
        private const val STATS_MS = 15_000L
        private const val OUTBOX_FLUSH_MS = 10_000L
        private const val MAX_TASK_TIMEOUT_S = 3_600
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var prefs: Prefs
    private lateinit var outbox: ResultOutbox
    private lateinit var history: TaskHistory
    private lateinit var runner: TaskRunner
    private var workerLoop: Job? = null
    private var heartbeatJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    /** Set by the heartbeat loop when the tracker rejects the worker token. */
    private val tokenRejected = AtomicBoolean(false)
    /** Latest truthful status for the independent heartbeat: IDLE/WORKING/PAUSED. */
    private val workerStatus = AtomicReference("IDLE")

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        outbox = ResultOutbox(this)
        history = TaskHistory(this)
        runner = TaskRunner(this)
        prefs.pendingResults = outbox.size()
        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification("Starting worker…", "NPU King"))
        acquireWakeLock()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (workerLoop?.isActive != true) {
            prefs.running = true
            workerLoop = scope.launch { runWorker() }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        prefs.running = false
        prefs.statusState = "OFFLINE"
        prefs.statusText = "Stopped"
        heartbeatJob?.cancel()
        workerLoop?.cancel()
        scope.cancel()
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private suspend fun runWorker() {
        val npuInfo = NpuDetector(this).detect()
        val npu = NpuSpec(
            chipset = npuInfo.chipset,
            vendor = npuInfo.vendor,
            driver = npuInfo.driver,
            apiLevel = npuInfo.apiLevel,
            computeUnits = npuInfo.computeUnits,
            maxMemoryMB = npuInfo.maxMemoryMB,
            supportedOps = npuInfo.supportedOps,
        )
        val deviceId = resolveDeviceId()
        val deviceSecret = resolveDeviceSecret()
        val deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        val androidVersion = Build.VERSION.RELEASE

        while (scope.isActive) {
            try {
                prefs.statusState = "CONNECTING"
                prefs.statusText = "Registering with ${prefs.serverUrl}"
                notify("Connecting…", "NPU King")

                val api = BatchApi(prefs.serverUrl)
                val reg = api.register(
                    deviceId = deviceId,
                    deviceSecret = deviceSecret,
                    deviceName = deviceName,
                    npu = npu,
                    batteryPct = batteryLevel(),
                    charging = isCharging(),
                    androidVersion = androidVersion,
                    payoutAddress = prefs.payoutAddress,
                    capabilities = workerCapabilities(),
                    appVersion = appVersion(),
                    models = workerModels(),
                    accountToken = prefs.accountToken,
                )
                if (reg.workerId.isBlank() || reg.apiToken.isBlank()) {
                    throw ApiException(0, "Tracker returned no worker id/token")
                }
                prefs.workerId = reg.workerId
                prefs.apiToken = reg.apiToken
                // Results computed before a token rotation must be posted with
                // the fresh token, or they would retry on 403 forever.
                outbox.retoken(reg.workerId, reg.apiToken)

                val companySlug = prefs.companySlug.trim()
                if (companySlug.isNotBlank()) {
                    prefs.statusText = "Joining company pool $companySlug…"
                    notify("Joining $companySlug…", "Company pool membership")
                    try {
                        api.joinCompany(companySlug, reg.workerId, reg.apiToken, prefs.payoutAddress)
                    } catch (e: ApiException) {
                        throw IllegalStateException("Company join failed: ${e.message}")
                    }
                }

                tokenRejected.set(false)
                startHeartbeat(api)
                drainOutbox(api, force = true)

                prefs.statusState = "ONLINE"
                prefs.statusText = if (companySlug.isBlank()) {
                    "Connected as ${reg.workerId} · platform pool"
                } else {
                    "Connected as ${reg.workerId} · $companySlug"
                }
                notify(
                    "Connected: ${reg.workerId}",
                    if (companySlug.isBlank()) "Waiting for platform batch jobs"
                    else "Waiting for $companySlug batch jobs",
                )

                runConnected(api)
            } catch (e: ApiException) {
                if (e.status == 403 || e.status == 404) prefs.clearWorker()
                if (e.status == 409) {
                    prefs.clearWorker()
                    prefs.deviceId = ""
                    prefs.deviceSecret = ""
                    // A new install identity cannot post the old worker's
                    // results; dropping them avoids a permanently stuck outbox.
                    outbox.clear()
                    prefs.pendingResults = 0
                }
                fail(e.message ?: "API error ${e.status}")
                delay(if (e.status == 403 || e.status == 404 || e.status == 409) 2_000L else 15_000L)
            } catch (e: Exception) {
                fail(e.message ?: e.javaClass.simpleName)
                delay(15_000L)
            } finally {
                heartbeatJob?.cancel()
                heartbeatJob = null
                workerStatus.set("IDLE")
            }
        }
    }

    private suspend fun runConnected(api: BatchApi) {
        var lastStats = 0L
        var lastFlush = 0L

        while (scope.isActive) {
            if (tokenRejected.getAndSet(false)) {
                prefs.clearWorker()
                prefs.statusState = "CONNECTING"
                prefs.statusText = "Worker token rejected; re-registering"
                Log.w(TAG, "Heartbeat got 403/404; clearing token")
                return
            }

            val now = SystemClock.elapsedRealtime()
            if (now - lastFlush >= OUTBOX_FLUSH_MS) {
                val flush = drainOutbox(api, force = false)
                // A queued MATMUL result may be posted later (after airplane
                // mode). Apply the tracker's verdict to the existing history row.
                for ((taskId, ack) in flush.acks) {
                    history.markVerification(taskId, ack.verified, ack.verificationError)
                    if (ack.verificationError.isNotBlank()) {
                        prefs.statusText = "Task $taskId rejected: ${ack.verificationError.take(100)}"
                        notify("Result rejected: $taskId", ack.verificationError.take(100))
                    }
                }
                for ((taskId, err) in flush.droppedErrors) {
                    history.markDropped(taskId, err)
                    if (err.lowercase().let {
                            it.contains("verif") || it.contains("hash") || it.contains("mismatch")
                        }
                    ) {
                        prefs.statusText = "Task $taskId rejected: ${err.take(100)}"
                        notify("Result rejected: $taskId", err.take(100))
                    }
                }
                lastFlush = now
            }

            if (now - lastStats >= STATS_MS) {
                try {
                    val stats = api.worker(prefs.workerId)
                    prefs.pendingBatch = stats.pendingBatch
                    prefs.uptimeSeconds = stats.uptimeSeconds
                } catch (e: Exception) {
                    Log.w(TAG, "Stats unavailable: ${e.message}")
                }
                lastStats = now
            }

            if (shouldPauseForBattery()) {
                workerStatus.set("PAUSED")
                prefs.statusState = "PAUSED"
                prefs.statusText = "Battery ${batteryLevel().toInt()}% ≤ ${prefs.batteryThreshold}% " +
                    "and not charging; claims paused"
                notify("Paused: low battery", prefs.statusText)
                delay(15_000L)
                continue
            }

            workerStatus.set("IDLE")
            prefs.statusState = "ONLINE"
            if (!prefs.statusText.startsWith("Last task")) {
                prefs.statusText = "Waiting for tasks"
            }

            val task = api.nextTask(prefs.workerId, prefs.apiToken)
            if (task != null) {
                executeTask(api, task)
                lastFlush = SystemClock.elapsedRealtime()
            }

            delay(POLL_MS)
        }
    }

    /**
     * Claim, run under a deadline, persist the result before posting, then try
     * to post. The heartbeat keeps running throughout.
     */
    private suspend fun executeTask(api: BatchApi, task: RemoteTask) {
        val jobKind = runner.classify(task)
        workerStatus.set("WORKING")
        prefs.statusState = "WORKING"
        prefs.statusText = "Task ${task.taskId} (${jobKind.wire})"
        notify("Working: ${task.taskId}", jobKind.wire)

        val timeoutS = task.timeoutS.coerceIn(1, MAX_TASK_TIMEOUT_S)
        val timeoutMs = timeoutS * 1000L
        val outcome = try {
            withTimeoutOrNull(timeoutMs) {
                val context = currentCoroutineContext()
                val inputBytes = if (jobKind == JobKind.DOC_OCR_ANALYZE) {
                    withContext(Dispatchers.IO) {
                        api.taskInput(task.taskId, prefs.workerId, prefs.apiToken)
                    }
                } else {
                    null
                }
                withContext(Dispatchers.Default) {
                    runner.execute(task, { context.isActive }, inputBytes)
                }
            } ?: TaskExecution.error(
                jobKind,
                "Task timed out after ${timeoutS}s; posting failure so the tracker can requeue",
                timeoutMs.toDouble(),
            )
        } catch (e: CancellationException) {
            if (!scope.isActive) throw e
            TaskExecution.error(jobKind, "Task cancelled: ${e.message}")
        } catch (e: Throwable) {
            TaskExecution.error(jobKind, e.message ?: e.javaClass.simpleName)
        }

        outbox.enqueue(
            PendingResult(
                workerId = prefs.workerId,
                token = prefs.apiToken,
                jobId = task.jobId,
                taskId = task.taskId,
                dataB64 = outcome.dataB64,
                computeTimeMs = outcome.latencyMs,
                error = outcome.error,
                resultSha256 = outcome.resultSha256,
                createdAt = System.currentTimeMillis(),
                attempts = 0,
            ),
        )
        prefs.pendingResults = outbox.size()

        val flush = drainOutbox(api, force = true)
        val ack = flush.acks[task.taskId]
        val queued = ack == null && flush.remaining > 0
        val refusedError = flush.droppedErrors[task.taskId].orEmpty()
        val refusedLooksLikeVerification = outcome.jobKind == JobKind.MATMUL_I32 &&
            refusedError.lowercase().let {
                it.contains("verif") || it.contains("hash") || it.contains("mismatch")
            }
        val rejected = (ack != null &&
            (ack.verificationError.isNotBlank() ||
                (outcome.jobKind == JobKind.MATMUL_I32 && ack.verified == false))) ||
            refusedLooksLikeVerification
        val rejectionReason = ack?.verificationError?.ifBlank { "hash mismatch" }
            ?: refusedError.ifBlank { "hash mismatch" }
        val refused = !rejected && ack == null && flush.droppedTasks.contains(task.taskId)
        val verified = ack?.verified == true
        val historyKind = when {
            outcome.error.isNotBlank() -> "ERROR"
            rejected -> "REJECTED"
            refused -> "REFUSED"
            else -> outcome.kind
        }
        val detail = buildString {
            append(outcome.detail)
            when {
                rejected -> append(" · rejected: $rejectionReason")
                refused -> append(" · tracker refused result (task no longer assigned)")
                queued -> append(" · result queued")
                verified -> append(" · tracker verified")
            }
        }
        history.add(
            HistoryEntry(
                taskId = task.taskId,
                jobType = outcome.jobKind.wire,
                kind = historyKind,
                resultSha256 = ack?.resultSha256?.ifBlank { outcome.resultSha256 } ?: outcome.resultSha256,
                latencyMs = outcome.latencyMs,
                detail = detail.take(400),
                createdAt = System.currentTimeMillis(),
            ),
        )

        prefs.lastTask = task.taskId
        workerStatus.set("IDLE")
        prefs.statusState = "ONLINE"
        when {
            outcome.error.isNotBlank() -> {
                prefs.statusText = "Last task failed: ${outcome.error.take(100)}"
                notify("Task failed: ${task.taskId}", outcome.error.take(100))
            }
            rejected -> {
                prefs.statusText = "Last task rejected: ${rejectionReason.take(100)}"
                notify("Result rejected: ${task.taskId}", rejectionReason.take(100))
            }
            refused -> {
                prefs.statusText = "Last task ${task.taskId}: tracker refused result"
                notify("Result refused: ${task.taskId}", "Task is no longer assigned")
            }
            queued -> {
                prefs.statusText = "Last task ${task.taskId} done; result queued for retry"
                notify("Result queued", "Waiting for network to post ${task.taskId}")
            }
            else -> {
                val suffix = if (verified) " · verified" else ""
                prefs.statusText = "Last task ${task.taskId} done (${outcome.kind})$suffix"
                notify("Task done: ${task.taskId}", "Waiting for next batch job")
            }
        }
        Log.i(
            TAG,
            "Task ${task.taskId} ${outcome.jobKind.wire}/${outcome.kind} " +
                "${"%.1f".format(outcome.latencyMs)}ms sha=${outcome.resultSha256.take(16)} " +
                "posted=${!queued} err=${outcome.error}",
        )
    }

    private fun startHeartbeat(api: BatchApi) {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive) {
                try {
                    if (prefs.workerId.isNotBlank() && prefs.apiToken.isNotBlank()) {
                        api.heartbeat(
                            workerId = prefs.workerId,
                            token = prefs.apiToken,
                            batteryPct = batteryLevel(),
                            charging = isCharging(),
                            status = workerStatus.get(),
                            capabilities = workerCapabilities(),
                            appVersion = appVersion(),
                            models = workerModels(),
                            accountToken = prefs.accountToken,
                        )
                        prefs.lastHeartbeat = System.currentTimeMillis()
                    }
                } catch (e: ApiException) {
                    if (e.status == 403 || e.status == 404) tokenRejected.set(true)
                    Log.w(TAG, "Heartbeat failed: ${e.message}")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Heartbeat error: ${e.message}")
                }
                delay(HEARTBEAT_MS)
            }
        }
    }

    private fun drainOutbox(api: BatchApi, force: Boolean): OutboxFlush {
        if (!force && outbox.size() == 0) {
            prefs.pendingResults = 0
            return OutboxFlush(0, 0, 0, "")
        }
        val report = try {
            outbox.flush(api)
        } catch (e: Exception) {
            Log.w(TAG, "Outbox flush crashed: ${e.message}")
            OutboxFlush(0, 0, outbox.size(), e.message.orEmpty())
        }
        prefs.pendingResults = report.remaining
        return report
    }

    private fun shouldPauseForBattery(): Boolean {
        if (!prefs.batteryPolicy) return false
        return !isCharging() && batteryLevel() <= prefs.batteryThreshold
    }

    private fun fail(message: String) {
        Log.w(TAG, "Worker error: $message")
        prefs.statusState = "ERROR"
        prefs.statusText = message
        notify("NPU King worker error", message.take(80))
    }

    /**
     * Random per-install identity. Deliberately not ANDROID_ID: reinstall creates
     * a new worker, and the ID is not guessable from the public tracker.
     */
    private fun resolveDeviceId(): String {
        if (prefs.deviceId.isNotBlank()) return prefs.deviceId
        val id = "android-" + UUID.randomUUID().toString().replace("-", "")
        prefs.deviceId = id
        return id
    }

    private fun resolveDeviceSecret(): String {
        if (prefs.deviceSecret.isNotBlank()) return prefs.deviceSecret
        val secret = UUID.randomUUID().toString() + UUID.randomUUID().toString()
        prefs.deviceSecret = secret
        return secret
    }

    private fun workerCapabilities(): List<String> {
        val caps = mutableListOf("ocr_mlkit", "pdf_render")
        try {
            val manager = ModelManager(this)
            if (manager.state(ModelManager.QWEN_TEXT).verified) {
                caps += "qwen_text"
                if (manager.state(ModelManager.QWEN_MMPROJ).verified) caps += "qwen_vision"
            }
        } catch (e: Exception) {
            Log.w(TAG, "Capability probe failed: ${e.message}")
        }
        return caps
    }

    private fun workerModels(): Map<String, Boolean> {
        return try {
            val manager = ModelManager(this)
            mapOf(
                "qwen_text" to manager.state(ModelManager.QWEN_TEXT).verified,
                "qwen_vision" to manager.state(ModelManager.QWEN_MMPROJ).verified,
            )
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun appVersion(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: ""
    } catch (_: Exception) {
        ""
    }

    private fun batteryLevel(): Float {
        val bm = getSystemService(BATTERY_SERVICE) as BatteryManager
        return bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).toFloat()
    }

    private fun isCharging(): Boolean {
        val bm = getSystemService(BATTERY_SERVICE) as BatteryManager
        return bm.isCharging
    }

    // The foreground service owns this lock for its whole lifetime; releasing it
    // in onDestroy is the timeout. A fixed acquire timeout would let the CPU
    // sleep while the user still sees a running worker.
    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NpuKing::worker").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Wake lock unavailable: ${e.message}")
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        } finally {
            wakeLock = null
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID, "NPU King Worker", NotificationManager.IMPORTANCE_LOW,
        )
        channel.description = "NPU King worker status"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(title: String, text: String): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    private fun notify(title: String, text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(title, text))
    }
}
