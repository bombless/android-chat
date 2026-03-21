package com.openclaw.androidchat.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

data class EncodedImage(
    val mimeType: String,
    val base64Data: String
) {
    val dataUri: String = "data:$mimeType;base64,$base64Data"
}

object ImageEncoding {
    private const val MAX_EDGE = 1536

    suspend fun encodeForModel(context: Context, uri: Uri): EncodedImage = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val rawBytes = resolver.openInputStream(uri)?.use { it.readBytes() }
            ?: error("无法读取图片")

        val compressed = compressIfNeeded(rawBytes)
        val encoded = Base64.encodeToString(compressed, Base64.NO_WRAP)

        EncodedImage(
            // We re-encode every image as JPEG for payload size and compatibility.
            mimeType = "image/jpeg",
            base64Data = encoded
        )
    }

    private fun compressIfNeeded(bytes: ByteArray): ByteArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)

        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) {
            return bytes
        }

        val maxDimension = maxOf(width, height)
        val sampleSize = if (maxDimension > MAX_EDGE) {
            Integer.highestOneBit((maxDimension / MAX_EDGE).coerceAtLeast(1))
        } else {
            1
        }

        val decoded = BitmapFactory.decodeByteArray(
            bytes,
            0,
            bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sampleSize }
        ) ?: return bytes

        val output = ByteArrayOutputStream()
        decoded.compress(Bitmap.CompressFormat.JPEG, 85, output)
        decoded.recycle()
        return output.toByteArray()
    }
}
