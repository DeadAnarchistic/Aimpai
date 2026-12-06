package com.punk.aimpai

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

class SyncManager(private val context: Context, private val db: LocalDatabase) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private val musicDir: File by lazy {
        File(context.filesDir, "music_library").apply { mkdirs() }
    }

    suspend fun syncWithPc(
        baseUrl: String,
        token: String,
        onProgress: (String) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val cleanUrl = baseUrl.trim().trimEnd('/')
            onProgress("Подключение к ПК...")

            val manifestReq = Request.Builder()
                .url("$cleanUrl/api/sync/manifest")
                .addHeader("X-Sync-Token", token.trim())
                .build()

            val manifestJson = client.newCall(manifestReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(Exception("Ошибка сервера: HTTP ${resp.code}"))
                }
                resp.body?.string() ?: return@withContext Result.failure(Exception("Пустой ответ от сервера"))
            }

            val root = JSONObject(manifestJson)
            val tracksArray = root.getJSONArray("tracks")
            val dislikedArray = root.getJSONArray("disliked")

            val dislikedList = mutableListOf<DislikedTrack>()
            for (i in 0 until dislikedArray.length()) {
                val obj = dislikedArray.getJSONObject(i)
                dislikedList.add(
                    DislikedTrack(
                        artist = obj.optString("artist", ""),
                        title = obj.optString("title", ""),
                        embedding = VectorUtils.decodeBase64ToFloatArray(obj.optString("embedding_b64", ""))
                    )
                )
            }
            db.replaceDislikedTracks(dislikedList)

            val remoteIds = mutableSetOf<Int>()
            val existingLocal = db.getAllTracks().associateBy { it.id }
            var downloadedCount = 0
            var updatedMetaCount = 0
            val toDownload = mutableListOf<JSONObject>()

            for (i in 0 until tracksArray.length()) {
                val obj = tracksArray.getJSONObject(i)
                val id = obj.getInt("id")
                remoteIds.add(id)

                val localItem = existingLocal[id]
                val emb = VectorUtils.decodeBase64ToFloatArray(obj.optString("embedding_b64", ""))
                val weight = obj.optDouble("taste_weight", 1.0).toFloat()
                val pcount = obj.optInt("play_count", 0)

                if (localItem != null && File(localItem.localPath).exists()) {
                    db.updateTrackMetadataOnly(id, weight, pcount, emb)
                    updatedMetaCount++
                } else {
                    toDownload.add(obj)
                }
            }

            for ((localId, localTrack) in existingLocal) {
                if (localId !in remoteIds) {
                    File(localTrack.localPath).delete()
                    db.deleteTrackById(localId)
                }
            }

            for ((idx, obj) in toDownload.withIndex()) {
                val id = obj.getInt("id")
                val artist = obj.getString("artist")
                val title = obj.getString("title")
                val fileName = obj.getString("file_name")
                val weight = obj.optDouble("taste_weight", 1.0).toFloat()
                val pcount = obj.optInt("play_count", 0)
                val emb = VectorUtils.decodeBase64ToFloatArray(obj.optString("embedding_b64", ""))

                onProgress("Скачивание ${idx + 1}/${toDownload.size}: $artist - $title")

                val trackReq = Request.Builder()
                    .url("$cleanUrl/api/sync/track/$id")
                    .addHeader("X-Sync-Token", token.trim())
                    .build()

                val safeFileName = "${id}_${fileName.replace(Regex("[^a-zA-Zа-яА-Я0-9._ -]"), "_")}"
                val targetFile = File(musicDir, safeFileName)
                val tempFile = File(musicDir, "$safeFileName.part")

                client.newCall(trackReq).execute().use { resp ->
                    if (resp.isSuccessful && resp.body != null) {
                        resp.body!!.byteStream().use { input ->
                            FileOutputStream(tempFile).use { output ->
                                input.copyTo(output)
                            }
                        }
                        if (tempFile.renameTo(targetFile)) {
                            db.upsertTrack(
                                LocalTrack(
                                    id = id,
                                    artist = artist,
                                    title = title,
                                    fileName = fileName,
                                    localPath = targetFile.absolutePath,
                                    tasteWeight = weight,
                                    playCount = pcount,
                                    embedding = emb
                                )
                            )
                            downloadedCount++
                        }
                    }
                }
            }

            Result.success("Готово! Новых: $downloadedCount, обновлено векторов: $updatedMetaCount")
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private val pingClient = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .build()

    suspend fun checkServerOnline(baseUrl: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val cleanUrl = baseUrl.trim().trimEnd('/')
            if (cleanUrl.isBlank()) return@withContext false
            val req = Request.Builder().url("$cleanUrl/api/ping").build()
            pingClient.newCall(req).execute().use { it.isSuccessful }
        } catch (_: Exception) {
            false
        }
    }

    suspend fun sendFeedback(baseUrl: String, token: String, trackId: Int, action: String) = withContext(Dispatchers.IO) {
        try {
            val cleanUrl = baseUrl.trim().trimEnd('/')
            val bodyJson = JSONObject().apply {
                put("track_id", trackId)
                put("action", action)
            }.toString()
            val req = Request.Builder()
                .url("$cleanUrl/api/feedback")
                .addHeader("X-Sync-Token", token.trim())
                .post(bodyJson.toRequestBody("application/json".toMediaType()))
                .build()
            pingClient.newCall(req).execute().close()
        } catch (_: Exception) { }
    }

    suspend fun fetchAiWave(
        baseUrl: String,
        token: String,
        mode: String,
        seedTrackId: Int?,
        likedIds: Set<Int>,
        dislikedIds: Set<Int>,
        recentIds: Set<Int>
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

            val req = Request.Builder()
                .url("$cleanUrl/api/wave/recommend")
                .addHeader("X-Sync-Token", token.trim())
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext Result.failure(Exception("HTTP ${resp.code}"))
                val root = JSONObject(resp.body?.string() ?: "{}")
                val label = root.optString("label", "ИИ-волна")
                val arr = root.optJSONArray("track_ids") ?: JSONArray()
                val ids = List(arr.length()) { arr.getInt(it) }
                Result.success(label to ids)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

}
