package com.batchdaddy.worker

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import com.batchdaddy.net.ApiException
import com.batchdaddy.net.BatchApi
import com.batchdaddy.net.ResultAck
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * One completed task waiting to be acknowledged by the tracker.
 *
 * The outbox survives process death and airplane mode. Records carry the token
 * they were computed under so a token rotation does not silently send an old
 * result with a new identity.
 */
data class PendingResult(
    val workerId: String,
    val token: String,
    val jobId: String,
    val taskId: String,
    val dataB64: String,
    val computeTimeMs: Double,
    val error: String,
    val resultSha256: String,
    val createdAt: Long,
    val attempts: Int,
) {
    fun json(): JSONObject = JSONObject()
        .put("worker_id", workerId)
        .put("token", token)
        .put("job_id", jobId)
        .put("task_id", taskId)
        .put("data_b64", dataB64)
        .put("compute_time_ms", computeTimeMs)
        .put("error", error)
        .put("result_sha256", resultSha256)
        .put("created_at", createdAt)
        .put("attempts", attempts)

    fun withAttempt(): PendingResult = copy(attempts = attempts + 1)

    companion object {
        fun fromJson(obj: JSONObject): PendingResult? {
            val taskId = obj.optString("task_id")
            if (taskId.isBlank()) return null
            return PendingResult(
                workerId = obj.optString("worker_id"),
                token = obj.optString("token"),
                jobId = obj.optString("job_id"),
                taskId = taskId,
                dataB64 = obj.optString("data_b64"),
                computeTimeMs = obj.optDouble("compute_time_ms", 0.0),
                error = obj.optString("error"),
                resultSha256 = obj.optString("result_sha256"),
                createdAt = obj.optLong("created_at", 0L),
                attempts = obj.optInt("attempts", 0),
            )
        }
    }
}

data class OutboxFlush(
    val posted: Int,
    val dropped: Int,
    val remaining: Int,
    val lastError: String,
    /** Successful acknowledgements in this flush, keyed by task id. */
    val acks: Map<String, ResultAck> = emptyMap(),
    /** Tasks the tracker refused permanently (400/404/409), keyed by task id. */
    val droppedTasks: Set<String> = emptySet(),
    /** HTTP error detail for dropped tasks, keyed by task id. */
    val droppedErrors: Map<String, String> = emptyMap(),
)

/**
 * Durable result queue stored in the legacy `batchdaddy` SharedPreferences file.
 *
 * Results are appended before the first network attempt and removed only after
 * the tracker acknowledges them. Network loss, airplane mode, and process death
 * therefore do not lose a computed result. A 400/404/409 means the task is no
 * longer ours (already completed, requeued, or unknown), so the record is
 * dropped instead of retrying forever. A 403 keeps the record: the worker loop
 * re-registers and the next flush uses the fresh token.
 */
class ResultOutbox(context: Context) {
    private val sp = context.applicationContext
        .getSharedPreferences("batchdaddy", Context.MODE_PRIVATE)

    companion object {
        private const val TAG = "NpuKingOutbox"
        private const val KEY = "result_outbox"
        private const val MAX_RECORDS = 200
    }

    @Synchronized
    fun size(): Int = load().length()

    @Synchronized
    fun enqueue(record: PendingResult) {
        val array = load()
        array.put(record.json())
        val trimmed = if (array.length() > MAX_RECORDS) {
            JSONArray().also { keep ->
                for (i in array.length() - MAX_RECORDS until array.length()) {
                    keep.put(array.get(i))
                }
            }
        } else {
            array
        }
        save(trimmed)
        Log.i(TAG, "Queued result for ${record.taskId}; outbox=${trimmed.length()}")
    }

