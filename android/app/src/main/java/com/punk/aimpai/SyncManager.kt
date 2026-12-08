package com.punk.aimpai

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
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

    suspend fun syncTempWaveTracks(baseUrl: String, token: String) = withContext(Dispatchers.IO) {
        try {
            val cleanUrl = baseUrl.trim().trimEnd('/')
            val req = Request.Builder().url("$cleanUrl/api/sync/temp_manifest").addHeader("X-Sync-Token", token.trim()).build()
            val body = pingClient.newCall(req).execute().use { r -> if (r.isSuccessful) r.body?.string() else null } ?: return@withContext
            val arr = JSONObject(body).optJSONArray("tracks") ?: return@withContext
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                db.upsertMetadata(o.getInt("id"), o.getString("artist"), o.getString("title"), o.getString("file_name"), o.optDouble("taste_weight", 0.85).toFloat(), 0, null)
            }
        } catch (_: Exception) { }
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

            db.writableDatabase.execSQL("DELETE FROM tracks WHERE id >= 1000000 AND is_pinned = 0")
            val existingById = db.getAllTracks().associateBy { it.id }
            var replacedCount = 0
            for (i in 0 until tracksArr.length()) {
                val o = tracksArr.getJSONObject(i)
                val tid = o.getInt("id")
                val newFileName = o.getString("file_name")
                val pcMtime = o.optLong("mtime", 0L)
                val oldTr = existingById[tid]
                if (oldTr != null && oldTr.isDownloaded) {
                    val f = File(oldTr.localPath)
                    val isNewerOnPc = pcMtime > 0L && f.exists() && pcMtime > (f.lastModified() / 1000L) + 60L
                    if (!f.exists() || isNewerOnPc || (oldTr.fileName.isNotBlank() && oldTr.fileName != newFileName)) {
                        if (f.exists()) f.delete()
                        db.writableDatabase.execSQL("UPDATE tracks SET local_path = '' WHERE id = ?", arrayOf(tid))
                        replacedCount++
                    }
                }
                db.upsertMetadata(
                    tid, o.getString("artist"), o.getString("title"), newFileName,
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
                if (!pin) enforceCacheLimit(maxCacheMb)
                return@withContext target.absolutePath
            }
            null
        } catch (_: Exception) { null }
    }

    private fun publicDisplayName(track: LocalTrack): String {
        val raw = "${track.artist} - ${track.title}.mp3".replace(Regex("[\\\\/*?:\"<>|]"), "_")
        return raw.trim()
    }

    suspend fun exportTrackToPublicMusic(baseUrl: String?, token: String, track: LocalTrack): Boolean = withContext(Dispatchers.IO) {
        try {
            val cachedPath = if (track.isDownloaded) track.localPath
            else if (!baseUrl.isNullOrBlank()) downloadTrackToCache(baseUrl, token, track, pin = true, maxCacheMb = 999999)
            else null
            val src = cachedPath?.let { File(it) }?.takeIf { it.exists() } ?: return@withContext false
            val dispName = publicDisplayName(track)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                resolver.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Audio.Media._ID),
                    "${MediaStore.Audio.Media.DISPLAY_NAME} = ?", arrayOf(dispName), null)?.use { if (it.moveToFirst()) return@withContext true }
                val values = ContentValues().apply {
                    put(MediaStore.Audio.Media.DISPLAY_NAME, dispName)
                    put(MediaStore.Audio.Media.TITLE, track.title)
                    put(MediaStore.Audio.Media.ARTIST, track.artist)
                    put(MediaStore.Audio.Media.MIME_TYPE, "audio/mpeg")
                    put(MediaStore.Audio.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/AimpAI")
                    put(MediaStore.Audio.Media.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values) ?: return@withContext false
                resolver.openOutputStream(uri)?.use { out -> src.inputStream().use { inp -> inp.copyTo(out) } }
                values.clear(); values.put(MediaStore.Audio.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                true
            } else {
                val pubDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "AimpAI").apply { mkdirs() }
                src.copyTo(File(pubDir, dispName), overwrite = true)
                true
            }
        } catch (_: Exception) { false }
    }

    fun removeTrackFromPublicMusic(track: LocalTrack) {
        try {
            val dispName = publicDisplayName(track)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                resolver.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Audio.Media._ID),
                    "${MediaStore.Audio.Media.DISPLAY_NAME} = ?", arrayOf(dispName), null)?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getLong(0)
                        resolver.delete(ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id), null, null)
                    }
                }
            } else {
                val pubFile = File(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "AimpAI"), dispName)
                if (pubFile.exists()) pubFile.delete()
            }
        } catch (_: Exception) { }
    }

    suspend fun unlikeAndRemoveTrack(baseUrl: String?, token: String, track: LocalTrack) = withContext(Dispatchers.IO) {
        db.unpinAndDeleteCache(track.id)
        removeTrackFromPublicMusic(track)
        if (!baseUrl.isNullOrBlank()) sendFeedback(baseUrl, token, track.id, "unlike")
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

    suspend fun searchOnline(baseUrl: String?, token: String, query: String): List<OnlineSearchItem> = withContext(Dispatchers.IO) {
        if (baseUrl.isNullOrBlank()) return@withContext StandaloneFetcher.searchStandalone(client, query)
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
        } catch (_: Exception) { StandaloneFetcher.searchStandalone(client, query) }
    }

    suspend fun addAndDownloadOnlineTrack(baseUrl: String?, token: String, item: OnlineSearchItem, saveToMain: Boolean, maxCacheMb: Int): Int? = withContext(Dispatchers.IO) {
        if (baseUrl.isNullOrBlank()) return@withContext StandaloneFetcher.downloadStandalone(context, client, db, item, saveToMain)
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
        } catch (_: Exception) { StandaloneFetcher.downloadStandalone(context, client, db, item, saveToMain) }
    }

    suspend fun saveAllCollectionToCache(baseUrl: String, token: String, onProgress: (String) -> Unit) = withContext(Dispatchers.IO) {
        val list = db.getAllTracks().filter { it.isPinned && !it.isDownloaded }
        if (list.isEmpty()) { onProgress("Весь кэш коллекции на месте"); return@withContext }
        for ((idx, tr) in list.withIndex()) {
            onProgress("В кэш: ${idx + 1} / ${list.size}")
            downloadTrackToCache(baseUrl, token, tr, pin = true, maxCacheMb = 999999)
        }
        onProgress("Готово! Сохранено в кэш")
    }

    suspend fun downloadAllToPublicMusic(baseUrl: String?, token: String, onProgress: (String) -> Unit) = withContext(Dispatchers.IO) {
        val list = db.getAllTracks().filter { it.isPinned }
        if (list.isEmpty()) { onProgress("Коллекция пуста"); return@withContext }
        var ok = 0
        for ((idx, tr) in list.withIndex()) {
            onProgress("Скачивание в Music: ${idx + 1} / ${list.size}")
            if (exportTrackToPublicMusic(baseUrl, token, tr)) ok++
        }
        onProgress("Скачано в Music/AimpAI: $ok / ${list.size}")
    }

    suspend fun fetchDailyPlaylists(baseUrl: String, token: String, forceRebuild: Boolean = false): List<DailyPlaylistUi> = withContext(Dispatchers.IO) {
        try {
            val pending = OfflinePlaylistEngine.popPendingPlays(context)
            if (forceRebuild || pending.isNotEmpty()) {
                val payload = JSONObject().put("played_ids", org.json.JSONArray(pending)).toString()
                val postReq = Request.Builder().url("$baseUrl/api/playlists/rebuild")
                    .header("X-Sync-Token", token)
                    .post(payload.toRequestBody("application/json".toMediaType())).build()
                client.newCall(postReq).execute().close()
            }
            val req = Request.Builder().url("$baseUrl/api/playlists/daily")
                .header("X-Sync-Token", token).get().build()
            val body = client.newCall(req).execute().use { if (it.isSuccessful) it.body?.string() else null } ?: return@withContext emptyList()
            val arr = JSONObject(body).optJSONArray("playlists") ?: return@withContext emptyList()
            val result = mutableListOf<DailyPlaylistUi>()
            for (i in 0 until arr.length()) {
                val p = arr.getJSONObject(i)
                val tArr = p.optJSONArray("tracks") ?: continue
                val tList = mutableListOf<LocalTrack>()
                for (j in 0 until tArr.length()) {
                    val o = tArr.getJSONObject(j)
                    val id = o.getInt("id")
                    val art = o.optString("artist", "Unknown")
                    val tit = o.optString("title", "Track")
                    val fn = o.optString("file_name", "")
                    val w = o.optDouble("taste_weight", 1.0).toFloat()
                    db.upsertMetadata(id, art, tit, fn, w, 0, null)
                    db.getAllTracks().find { it.id == id }?.let { tList.add(it) }
                }
                result.add(DailyPlaylistUi(
                    slug = p.optString("slug"),
                    title = p.optString("title"),
                    subtitle = p.optString("subtitle"),
                    updatedAt = p.optString("updated_at"),
                    tracks = tList
                ))
            }
            if (result.isNotEmpty()) OfflinePlaylistEngine.saveCachedPlaylists(context, result)
            result
        } catch (_: Exception) {
            emptyList()
        }
    }
}

data class DailyPlaylistUi(
    val slug: String,
    val title: String,
    val subtitle: String,
    val updatedAt: String,
    val tracks: List<LocalTrack>
)
