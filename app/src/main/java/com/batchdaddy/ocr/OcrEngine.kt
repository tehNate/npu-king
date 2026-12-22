package com.batchdaddy.ocr

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class OcrResult(
    val text: String,
    val blocks: Int,
    val lines: Int,
    val latencyMs: Double,
)

/**
 * On-device ML Kit Text Recognition v2 (bundled Latin model, offline).
 * No image data leaves the phone.
 */
object OcrEngine {
    suspend fun recognize(bitmap: Bitmap): OcrResult {
        val start = System.nanoTime()
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        try {
            val image = InputImage.fromBitmap(bitmap, 0)
            val text = suspendCancellableCoroutine { cont ->
                recognizer.process(image)
                    .addOnSuccessListener { result -> if (cont.isActive) cont.resume(result) }
                    .addOnFailureListener { e -> if (cont.isActive) cont.resumeWithException(e) }
            }
            val lines = text.textBlocks.sumOf { it.lines.size }
            return OcrResult(
                text = text.text.trim(),
                blocks = text.textBlocks.size,
                lines = lines,
                latencyMs = (System.nanoTime() - start) / 1_000_000.0,
            )
        } finally {
            try { recognizer.close() } catch (_: Exception) {}
        }
    }
}
