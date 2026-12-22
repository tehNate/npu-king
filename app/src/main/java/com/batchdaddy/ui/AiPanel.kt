package com.batchdaddy.ui

import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.batchdaddy.Prefs
import com.batchdaddy.llm.ModelFileState
import com.batchdaddy.llm.ModelManager
import com.batchdaddy.llm.ModelSpec
import com.batchdaddy.llm.QwenEngine
import com.batchdaddy.ocr.ImagePrep
import com.batchdaddy.ocr.OcrEngine
import com.batchdaddy.ocr.PreparedImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale

private val AiGold = Color(0xFFF5C518)
private val AiDim = Color(0xFF8B949E)
private val AiCard = Color(0xFF161B22)
private val AiRed = Color(0xFFF85149)
private val AiGreen = Color(0xFF3FB950)

private fun updateAiReport(prefs: Prefs, block: (JSONObject) -> Unit) {
    val root = try {
        JSONObject(prefs.aiReportJson.ifBlank { "{}" })
    } catch (_: Exception) {
        JSONObject()
    }
    block(root)
    prefs.aiReportJson = root.toString()
}

private suspend fun loadQwenIfNeeded(manager: ModelManager, engine: QwenEngine, needVision: Boolean): String {
    val textState = manager.state(ModelManager.QWEN_TEXT)
    if (!textState.verified) {
        return "Qwen text model missing or unverified. Download it or side-load and tap Verify."
    }
    val mmState = manager.state(ModelManager.QWEN_MMPROJ)
    val mmPath = if (needVision) {
        if (!mmState.verified) return "Vision projector missing or unverified. Download it or side-load and tap Verify."
        mmState.file.absolutePath
    } else {
        ""
    }
    if (engine.isLoaded && (!needVision || engine.visionAvailable)) return ""
    val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
    val info = withContext(Dispatchers.IO) {
        engine.load(textState.file.absolutePath, mmPath, 4096, threads, 512)
    }
    return if (info.ok) "" else info.error
}

private fun cleanQwenText(raw: String): String =
    raw.replace(Regex("(?s)<think>.*?</think>\\s*"), "").trim()

private fun modelStateText(state: ModelFileState): String = when {
    state.verified -> "verified"
    state.exists && state.sizeOk -> "size ok, not verified"
    state.exists -> "incomplete (${state.file.length()} B)"
    else -> "missing"
}

private fun fmtMb(bytes: Long): String = String.format(Locale.US, "%.1f MB", bytes / 1048576.0)