    /**
     * Refresh the token on queued records after a re-registration. A 403 from
     * an old token would otherwise leave results stuck forever even though the
     * same worker_id received a fresh token.
     */
    @Synchronized
    fun retoken(workerId: String, token: String) {
        if (workerId.isBlank() || token.isBlank()) return
        val array = load()
        var changed = false
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            if (obj.optString("worker_id") == workerId) {
                obj.put("token", token)
                changed = true
            }
        }
        if (changed) save(array)
    }

    /** Remove a record after a successful post (also used by tests/debug UI). */
    @Synchronized
    fun remove(taskId: String) {
        val array = load()
        val keep = JSONArray()
        var removed = false
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            if (obj.optString("task_id") == taskId) {
                removed = true
            } else {
                keep.put(obj)
            }
        }
        if (removed) save(keep)
    }

    /**
     * Try to drain the queue. Stops at the first retryable failure so ordering
     * and the tracker's per-task state stay predictable.
     */
    @Synchronized
    fun flush(api: BatchApi): OutboxFlush {
        val array = load()
        if (array.length() == 0) return OutboxFlush(0, 0, 0, "")

        val keep = JSONArray()
        var posted = 0
        var dropped = 0
        var lastError = ""
        val acks = LinkedHashMap<String, ResultAck>()
        val droppedTasks = LinkedHashSet<String>()
        val droppedErrors = LinkedHashMap<String, String>()
        var index = 0
        while (index < array.length()) {
            val obj = array.optJSONObject(index)
            val record = obj?.let { PendingResult.fromJson(it) }
            if (obj == null || record == null) {
                dropped++
                index++
                continue
            }
            try {
                val ack = api.result(
                    workerId = record.workerId,
                    token = record.token,
                    jobId = record.jobId,
                    taskId = record.taskId,
                    dataB64 = record.dataB64,
                    computeTimeMs = record.computeTimeMs,
                    error = record.error,
                )
                if (!ack.received) {
                    lastError = "Tracker returned received=false"
                    keep.put(record.withAttempt().json())
                    index++
                    while (index < array.length()) {
                        array.optJSONObject(index)?.let { keep.put(it) }
                        index++
                    }
                    break
                }
                acks[record.taskId] = ack
                posted++
                index++
            } catch (e: ApiException) {
                lastError = e.message ?: "HTTP ${e.status}"
                if (e.status == 400 || e.status == 404 || e.status == 409) {
                    // Task is no longer assigned to us; don't retry forever.
                    dropped++
                    droppedTasks += record.taskId
                    droppedErrors[record.taskId] = lastError
                    index++
                } else {
                    keep.put(record.withAttempt().json())
                    index++
                    // Keep every later record untouched. 403 usually means the
                    // worker token rotated; the main loop re-registers.
                    while (index < array.length()) {
                        array.optJSONObject(index)?.let { keep.put(it) }
                        index++
                    }
                    break
                }
            } catch (e: IOException) {
                lastError = e.message ?: "network error"
                keep.put(record.withAttempt().json())
                index++
                while (index < array.length()) {
                    array.optJSONObject(index)?.let { keep.put(it) }
                    index++
                }
                break
            } catch (e: Exception) {
                lastError = e.message ?: e.javaClass.simpleName
                keep.put(record.withAttempt().json())
                index++
                while (index < array.length()) {
                    array.optJSONObject(index)?.let { keep.put(it) }
                    index++
                }
                break
            }
        }

        save(keep)
        if (posted > 0 || dropped > 0 || lastError.isNotBlank()) {
            Log.i(TAG, "Flush posted=$posted dropped=$dropped remaining=${keep.length()} err=$lastError")
        }
        return OutboxFlush(
            posted = posted,
            dropped = dropped,
            remaining = keep.length(),
            lastError = lastError,
            acks = acks,
            droppedTasks = droppedTasks,
            droppedErrors = droppedErrors,
        )
    }

    @Synchronized
    fun clear() {
        save(JSONArray())
    }

    private fun load(): JSONArray {
        val raw = sp.getString(KEY, "") ?: ""
        if (raw.isBlank()) return JSONArray()
        return try {
            JSONArray(raw)
        } catch (_: Exception) {
            Log.w(TAG, "Discarding malformed outbox JSON")
            JSONArray()
        }
    }

    // commit() is deliberate: the outbox must be durable before the first POST.
    @SuppressLint("ApplySharedPref")
    private fun save(array: JSONArray) {
        sp.edit().putString(KEY, array.toString()).commit()
    }
}
