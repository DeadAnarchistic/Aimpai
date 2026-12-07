package com.punk.aimpai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

object CoverLoader {
    private val http = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()

    suspend fun loadTrackCover(context: Context, track: LocalTrack, serverUrl: String?, token: String): Bitmap? = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, "covers").apply { mkdirs() }
        val file = File(dir, "${track.id}.jpg")
        if (file.exists() && file.length() > 500L) {
            return@withContext BitmapFactory.decodeFile(file.absolutePath)
        }
        var bytes: ByteArray? = null
        val cleanUrl = serverUrl?.trim()?.trimEnd('/')
        if (!cleanUrl.isNullOrEmpty()) {
            try {
                val builtUrl = Uri.parse(cleanUrl).buildUpon()
                    .appendPath("api").appendPath("cover").appendPath("image")
                    .appendQueryParameter("artist", track.artist)
                    .appendQueryParameter("title", track.title)
                    .build().toString()
                val req = Request.Builder().url(builtUrl).addHeader("X-Sync-Token", token.trim()).build()
                bytes = http.newCall(req).execute().use { r -> if (r.isSuccessful) r.body?.bytes() else null }
            } catch (_: Exception) {}
        }
        if (bytes == null) {
            try {
                val itunesUri = Uri.Builder().scheme("https").authority("https://apple.com").appendPath("search")
                    .appendQueryParameter("term", "${track.artist} ${track.title}")
                    .appendQueryParameter("entity", "song").appendQueryParameter("limit", "1").build().toString()
                val json = http.newCall(Request.Builder().url(itunesUri).build()).execute().use { if (it.isSuccessful) it.body?.string() else null }
                val artUrl = json?.let { JSONObject(it).optJSONArray("results")?.optJSONObject(0)?.optString("artworkUrl100") }
                    ?.replace("100x100bb", "600x600bb")
                if (!artUrl.isNullOrEmpty() && artUrl.startsWith("http")) {
                    bytes = http.newCall(Request.Builder().url(artUrl).build()).execute().use { r -> if (r.isSuccessful) r.body?.bytes() else null }
                }
            } catch (_: Exception) {}
        }
        if (bytes == null) return@withContext null
        try {
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@withContext null
            val scaled = Bitmap.createScaledBitmap(bmp, 300, 300, true)
            FileOutputStream(file).use { out -> scaled.compress(Bitmap.CompressFormat.JPEG, 85, out) }
            scaled
        } catch (_: Exception) { null }
    }
}
