package com.batchdaddy.worker

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

data class HistoryEntry(
    val taskId: String,
    val jobType: String,
    /** VERIFIED / NNAPI / CPU / LEGACY / ERROR */
    val kind: String,
    val resultSha256: String,
    val latencyMs: Double,
    val detail: String,
    val createdAt: Long,
) {
    fun json(): JSONObject = JSONObject()
        .put("task_id", taskId)
        .put("job_type", jobType)
        .put("kind", kind)
        .put("sha256", resultSha256)
        .put("latency_ms", latencyMs)
        .put("detail", detail)
        .put("created_at", createdAt)

    companion object {
        fun fromJson(obj: JSONObject): HistoryEntry = HistoryEntry(
            taskId = obj.optString("task_id"),
            jobType = obj.optString("job_type"),
            kind = obj.optString("kind"),
            resultSha256 = obj.optString("sha256"),
            latencyMs = obj.optDouble("latency_ms", 0.0),
            detail = obj.optString("detail"),
            createdAt = obj.optLong("created_at", 0L),
        )
    }
}

/** Last 20 completed tasks, newest first, persisted in SharedPreferences. */
class TaskHistory(context: Context) {
    private val sp = context.applicationContext
        .getSharedPreferences("batchdaddy", Context.MODE_PRIVATE)

    companion object {
        private const val KEY = "task_history"
        private const val MAX = 20
        private const val TAG = "NpuKingHistory"
    }

    @Synchronized
    fun add(entry: HistoryEntry) {
        val array = load()
        val updated = JSONArray().put(entry.json())
        var i = 0
        while (i < array.length() && updated.length() < MAX) {
            array.optJSONObject(i)?.let { updated.put(it) }
            i++
        }
        sp.edit().putString(KEY, updated.toString()).apply()
    }

    /**
     * Apply the tracker's verification verdict to an existing entry. Used for
     * MATMUL_I32 results posted after a retry (airplane mode, token rotation),
     * where the executor could only record "queued" at compute time.
     */
    @Synchronized
    fun markVerification(taskId: String, verified: Boolean?, verificationError: String) {
        val array = load()
        var changed = false
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            if (obj.optString("task_id") != taskId) continue
            val jobType = obj.optString("job_type")
            var kind = obj.optString("kind")
            var detail = obj.optString("detail")
            val rejected = verificationError.isNotBlank() || (jobType == "MATMUL_I32" && verified == false)
            if (rejected) {
                kind = "REJECTED"
                if (!detail.contains("rejected")) {
                    detail = (detail + " · rejected: ${verificationError.ifBlank { "hash mismatch" }}")
                        .take(400)
                }
            } else if (verified == true) {
                if (jobType == "MATMUL_I32") kind = "VERIFIED"
                if (!detail.contains("tracker verified")) {
                    detail = (detail + " · tracker verified").take(400)
                }
            } else if (verificationError.isNotBlank()) {
                detail = (detail + " · verification error: $verificationError").take(400)
            }
            obj.put("kind", kind).put("detail", detail)
            changed = true
        }
        if (changed) save(array)
    }

    /** A queued result the tracker permanently refused (400/404/409). */
    @Synchronized
    fun markDropped(taskId: String, error: String) {
        val verification = error.lowercase().let {
            it.contains("verif") || it.contains("hash") || it.contains("mismatch")
        }
        val array = load()
        var changed = false
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            if (obj.optString("task_id") != taskId) continue
            var detail = obj.optString("detail")
            val label = if (verification) "rejected" else "refused"
            if (!detail.contains("$label:")) {
                detail = (detail + " · $label: ${error.ifBlank { "no detail" }}").take(400)
            }
            obj.put("kind", if (verification) "REJECTED" else "REFUSED")
                .put("detail", detail)
            changed = true
        }
        if (changed) save(array)
    }

    @Synchronized
    fun list(): List<HistoryEntry> {
        val array = load()
        val out = ArrayList<HistoryEntry>(array.length())
        for (i in 0 until array.length()) {
            array.optJSONObject(i)?.let { out += HistoryEntry.fromJson(it) }
        }
        return out
    }

    @Synchronized
    fun clear() {
        sp.edit().remove(KEY).apply()
    }

    private fun save(array: JSONArray) {
        sp.edit().putString(KEY, array.toString()).apply()
    }

    private fun load(): JSONArray {
        val raw = sp.getString(KEY, "") ?: ""
        if (raw.isBlank()) return JSONArray()
        return try {
            JSONArray(raw)
        } catch (_: Exception) {
            Log.w(TAG, "Discarding malformed history JSON")
            JSONArray()
        }
    }
}
