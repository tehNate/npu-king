package com.batchdaddy.ocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max

data class PreparedImage(val file: File, val width: Int, val height: Int, val bytes: Long)

object ImagePrep {
    /** Decode a content URI, downscale to maxDim, save as JPEG for OCR + Qwen vision. */
    fun fromUri(context: Context, uri: Uri, maxDim: Int = 2048): PreparedImage {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IllegalArgumentException("Unsupported image")
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / sample > maxDim) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            ?: throw IllegalArgumentException("Unable to decode image")
        return save(context, bitmap)
    }

    fun fromBitmap(context: Context, bitmap: Bitmap, maxDim: Int = 2048): PreparedImage {
        val scaled = if (max(bitmap.width, bitmap.height) > maxDim) {
            val scale = maxDim.toFloat() / max(bitmap.width, bitmap.height)
            Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1), (bitmap.height * scale).toInt().coerceAtLeast(1), true)
        } else bitmap
        return save(context, scaled)
    }

    private fun save(context: Context, bitmap: Bitmap): PreparedImage {
        val dir = File(context.cacheDir, "ocr").apply { mkdirs() }
        val file = File(dir, "image-${System.currentTimeMillis()}.jpg")
        FileOutputStream(file).use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out) }
        return PreparedImage(file, bitmap.width, bitmap.height, file.length())
    }
}