@Composable
fun OcrQwenPanel(prefs: Prefs) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val manager = remember { ModelManager(context) }
    val engine = remember { QwenEngine() }
    val handler = remember { Handler(Looper.getMainLooper()) }

    var modelStatus by remember { mutableStateOf("Checking models…") }
    var downloading by remember { mutableStateOf("") }
    var verifying by remember { mutableStateOf(false) }
    var prepared by remember { mutableStateOf<PreparedImage?>(null) }
    var imageInfo by remember { mutableStateOf("") }
    var ocrText by remember { mutableStateOf("") }
    var ocrInfo by remember { mutableStateOf("") }
    var ocrRunning by remember { mutableStateOf(false) }
    var prompt by remember { mutableStateOf("") }
    var qwenOutput by remember { mutableStateOf("") }
    var qwenStats by remember { mutableStateOf("") }
    var qwenRunning by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }

    fun refreshModelStatus() {
        val t = manager.state(ModelManager.QWEN_TEXT)
        val m = manager.state(ModelManager.QWEN_MMPROJ)
        val loaded = try { engine.isLoaded } catch (_: Throwable) { false }
        val vision = try { engine.visionAvailable } catch (_: Throwable) { false }
        modelStatus = "Text: ${modelStateText(t)} · Projector: ${modelStateText(m)} · loaded=$loaded vision=$vision · backend=${engine.backend}"
    }

    LaunchedEffect(Unit) { refreshModelStatus() }

    fun runOcr(img: PreparedImage) {
        scope.launch {
            ocrRunning = true
            error = ""
            try {
                val result = withContext(Dispatchers.Default) {
                    val bmp = BitmapFactory.decodeFile(img.file.absolutePath)
                        ?: throw IllegalStateException("decode failed")
                    try {
                        OcrEngine.recognize(bmp)
                    } finally {
                        bmp.recycle()
                    }
                }
                ocrText = result.text
                ocrInfo = "ML Kit OCR · ${result.blocks} blocks · ${result.lines} lines · " +
                    "${String.format(Locale.US, "%.0f", result.latencyMs)} ms"
                updateAiReport(prefs) { root ->
                    root.put(
                        "ocr",
                        JSONObject()
                            .put("engine", "mlkit-text-recognition-v2-latin")
                            .put("image_width", img.width)
                            .put("image_height", img.height)
                            .put("image_bytes", img.bytes)
                            .put("blocks", result.blocks)
                            .put("lines", result.lines)
                            .put("latency_ms", result.latencyMs)
                            .put("chars", result.text.length),
                    )
                }
            } catch (e: Exception) {
                error = "OCR failed: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                ocrRunning = false
            }
        }
    }

    val pickLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                error = ""
                try {
                    val img = withContext(Dispatchers.IO) { ImagePrep.fromUri(context, uri) }
                    prepared = img
                    imageInfo = "Image ${img.width}×${img.height} · ${fmtMb(img.bytes)}"
                    runOcr(img)
                } catch (e: Exception) {
                    error = "Image load failed: ${e.message ?: e.javaClass.simpleName}"
                }
            }
        }
    }
    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicturePreview()) { bmp ->
        if (bmp != null) {
            scope.launch {
                error = ""
                try {
                    val img = withContext(Dispatchers.IO) { ImagePrep.fromBitmap(context, bmp) }
                    prepared = img
                    imageInfo = "Photo ${img.width}×${img.height} · ${fmtMb(img.bytes)}"
                    runOcr(img)
                } catch (e: Exception) {
                    error = "Photo failed: ${e.message ?: e.javaClass.simpleName}"
                }
            }
        }
    }

    fun downloadModel(spec: ModelSpec) {
        if (downloading.isNotBlank()) return
        downloading = spec.name
        error = ""
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    manager.download(
                        spec,
                        onProgress = { done, total ->
                            val pct = if (total > 0) (done * 100L / total) else 0L
                            handler.post {
                                modelStatus = "Downloading ${spec.label}: $pct% (${fmtMb(done)} / ${fmtMb(total)})"
                            }
                        },
                        onMirror = { attempt, total ->
                            handler.post {
                                modelStatus = if (total > 1) {
                                    "Downloading ${spec.label} (source $attempt/$total)…"
                                } else {
                                    "Downloading ${spec.label}…"
                                }
                            }
                        },
                    )
                }
                refreshModelStatus()
            } catch (e: Exception) {
                error = "Download failed: ${e.message ?: e.javaClass.simpleName}"
                refreshModelStatus()
            } finally {
                downloading = ""
            }
        }
    }

    fun verifyModels() {
        if (verifying) return
        verifying = true
        error = ""
        scope.launch {
            try {
                val ok = withContext(Dispatchers.IO) { manager.verifyAll() }
                if (!ok) error = "One or more model files failed SHA-256 verification."
            } catch (e: Exception) {
                error = "Verify failed: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                verifying = false
                refreshModelStatus()
            }
        }
    }

    fun runQwen(mode: String) {
        if (qwenRunning) return
        scope.launch {
            qwenRunning = true
            error = ""
            qwenOutput = ""
            qwenStats = "Loading model / running…"
            try {
                val withImage = mode == "vision"
                val cleanup = mode == "cleanup"
                val img = prepared
                if (withImage && img == null) throw IllegalStateException("Pick or take an image first")
                if (cleanup && ocrText.isBlank()) throw IllegalStateException("Run ML Kit OCR first")
                val userPrompt = when {
                    cleanup ->
                        "Clean up the following OCR text. Fix obvious OCR mistakes, keep the original " +
                            "wording and language, preserve line breaks where useful, and return only the " +
                            "cleaned text.\n\n$ocrText"
                    withImage ->
                        prompt.trim().ifBlank {
                            "Read all text in this image and return only the text. Preserve line breaks."
                        }
                    else ->
                        prompt.trim().ifBlank { throw IllegalStateException("Enter a prompt") }
                }.take(12000)

                val loadErr = loadQwenIfNeeded(manager, engine, withImage)
                if (loadErr.isNotEmpty()) throw IllegalStateException(loadErr)

                val result = withContext(Dispatchers.Default) {
                    engine.generate(
                        prompt = userPrompt,
                        systemPrompt = "You are a concise on-device assistant. Follow the user's instructions exactly.",
                        maxTokens = 256,
                        temperature = 0.3f,
                        topP = 0.9f,
                        withImage = withImage,
                        imagePath = if (withImage) img!!.file.absolutePath else "",
                    )
                }
                if (!result.ok) throw IllegalStateException(result.error)
                val cleaned = cleanQwenText(result.text)
                qwenOutput = cleaned
                qwenStats = "${result.backend} backend · ${result.generatedTokens} tokens · " +
                    "${String.format(Locale.US, "%.2f", result.tokensPerSec)} tok/s · " +
                    "prompt ${String.format(Locale.US, "%.0f", result.promptMs)} ms · " +
                    "gen ${String.format(Locale.US, "%.0f", result.genMs)} ms" +
                    if (result.vision) " · image" else ""
                updateAiReport(prefs) { root ->
                    root.put(
                        "qwen",
                        JSONObject()
                            .put("mode", mode)
                            .put("model", ModelManager.QWEN_TEXT.name)
                            .put("model_sha256", ModelManager.QWEN_TEXT.sha256)
                            .put("backend", result.backend)
                            .put("vision", result.vision)
                            .put("prompt_tokens", result.promptTokens)
                            .put("generated_tokens", result.generatedTokens)
                            .put("prompt_ms", result.promptMs)
                            .put("gen_ms", result.genMs)
                            .put("tokens_per_sec", result.tokensPerSec)
                            .put("output_chars", cleaned.length)
                            .put("text_preview", cleaned.take(500)),
                    )
                }
                refreshModelStatus()
            } catch (e: Exception) {
                qwenOutput = ""
                qwenStats = ""
                error = "Qwen failed: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                qwenRunning = false
            }
        }
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = AiCard),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text("OCR + Qwen 3.5-0.8B", fontWeight = FontWeight.Bold, fontSize = 17.sp, color = Color.White)
            Text(
                "ML Kit OCR (offline) and Qwen3.5-0.8B via llama.cpp on CPU. " +
                    "No NPU acceleration or NPU claim is made for Qwen.",
                color = AiDim,
                fontSize = 11.sp,
            )
            Spacer(Modifier.height(8.dp))
            Text(modelStatus, color = AiDim, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
            Text("Models: ${manager.dir.absolutePath}", color = AiDim, fontSize = 10.sp)
            Spacer(Modifier.height(8.dp))

            Button(
                onClick = { downloadModel(ModelManager.QWEN_TEXT) },
                enabled = downloading.isBlank() && !qwenRunning,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = AiGold, contentColor = Color.Black),
            ) { Text("Download Qwen3.5-0.8B text (563 MB)") }
            Spacer(Modifier.height(6.dp))
            OutlinedButton(
                onClick = { downloadModel(ModelManager.QWEN_MMPROJ) },
                enabled = downloading.isBlank() && !qwenRunning,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Download vision projector (116 MB)") }
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { verifyModels() },
                    enabled = !verifying && downloading.isBlank(),
                    modifier = Modifier.weight(1f),
                ) { Text(if (verifying) "Verifying…" else "Verify files") }
                OutlinedButton(
                    onClick = { pickLauncher.launch("image/*") },
                    enabled = !ocrRunning && !qwenRunning,
                    modifier = Modifier.weight(1f),
                ) { Text("Pick image") }
            }
            Spacer(Modifier.height(6.dp))
            OutlinedButton(
                onClick = { cameraLauncher.launch(null) },
                enabled = !ocrRunning && !qwenRunning,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Take photo") }
            if (imageInfo.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(imageInfo, color = AiDim, fontSize = 11.sp)
            }
            if (ocrRunning) {
                Spacer(Modifier.height(6.dp))
                Text("Running ML Kit OCR…", color = AiGold, fontSize = 12.sp)
            }
            if (ocrInfo.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(ocrInfo, color = AiGreen, fontSize = 11.sp)
            }
            if (ocrText.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text("OCR text (${ocrText.length} chars)", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                Text(
                    ocrText.take(4000) + if (ocrText.length > 4000) "\n…" else "",
                    color = Color(0xFFC9D1D9),
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }

            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = prompt,
                onValueChange = { prompt = it },
                label = { Text("Qwen prompt (optional for OCR cleanup / vision)") },
                modifier = Modifier.fillMaxWidth(),
                maxLines = 4,
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { runQwen("cleanup") },
                    enabled = !qwenRunning && !ocrRunning && ocrText.isNotBlank() && downloading.isBlank(),
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(containerColor = AiGold, contentColor = Color.Black),
                ) { Text("OCR cleanup", fontSize = 12.sp) }
                Button(
                    onClick = { runQwen("text") },
                    enabled = !qwenRunning && !ocrRunning && prompt.isNotBlank() && downloading.isBlank(),
                    modifier = Modifier.weight(1f),
                ) { Text("Ask Qwen", fontSize = 12.sp) }
            }
            Spacer(Modifier.height(6.dp))
            OutlinedButton(
                onClick = { runQwen("vision") },
                enabled = !qwenRunning && !ocrRunning && prepared != null && downloading.isBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Qwen vision OCR on image") }
            if (qwenRunning) {
                Spacer(Modifier.height(6.dp))
                Text(qwenStats.ifBlank { "Running…" }, color = AiGold, fontSize = 12.sp)
            } else if (qwenStats.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(qwenStats, color = AiDim, fontSize = 11.sp)
            }
            if (qwenOutput.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text("Qwen output", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                Text(
                    qwenOutput,
                    color = Color(0xFFC9D1D9),
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
            if (error.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(error, color = AiRed, fontSize = 12.sp)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "Model files are not bundled in the APK. For adb side-load, copy the two GGUF files to " +
                    "the Models path above, then tap Verify files.",
                color = AiDim,
                fontSize = 10.sp,
            )
        }
    }
}
