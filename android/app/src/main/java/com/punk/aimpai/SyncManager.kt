package com.punk.aimpai

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

class SyncManager(private val context: Context, private val db: LocalDatabase) {

    private val client = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
    private val pingClient = OkHttpClient.Builder().connectTimeout(2, TimeUnit.SECONDS).readTimeout(2, TimeUnit.SECONDS).build()
    private val musicDir: File by lazy { File(context.filesDir, "music_library").apply { mkdirs() } }

    suspend fun resolveActiveUrl(localUrl: String, remoteUrl: String): String? = withContext(Dispatchers.IO) {
        for (raw in listOf(localUrl, remoteUrl)) {
            val u = raw.trim().trimEnd('/')
            if (u.isBlank()) continue
            try {
                pingClient.newCall(Request.Builder().url("$u/api/ping").build()).execute().use {
                    if (it.isSuccessful) return@withContext u
                }
            } catch (_: Exception) { }
        }
        null
    }

    suspend fun syncCatalogWithPc(baseUrl: String, token: String, onProgress: (String) -> Unit): Result<String> = withContext(Dispatchers.IO) {
        try {
            val cleanUrl = baseUrl.trim().trimEnd('/')
            onProgress("Загрузка каталога и векторов...")
            val req = Request.Builder().url("$cleanUrl/api/sync/manifest").addHeader("X-Sync-Token", token.trim()).build()
            val body = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext Result.failure(Exception("HTTP ${resp.code}"))
                resp.body?.string() ?: return@withContext Result.failure(Exception("Пустой ответ"))
            }
            val root = JSONObject(body)
            val tracksArr = root.getJSONArray("tracks")
            val disArr = root.getJSONArray("disliked")

            val disList = List(disArr.length()) { i ->
                val o = disArr.getJSONObject(i)
                DislikedTrack(o.optString("artist"), o.optString("title"), VectorUtils.decodeBase64ToFloatArray(o.optString("embedding_b64")))
            }
            db.replaceDislikedTracks(disList)

            db.writableDatabase.execSQL("DELETE FROM tracks WHERE id >= 1000000 AND local_path = ''")
            for (i in 0 until tracksArr.length()) {
                val o = tracksArr.getJSONObject(i)
                db.upsertMetadata(
                    o.getInt("id"), o.getString("artist"), o.getString("title"), o.getString("file_name"),
                    o.optDouble("taste_weight", 1.0).toFloat(), o.optInt("play_count", 0),
                    VectorUtils.decodeBase64ToFloatArray(o.optString("embedding_b64"))
                )
            }
            Result.success("Каталог обновлён: ${tracksArr.length()} треков")
        } catch (e: Exception) { Result.failure(e) }
    }

    suspend fun downloadTrackToCache(baseUrl: String, token: String, track: LocalTrack, pin: Boolean, maxCacheMb: Int): String? = withContext(Dispatchers.IO) {
        if (track.isDownloaded) {
            db.setTrackFile(track.id, track.localPath, if (pin) true else null)
            return@withContext track.localPath
        }
        try {
            val cleanUrl = baseUrl.trim().trimEnd('/')
            val req = Request.Builder().url("$cleanUrl/api/sync/track/${track.id}").addHeader("X-Sync-Token", token.trim()).build()
            val safeName = "${track.id}_${track.fileName.replace(Regex("[^a-zA-Zа-яА-Я0-9._ -]"), "_")}"
            val target = File(musicDir, safeName)
            val part = File(musicDir, "$safeName.part")
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful || resp.body == null) return@withContext null
                resp.body!!.byteStream().use { inp -> FileOutputStream(part).use { out -> inp.copyTo(out) } }
            }
            if (part.renameTo(target)) {
                db.setTrackFile(track.id, target.absolutePath, pin)
                enforceCacheLimit(maxCacheMb)
                return@withContext target.absolutePath
            }
            null
        } catch (_: Exception) { null }
    }

    fun getCacheStatsMb(): Pair<Int, Int> {
        var cachedBytes = 0L; var pinnedBytes = 0L
        for (t in db.getAllTracks()) {
            if (t.isDownloaded) {
                val len = File(t.localPath).length()
                if (t.isPinned) pinnedBytes += len else cachedBytes += len
            }
        }
        return (cachedBytes / (1024 * 1024)).toInt() to (pinnedBytes / (1024 * 1024)).toInt()
    }

    fun enforceCacheLimit(maxCacheMb: Int) {
        val unpinned = db.getAllTracks().filter { it.isDownloaded && !it.isPinned }.sortedBy { it.lastAccessed }
        var totalBytes = unpinned.sumOf { File(it.localPath).length() }
        val maxBytes = maxCacheMb.toLong() * 1024L * 1024L
        for (tr in unpinned) {
            if (totalBytes <= maxBytes) break
            val len = File(tr.localPath).length()
            db.removeLocalFileOnly(tr.id)
            totalBytes -= len
        }
    }

    suspend fun sendFeedback(baseUrl: String, token: String, trackId: Int, action: String) = withContext(Dispatchers.IO) {
        try {
            val cleanUrl = baseUrl.trim().trimEnd('/')
            val body = JSONObject().put("track_id", trackId).put("action", action).toString()
            val req = Request.Builder().url("$cleanUrl/api/feedback").addHeader("X-Sync-Token", token.trim())
                .post(body.toRequestBody("application/json".toMediaType())).build()
            pingClient.newCall(req).execute().close()
        } catch (_: Exception) { }
    }

    suspend fun fetchAiWave(
        baseUrl: String, token: String, mode: String, seedTrackId: Int?,
        likedIds: Set<Int>, dislikedIds: Set<Int>, recentIds: Set<Int>
    ): Result<Pair<String, List<Int>>> = withContext(Dispatchers.IO) {
        try {
            val cleanUrl = baseUrl.trim().trimEnd('/')
            val payload = JSONObject().apply {
                put("mode", mode)
                if (seedTrackId != null) put("seed_track_id", seedTrackId)
                put("liked_ids", JSONArray(likedIds.toList()))
                put("disliked_ids", JSONArray(dislikedIds.toList()))
                put("recent_ids", JSONArray(recentIds.toList()))
                put("limit", 45)
            }.toString()
            val req = Request.Builder().url("$cleanUrl/api/wave/recommend").addHeader("X-Sync-Token", token.trim())
                .post(payload.toRequestBody("application/json".toMediaType())).build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext Result.failure(Exception("HTTP ${resp.code}"))
                val root = JSONObject(resp.body?.string() ?: "{}")
                val label = root.optString("label", "ИИ-волна")
                val arr = root.optJSONArray("track_ids") ?: JSONArray()
                Result.success(label to List(arr.length()) { arr.getInt(it) })
            }
        } catch (e: Exception) { Result.failure(e) }
    }
}
