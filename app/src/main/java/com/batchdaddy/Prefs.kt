package com.batchdaddy

import android.content.Context

const val DEFAULT_SERVER = "https://batch.coco.cc"

/** Legacy production host kept as a transparent network fallback until batch.coco.cc DNS/cert is live. */
const val FALLBACK_SERVER = "https://batch.cocoio.cc"

/** Default pool for fresh installs on the mainnet test fleet. */
const val DEFAULT_COMPANY_SLUG = "batchdaddy-mainnet"

/**
 * Shared settings for the UI and the foreground service.
 *
 * The SharedPreferences file is intentionally still named "batchdaddy": NPU
 * King keeps the com.batchdaddy package for upgrade continuity, so an existing
 * 0.2.x install keeps its worker identity and payout address when it upgrades.
 */
class Prefs(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences("batchdaddy", Context.MODE_PRIVATE)

    var serverUrl: String
        get() = sp.getString("server_url", DEFAULT_SERVER) ?: DEFAULT_SERVER
        set(value) = sp.edit().putString("server_url", value.trim().trimEnd('/')).apply()

    /**
     * "standalone" = device/NPU probe only, no tracker.
     * "connect"    = register with a BatchDaddy tracker as a worker.
     * Existing installs default to connect; fresh installs default to standalone.
     */
    var mode: String
        get() = sp.getString(
            "mode",
            if (sp.contains("server_url") || sp.contains("worker_id")) "connect" else "standalone"
        ) ?: "standalone"
        set(value) = sp.edit().putString("mode", value).apply()

    /**
     * A saved slug always wins, including an explicitly blank value for the
     * platform pool. A truly fresh install (no legacy identity/settings keys)
     * starts on the mainnet test company, and that default is persisted once so
     * a later settings write cannot silently drop it. Installations upgrading
     * from 0.2.x/0.3.x keep their previous behaviour.
     */
    var companySlug: String
        get() {
            if (sp.contains("company_slug")) {
                return sp.getString("company_slug", "") ?: ""
            }
            val freshInstall = !sp.contains("mode") && !sp.contains("server_url") &&
                !sp.contains("worker_id") && !sp.contains("device_id")
            val value = if (freshInstall) DEFAULT_COMPANY_SLUG else ""
            if (freshInstall) sp.edit().putString("company_slug", value).apply()
            return value
        }
        set(value) = sp.edit().putString("company_slug", value.trim().lowercase()).apply()

    var payoutAddress: String
        get() = sp.getString("payout_address", "") ?: ""
        set(value) = sp.edit().putString("payout_address", value.trim()).apply()

    var deviceId: String
        get() = sp.getString("device_id", "") ?: ""
        set(value) = sp.edit().putString("device_id", value).apply()

    var deviceSecret: String
        get() = sp.getString("device_secret", "") ?: ""
        set(value) = sp.edit().putString("device_secret", value).apply()

    var workerId: String
        get() = sp.getString("worker_id", "") ?: ""
        set(value) = sp.edit().putString("worker_id", value).apply()

    var apiToken: String
        get() = sp.getString("api_token", "") ?: ""
        set(value) = sp.edit().putString("api_token", value).apply()

    var running: Boolean
        get() = sp.getBoolean("running", false)
        set(value) = sp.edit().putBoolean("running", value).apply()

    var statusState: String
        get() = sp.getString("status_state", "OFFLINE") ?: "OFFLINE"
        set(value) = sp.edit().putString("status_state", value).apply()

    var statusText: String
        get() = sp.getString("status_text", "Not started") ?: "Not started"
        set(value) = sp.edit().putString("status_text", value).apply()

    var lastTask: String
        get() = sp.getString("last_task", "") ?: ""
        set(value) = sp.edit().putString("last_task", value).apply()

    var lastHeartbeat: Long
        get() = sp.getLong("last_heartbeat", 0L)
        set(value) = sp.edit().putLong("last_heartbeat", value).apply()

    /**
     * Battery policy. OFF by default for testing: the worker claims tasks at any
     * charge level unless the user opts in. When on, the worker pauses claims
     * (but keeps heartbeating as PAUSED) below [batteryThreshold] while unplugged.
     */
    var batteryPolicy: Boolean
        get() = sp.getBoolean("battery_policy", false)
        set(value) = sp.edit().putBoolean("battery_policy", value).apply()

    var batteryThreshold: Int
        get() = sp.getInt("battery_threshold", 20).coerceIn(5, 50)
        set(value) = sp.edit().putInt("battery_threshold", value.coerceIn(5, 50)).apply()

    /** Results waiting in the durable outbox, exposed for the UI. */
    var pendingResults: Int
        get() = sp.getInt("pending_results", 0)
        set(value) = sp.edit().putInt("pending_results", value.coerceAtLeast(0)).apply()

    /** CoCo account token for BATCH chat / paid jobs (from the device-link flow). */
    var accountToken: String
        get() = sp.getString("account_token", "") ?: ""
        set(value) = sp.edit().putString("account_token", value.trim()).apply()

    /** "local" = on-device Qwen (free) | "tracker" = paid BATCH chat on tracker workers. */
    var chatMode: String
        get() = sp.getString("chat_mode", "local") ?: "local"
        set(value) = sp.edit().putString("chat_mode", value).apply()

    var chatMaxTokens: Int
        get() = sp.getInt("chat_max_tokens", 512).coerceIn(64, 1024)
        set(value) = sp.edit().putInt("chat_max_tokens", value.coerceIn(64, 1024)).apply()

    var chatHistoryJson: String
        get() = sp.getString("chat_history_json", "") ?: ""
        set(value) = sp.edit().putString("chat_history_json", value).apply()

    /** Last OCR / Qwen test summary JSON, included in the exported device report. */
    var aiReportJson: String
        get() = sp.getString("ai_report_json", "") ?: ""
        set(value) = sp.edit().putString("ai_report_json", value).apply()

    var pendingBatch: Double
        get() = sp.getFloat("pending_batch", 0f).toDouble()
        set(value) = sp.edit().putFloat("pending_batch", value.toFloat()).apply()

    var uptimeSeconds: Double
        get() = sp.getFloat("uptime_seconds", 0f).toDouble()
        set(value) = sp.edit().putFloat("uptime_seconds", value.toFloat()).apply()

    fun clearWorker() {
        sp.edit().remove("worker_id").remove("api_token").apply()
    }

    fun resetStatus() {
        sp.edit()
            .putString("status_state", "OFFLINE")
            .putString("status_text", "Not started")
            .putBoolean("running", false)
            .apply()
    }
}
