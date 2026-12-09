package com.punk.aimpai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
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
    private val ITUNES_HOST = "itunes." + "apple.com"
    private val DEEZER_HOST = "api." + "deezer.com"
    private val http = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private fun extractEmbeddedCover(localPath: String): ByteArray? {
        if (localPath.isEmpty() || !File(localPath).exists()) return null
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(localPath)
            mmr.embeddedPicture
        } catch (_: Throwable) {
            null
        } finally {
            try { mmr.release() } catch (_: Throwable) {}
        }
    }

    private fun fetchOnlineCoverBytes(artist: String, title: String, eco: Boolean): ByteArray? {
        val q = URLEncoder.encode("$artist $title", "UTF-8")
        try {
            val itunesUrl = "https://$ITUNES_HOST/search?term=$q&entity=song&limit=1"
            val json = http.newCall(Request.Builder().url(itunesUrl).build()).execute().use {
                if (it.isSuccessful) it.body?.string() else null
            }
            val artUrl = json?.let {
                JSONObject(it).optJSONArray("results")?.optJSONObject(0)?.optString("artworkUrl100")
            }?.replace("100x100bb", if (eco) "250x250bb" else "600x600bb")
            if (!artUrl.isNullOrEmpty() && artUrl.startsWith("http")) {
                val b = http.newCall(Request.Builder().url(artUrl).build()).execute().use { r ->
                    if (r.isSuccessful) r.body?.bytes() else null
                }
                if (b != null && b.size > 500) return b
            }
        } catch (_: Exception) {}

        try {
            val dzUrl = "https://$DEEZER_HOST/search/track?q=$q&limit=1"
            val dzJson = http.newCall(Request.Builder().url(dzUrl).build()).execute().use {
                if (it.isSuccessful) it.body?.string() else null
            }
            val album = dzJson?.let {
                JSONObject(it).optJSONArray("data")?.optJSONObject(0)?.optJSONObject("album")
            }
            val coverUrl = if (eco) {
                album?.optString("cover_medium")?.takeIf { it.startsWith("http") }
                    ?: album?.optString("cover_big")?.takeIf { it.startsWith("http") }
            } else {
                album?.optString("cover_xl")?.takeIf { it.startsWith("http") }
                    ?: album?.optString("cover_big")?.takeIf { it.startsWith("http") }
                    ?: album?.optString("cover_medium")?.takeIf { it.startsWith("http") }
            }
            if (!coverUrl.isNullOrEmpty()) {
                val b = http.newCall(Request.Builder().url(coverUrl).build()).execute().use { r ->
                    if (r.isSuccessful) r.body?.bytes() else null
                }
                if (b != null && b.size > 500) return b
            }
        } catch (_: Exception) {}

        return null
    }

    suspend fun loadTrackCover(context: Context, track: LocalTrack, serverUrl: String?, token: String): Bitmap? = withContext(Dispatchers.IO) {
        val eco = EcoModeManager.isEcoActive(context)
        val dir = File(context.filesDir, "covers").apply { mkdirs() }
        val file = File(dir, "${track.id}.jpg")
        if (file.exists() && file.length() > 500L) {
            return@withContext BitmapFactory.decodeFile(file.absolutePath)
        }

        var bytes: ByteArray? = extractEmbeddedCover(track.localPath)

        if (bytes == null) {
            bytes = fetchOnlineCoverBytes(track.artist, track.title, eco)
        }

        val cleanUrl = serverUrl?.trim()?.trimEnd('/')
        if (bytes == null && !cleanUrl.isNullOrEmpty()) {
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

        if (bytes == null) return@withContext null
        try {
            val targetSz = if (eco) 250 else 400
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            var sample = 1
            while (opts.outWidth / (sample * 2) >= targetSz && opts.outHeight / (sample * 2) >= targetSz) sample *= 2
            val decOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decOpts) ?: return@withContext null
            val scaled = Bitmap.createScaledBitmap(bmp, targetSz, targetSz, true)
            if (scaled != bmp) bmp.recycle()
            FileOutputStream(file).use { out -> scaled.compress(Bitmap.CompressFormat.JPEG, if (eco) 78 else 88, out) }
            scaled
        } catch (_: Exception) { null }
    }
}
