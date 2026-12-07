package com.punk.aimpai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

object CoverLoader {
    private val http = OkHttpClient.Builder().connectTimeout(6, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).build()

    suspend fun loadTrackCover(context: Context, track: LocalTrack, serverUrl: String?, token: String): Bitmap? = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, "covers").apply { mkdirs() }
        val file = File(dir, "${track.id}.jpg")
        if (file.exists() && file.length() > 100L) {
            return@withContext BitmapFactory.decodeFile(file.absolutePath)
        }
        val cleanUrl = serverUrl?.trim()?.trimEnd('/') ?: return@withContext null
        try {
            val a = URLEncoder.encode(track.artist, "UTF-8")
            val t = URLEncoder.encode(track.title, "UTF-8")
            val metaReq = Request.Builder().url("$cleanUrl/api/cover?artist=$a&title=$t").addHeader("X-Sync-Token", token.trim()).build()
            val imgUrl = http.newCall(metaReq).execute().use { r ->
                if (!r.isSuccessful) "" else JSONObject(r.body?.string() ?: "{}").optString("cover_url", "")
            }
            if (imgUrl.isBlank()) return@withContext null

            val bytes = http.newCall(Request.Builder().url(imgUrl).build()).execute().use { r ->
                if (r.isSuccessful) r.body?.bytes() else null
            } ?: return@withContext null

            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@withContext null
            val scaled = Bitmap.createScaledBitmap(bmp, 300, 300, true)
            FileOutputStream(file).use { out -> scaled.compress(Bitmap.CompressFormat.JPEG, 82, out) }
            scaled
        } catch (_: Exception) { null }
    }
}
