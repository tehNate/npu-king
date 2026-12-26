package com.batchdaddy.llm

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

data class ModelSpec(
    val name: String,
    val label: String,
    val sizeBytes: Long,
    val sha256: String,
    /** Download sources in preference order: primary first, then backup mirrors. */
    val urls: List<String>,
) {
    val url: String get() = urls.first()
}

data class ModelFileState(
    val spec: ModelSpec,
    val file: File,
    val exists: Boolean,
    val sizeOk: Boolean,
    val verified: Boolean,
)

data class ModelRepairResult(
    val ok: Boolean,
    val installed: Boolean,
    val repaired: Boolean,
    val detail: String = "",
    val error: String = "",
)

/**
 * Local model storage + verified downloader for Qwen3.5-0.8B (ggml-org GGUF).
 * Files live in the app-specific external files dir so they can also be
 * side-loaded with `adb push`:
 *   /sdcard/Android/data/com.batchdaddy/files/models/
 */
class ModelManager(private val context: Context) {
    companion object {
        val QWEN_TEXT = ModelSpec(
            name = "Qwen3.5-0.8B-Q4_0.gguf",
            label = "Qwen3.5-0.8B text model (Q4_0)",
            sizeBytes = 563_036_064L,
            sha256 = "57d1997790d1744fba5b40a7317df71ea5e2acee28c47e78f0cce39c0703f8cf",
            urls = listOf(
                "https://huggingface.co/ggml-org/Qwen3.5-0.8B-GGUF/resolve/main/Qwen3.5-0.8B-Q4_0.gguf?download=true",
                "https://github.com/tehNate/npu-king-models/releases/download/models-v1/Qwen3.5-0.8B-Q4_0.gguf",
            ),
        )
        val QWEN_MMPROJ = ModelSpec(
            name = "mmproj-Qwen3.5-0.8B-Q8_0.gguf",
            label = "Qwen3.5 vision projector (Q8_0)",
            sizeBytes = 115_923_616L,
            sha256 = "6c956be1be0cedf25f0c0452c0ec3d084608a5207ffca064f28ced88ace4d84d",
            urls = listOf(
                "https://huggingface.co/ggml-org/Qwen3.5-0.8B-GGUF/resolve/main/mmproj-Qwen3.5-0.8B-Q8_0.gguf?download=true",
                "https://github.com/tehNate/npu-king-models/releases/download/models-v1/mmproj-Qwen3.5-0.8B-Q8_0.gguf",
            ),
        )
        val ALL = listOf(QWEN_TEXT, QWEN_MMPROJ)

        private val client: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.MINUTES)
                .writeTimeout(30, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }
    }

    val dir: File
        get() = File(context.getExternalFilesDir(null) ?: context.filesDir, "models").apply { mkdirs() }

    fun file(spec: ModelSpec): File = File(dir, spec.name)
    private fun marker(spec: ModelSpec): File = File(dir, spec.name + ".sha256.ok")

    fun state(spec: ModelSpec): ModelFileState {
        val f = file(spec)
        val exists = f.isFile
        val sizeOk = exists && f.length() == spec.sizeBytes
        val verified = sizeOk && marker(spec).isFile &&
            marker(spec).readText().trim().equals(spec.sha256, ignoreCase = true)
        return ModelFileState(spec, f, exists, sizeOk, verified)
    }

    fun verify(spec: ModelSpec): Boolean {
        val f = file(spec)
        if (!f.isFile || f.length() != spec.sizeBytes) return false
        if (!hasGgufMagic(f)) return false
        val sha = sha256File(f)
        if (!sha.equals(spec.sha256, ignoreCase = true)) return false
        writeMarker(spec, sha)
        return true
    }

    fun verifyAll(): Boolean = ALL.all { verify(it) }

    private fun hasGgufMagic(f: File): Boolean {
        if (f.length() < 4) return false
        val header = ByteArray(4)
        return try {
            f.inputStream().use { input ->
                if (input.read(header) != 4) return false
            }
            header[0] == 'G'.code.toByte() && header[1] == 'G'.code.toByte() &&
                header[2] == 'U'.code.toByte() && header[3] == 'F'.code.toByte()
        } catch (_: Exception) {
            false
        }
    }

    private fun sha256File(f: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(1024 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun writeMarker(spec: ModelSpec, sha: String) {
        dir.mkdirs()
        val tmp = File(dir, spec.name + ".sha256.tmp")
        tmp.writeText(sha + "\n")
        val target = marker(spec)
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            target.writeText(sha + "\n")
            tmp.delete()
        }
    }

    /**
     * Verify a model and self-correct a corrupt/mismatched file:
     * - existing valid file -> write marker, no download
     * - existing mismatched/wrong-size/non-GGUF file -> delete it and re-download
     *   automatically from the listed sources (Hugging Face then GitHub backup)
     * - missing file -> only downloaded when [allowDownloadIfMissing] is true
     */
    fun ensureModel(
        spec: ModelSpec,
        allowDownloadIfMissing: Boolean = true,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
        onMirror: (attempt: Int, total: Int) -> Unit = { _, _ -> },
        onStatus: (String) -> Unit = {},
    ): ModelRepairResult {
        dir.mkdirs()
        val target = file(spec)
        var hadExisting = target.isFile
        var repairReason = ""
        if (target.isFile) {
            if (target.length() == spec.sizeBytes && hasGgufMagic(target)) {
                onStatus("Verifying ${spec.name} (SHA-256)…")
                val sha = sha256File(target)
                if (sha.equals(spec.sha256, ignoreCase = true)) {
                    writeMarker(spec, sha)
                    return ModelRepairResult(true, installed = true, repaired = false, detail = "verified")
                }
                repairReason = "SHA-256 mismatch (got ${sha.take(16)}…)"
            } else if (target.length() != spec.sizeBytes) {
                repairReason = "size mismatch (got ${target.length()} expected ${spec.sizeBytes})"
            } else {
                repairReason = "invalid GGUF header"
            }
            // Self-heal: remove the corrupt file and any stale marker.
            target.delete()
            marker(spec).delete()
            onStatus("${spec.label}: $repairReason — repairing from backup…")
        }
        if (!hadExisting && !allowDownloadIfMissing) {
            return ModelRepairResult(false, installed = false, repaired = false, error = "${spec.label} is not installed. Download it first.")
        }
        val errors = ArrayList<String>()
        for (round in 1..2) {
            for ((index, url) in spec.urls.withIndex()) {
                onMirror((round - 1) * spec.urls.size + index + 1, spec.urls.size * 2)
                try {
                    downloadFrom(spec, url, onProgress, onStatus)
                    return ModelRepairResult(
                        ok = true,
                        installed = true,
                        repaired = hadExisting,
                        detail = if (hadExisting) "repaired and verified" else "downloaded and verified",
                    )
                } catch (e: Exception) {
                    if (e is InterruptedException || e is java.util.concurrent.CancellationException) throw e
                    marker(spec).delete()
                    File(dir, spec.name + ".part").delete()
                    errors += "${hostOf(url)}: ${e.message ?: e.javaClass.simpleName}"
                }
            }
        }
        val prefix = if (repairReason.isNotEmpty()) "repair failed after $repairReason; " else ""
        return ModelRepairResult(
            false,
            installed = false,
            repaired = false,
            error = "${prefix}all sources failed (${errors.joinToString("; ")})",
        )
    }

    /** Backwards-compatible blocking download; verifies and self-corrects. */
    @Deprecated("Use ensureModel")
    fun download(
        spec: ModelSpec,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
        onMirror: (attempt: Int, total: Int) -> Unit = { _, _ -> },
    ): Boolean {
        val res = ensureModel(spec, true, onProgress, onMirror)
        if (!res.ok) throw IllegalStateException(res.error)
        return true
    }

    private fun hostOf(url: String): String =
        runCatching { java.net.URI(url).host }.getOrNull() ?: url

    private fun downloadFrom(
        spec: ModelSpec,
        url: String,
        onProgress: (downloaded: Long, total: Long) -> Unit,
        onStatus: (String) -> Unit,
    ) {
        val target = file(spec)
        val part = File(dir, spec.name + ".part")
        marker(spec).delete()
        part.delete()
        onStatus("Downloading ${spec.name}…")
        val request = Request.Builder().url(url).header("User-Agent", "NPU-King/0.8.1").build()
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code} downloading ${spec.name}")
            val body = resp.body ?: throw IllegalStateException("empty response body")
            val total = body.contentLength().takeIf { it > 0 } ?: spec.sizeBytes
            var done = 0L
            var lastReport = 0L
            body.byteStream().use { input ->
                FileOutputStream(part).use { output ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        done += n
                        val now = System.currentTimeMillis()
                        if (now - lastReport > 250) {
                            lastReport = now
                            onProgress(done, total)
                        }
                    }
                    output.flush()
                    output.fd.sync()
                }
            }
            onProgress(done, total)
        }
        if (part.length() != spec.sizeBytes) {
            val got = part.length()
            part.delete()
            throw IllegalStateException("size mismatch: got $got expected ${spec.sizeBytes}")
        }
        if (!hasGgufMagic(part)) {
            part.delete()
            throw IllegalStateException("invalid GGUF header (downloaded file is not a model)")
        }
        onStatus("Verifying SHA-256 ${spec.name}…")
        if (!sha256File(part).equals(spec.sha256, ignoreCase = true)) {
            part.delete()
            throw IllegalStateException("SHA-256 mismatch for ${spec.name}")
        }
        if (target.exists()) target.delete()
        if (!part.renameTo(target)) {
            part.copyTo(target, overwrite = true)
            part.delete()
        }
        // Re-verify the final path before marking installed (catches truncated/moved files).
        if (target.length() != spec.sizeBytes || !sha256File(target).equals(spec.sha256, ignoreCase = true)) {
            target.delete()
            marker(spec).delete()
            throw IllegalStateException("final verification failed after move for ${spec.name}")
        }
        writeMarker(spec, spec.sha256)
    }
}
