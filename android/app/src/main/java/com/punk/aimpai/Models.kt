package com.punk.aimpai

import android.util.Base64
import java.io.File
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
    val embedding: FloatArray?,
    val isPinned: Boolean = false,
    val lastAccessed: Long = 0L
) {
    val isDownloaded: Boolean
        get() = localPath.isNotEmpty() && File(localPath).exists()
}

data class OnlineSearchItem(val artist: String, val title: String, val duration: String)

data class DislikedTrack(
    val artist: String,
    val title: String,
    val embedding: FloatArray?
)

object VectorUtils {
    fun decodeBase64ToFloatArray(b64: String?): FloatArray? {
        if (b64.isNullOrBlank()) return null
        return try {
            bytesToFloatArray(Base64.decode(b64, Base64.DEFAULT))
        } catch (_: Exception) { null }
    }

    fun bytesToFloatArray(bytes: ByteArray?): FloatArray? {
        if (bytes == null || bytes.size < 4) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(bytes.size / 4) { buf.float }
    }

    fun floatArrayToBytes(floats: FloatArray?): ByteArray? {
        if (floats == null || floats.isEmpty()) return null
        val buf = ByteBuffer.allocate(floats.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (f in floats) buf.putFloat(f)
        return buf.array()
    }
}
