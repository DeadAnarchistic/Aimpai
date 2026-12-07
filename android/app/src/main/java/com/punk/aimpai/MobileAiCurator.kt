package com.punk.aimpai

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import kotlin.math.sqrt

object MobileAiCurator {
    private val BANNED = setOf("алиса", "княzz", "король и шут", "сплин", "би-2", "валентин стрыкало")

    private fun fetchRelatedFromDeezer(client: OkHttpClient, seedArtist: String, seedCyr: Boolean): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        try {
            val enc = URLEncoder.encode(seedArtist, "UTF-8")
            val sUrl = "https://deezer.com"
            val sBody = client.newCall(Request.Builder().url(sUrl).build()).execute().use { if (it.isSuccessful) it.body?.string() else null } ?: return emptyList()
            val artId = JSONObject(sBody).optJSONArray("data")?.optJSONObject(0)?.optLong("id") ?: return emptyList()

            val relUrl = "https://deezer.com"
            val relBody = client.newCall(Request.Builder().url(relUrl).build()).execute().use { if (it.isSuccessful) it.body?.string() else null } ?: return emptyList()
            val relArr = JSONObject(relBody).optJSONArray("data") ?: return emptyList()

            val artists = mutableListOf<Pair<Long, String>>()
            for (i in 0 until relArr.length()) {
                val a = relArr.getJSONObject(i)
                val name = a.optString("name").trim()
                if (name.isEmpty() || name.lowercase() in BANNED) continue
                if (WaveEngine.hasCyrillic(name) != seedCyr) continue
                artists.add(a.getLong("id") to name)
            }
            for ((aid, aname) in artists.shuffled().take(8)) {
                val topUrl = "https://deezer.com"
                val tBody = client.newCall(Request.Builder().url(topUrl).build()).execute().use { if (it.isSuccessful) it.body?.string() else null } ?: continue
                val tArr = JSONObject(tBody).optJSONArray("data") ?: continue
                for (j in 0 until tArr.length()) {
                    val tit = tArr.getJSONObject(j).optString("title_short").ifBlank { tArr.getJSONObject(j).optString("title") }.trim()
                    if (tit.isNotEmpty()) out.add(aname to tit)
                }
            }
        } catch (_: Exception) {}
        return out.shuffled()
    }

    suspend fun buildAutonomousWaveBatch(
        context: Context,
        client: OkHttpClient,
        db: LocalDatabase,
        seed: LocalTrack,
        existingIds: Set<Int>,
        limit: Int = 5
    ): List<LocalTrack> = withContext(Dispatchers.IO) {
        val seedCyr = WaveEngine.hasCyrillic("${seed.artist} ${seed.title}")
        val candidates = fetchRelatedFromDeezer(client, seed.artist, seedCyr)
        val knownKeys = db.getAllTracks().map { "${it.artist.lowercase()}|${it.title.lowercase()}" }.toSet()
        val dislikedKeys = db.getAllDisliked().map { "${it.artist.lowercase()}|${it.title.lowercase()}" }.toSet()

        val downloaded = mutableListOf<Pair<Float, LocalTrack>>()
        for ((art, tit) in candidates) {
            if (downloaded.size >= limit) break
            val k = "${art.lowercase()}|${tit.lowercase()}"
            if (k in knownKeys || k in dislikedKeys) continue
            val hits = StandaloneFetcher.searchStandalone(client, "$art - $tit")
            val match = hits.firstOrNull() ?: continue
            val vid = StandaloneFetcher.downloadStandalone(context, client, db, match, saveToMain = false) ?: continue
            if (vid in existingIds) continue
            val tr = db.getAllTracks().find { it.id == vid } ?: continue
            val emb = if (tr.localPath.isNotEmpty()) OnnxAudioEmbedder.computeAndSave(context, db, vid, tr.localPath) else null
            val updatedTr = db.getAllTracks().find { it.id == vid } ?: tr
            val sim = cosine(seed.embedding, emb)
            if (seed.embedding != null && emb != null && sim < 0.55f) continue
            downloaded.add(sim to updatedTr)
        }
        downloaded.sortedByDescending { it.first }.map { it.second }
    }

    private fun cosine(a: FloatArray?, b: FloatArray?): Float {
        if (a == null || b == null || a.size != b.size) return 0.7f
        var dot = 0f; var na = 0f; var nb = 0f
        for (i in a.indices) { dot += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i] }
        val d = sqrt(na) * sqrt(nb)
        return if (d > 1e-6f) dot / d else 0.7f
    }
}
