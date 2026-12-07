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

    suspend fun resolveActiveUrl(localUrl: String, remoteUrl: String): Pair<String, Boolean>? = withContext(Dispatchers.IO) {
        for (raw in listOf(localUrl, remoteUrl)) {
            val u = raw.trim().trimEnd('/')
            if (u.isBlank()) continue
            try {
                pingClient.newCall(Request.Builder().url("$u/api/ping").build()).execute().use { r ->
                    if (r.isSuccessful) {
                        val eng = JSONObject(r.body?.string() ?: "{}").optBoolean("engine_running", false)
                        return@withContext (u to eng)
                    }
                }
            } catch (_: Exception) { }
        }
        null
    }

    suspend fun setAiEngineState(baseUrl: String, token: String, enable: Boolean): Boolean = withContext(Dispatchers.IO) {
        try {
            val u = baseUrl.trim().trimEnd('/')
            val ep = if (enable) "start" else "stop"
            val req = Request.Builder().url("$u/api/engine/$ep").addHeader("X-Sync-Token", token.trim())
                .post("{}".toRequestBody("application/json".toMediaType())).build()
            pingClient.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return@withContext false
                JSONObject(r.body?.string() ?: "{}").optBoolean("engine_running", enable)
            }
        } catch (_: Exception) { false }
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

    suspend fun searchOnline(baseUrl: String, token: String, query: String): List<OnlineSearchItem> = withContext(Dispatchers.IO) {
        try {
            val cleanUrl = baseUrl.trim().trimEnd('/')
            val enc = java.net.URLEncoder.encode(query.trim(), "UTF-8")
            val req = Request.Builder().url("$cleanUrl/api/search?q=$enc").addHeader("X-Sync-Token", token.trim()).build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext emptyList()
                val arr = JSONObject(resp.body?.string() ?: "{}").optJSONArray("results") ?: JSONArray()
                List(arr.length()) { i ->
                    val o = arr.getJSONObject(i)
                    OnlineSearchItem(o.optString("artist"), o.optString("title"), o.optString("duration"))
                }
            }
        } catch (_: Exception) { emptyList() }
    }

    suspend fun addAndDownloadOnlineTrack(baseUrl: String, token: String, item: OnlineSearchItem, saveToMain: Boolean, maxCacheMb: Int): Int? = withContext(Dispatchers.IO) {
        try {
            val cleanUrl = baseUrl.trim().trimEnd('/')
            val payload = JSONObject().put("artist", item.artist).put("title", item.title).put("save_to_main", saveToMain).toString()
            val req = Request.Builder().url("$cleanUrl/api/search/add").addHeader("X-Sync-Token", token.trim())
                .post(payload.toRequestBody("application/json".toMediaType())).build()
            val trackId = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                JSONObject(resp.body?.string() ?: "{}").optInt("track_id", -1)
            }
            if (trackId <= 0) return@withContext null
            syncCatalogWithPc(cleanUrl, token) { }
            val localTr = db.getAllTracks().find { it.id == trackId } ?: return@withContext null
            downloadTrackToCache(cleanUrl, token, localTr, pin = saveToMain, maxCacheMb = maxCacheMb)
            trackId
        } catch (_: Exception) { null }
    }


    suspend fun downloadAllLibrary(baseUrl: String, token: String, onProgress: (String) -> Unit) = withContext(Dispatchers.IO) {
        val list = db.getAllTracks().filter { it.id < 1_000_000 && !it.isDownloaded }
        if (list.isEmpty()) { onProgress("Вся коллекция уже скачана"); return@withContext }
        for ((idx, tr) in list.withIndex()) {
            onProgress("Скачивание: ${idx + 1} / ${list.size}")
            downloadTrackToCache(baseUrl, token, tr, pin = true, maxCacheMb = 999999)
        }
        onProgress("Готово! Вся коллекция в офлайне")
    }

}
