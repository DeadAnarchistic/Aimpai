package com.punk.aimpai

import android.util.Base64
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class LocalTrack(
    val id: Int,
    val artist: String,
    val title: String,
    val fileName: String,
    val localPath: String,
    val tasteWeight: Float,
    val playCount: Int,
    val embedding: FloatArray?
)

data class DislikedTrack(
    val artist: String,
    val title: String,
    val embedding: FloatArray?
)

object VectorUtils {
    fun decodeBase64ToFloatArray(b64: String?): FloatArray? {
        if (b64.isNullOrBlank()) return null
        return try {
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            bytesToFloatArray(bytes)
        } catch (e: Exception) {
            null
        }
    }

    fun bytesToFloatArray(bytes: ByteArray?): FloatArray? {
        if (bytes == null || bytes.size < 4) return null
        val floatCount = bytes.size / 4
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(floatCount) { buffer.float }
    }

    fun floatArrayToBytes(floats: FloatArray?): ByteArray? {
        if (floats == null || floats.isEmpty()) return null
        val buffer = ByteBuffer.allocate(floats.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (f in floats) {
            buffer.putFloat(f)
        }
        return buffer.array()
    }
}
