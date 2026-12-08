package com.punk.aimpai

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import kotlin.math.sqrt

object MobileAiCurator {
    private val BANNED_ARTISTS = setOf("алиса", "княzz", "король и шут", "сплин", "би-2", "валентин стрыкало")
    private val STOP_WORDS = listOf("смерт", "войн", "труп", "кров", "убий", "хардбас", "hardbass", "death", "metal", "gore", "grind", "phonk", "remix", "bass", "nightcore", "sped up", "slowed", "dubstep")

    private fun normName(s: String): String = s.lowercase().replace(Regex("[^a-zа-яё0-9]"), "")

    private fun isCleanMeta(artist: String, title: String): Boolean {
        val low = "$artist $title".lowercase()
        if (artist.lowercase().trim() in BANNED_ARTISTS) return false
        return STOP_WORDS.none { low.contains(it) }
    }

    private fun fetchRelatedFromDeezer(client: OkHttpClient, seedArtist: String, seedCyr: Boolean): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        val targetNorm = normName(seedArtist)
        if (targetNorm.length < 2) return emptyList()
        try {
            val enc = URLEncoder.encode(seedArtist, "UTF-8")
            val sUrl = "https://deezer.com"
            val sBody = client.newCall(Request.Builder().url(sUrl).build()).execute().use { if (it.isSuccessful) it.body?.string() else null } ?: return emptyList()
            val data = JSONObject(sBody).optJSONArray("data") ?: return emptyList()
            var artId: Long? = null
            for (i in 0 until data.length()) {
                val obj = data.getJSONObject(i)
                val foundNorm = normName(obj.optString("name"))
                if (foundNorm == targetNorm || (targetNorm.length >= 4 && (foundNorm.contains(targetNorm) || targetNorm.contains(foundNorm)))) {
                    artId = obj.getLong("id")
                    break
                }
            }
            if (artId == null) return emptyList()

            val relUrl = "https://deezer.com"
            val relBody = client.newCall(Request.Builder().url(relUrl).build()).execute().use { if (it.isSuccessful) it.body?.string() else null } ?: return emptyList()
            val relArr = JSONObject(relBody).optJSONArray("data") ?: return emptyList()

            val artists = mutableListOf<Pair<Long, String>>()
            for (i in 0 until relArr.length()) {
                val a = relArr.getJSONObject(i)
                val name = a.optString("name").trim()
                if (name.isEmpty() || WaveEngine.hasCyrillic(name) != seedCyr) continue
                artists.add(a.getLong("id") to name)
            }
            for ((aid, aname) in artists.shuffled().take(8)) {
                val topUrl = "https://deezer.com"
                val tBody = client.newCall(Request.Builder().url(topUrl).build()).execute().use { if (it.isSuccessful) it.body?.string() else null } ?: continue
                val tArr = JSONObject(tBody).optJSONArray("data") ?: continue
                for (j in 0 until tArr.length()) {
                    val tit = tArr.getJSONObject(j).optString("title_short").ifBlank { tArr.getJSONObject(j).optString("title") }.trim()
                    if (tit.isNotEmpty() && isCleanMeta(aname, tit)) out.add(aname to tit)
                }
            }
        } catch (_: Exception) {}
        return out.shuffled()
    }

    private fun fetchFallbackByItunesGenre(client: OkHttpClient, seed: LocalTrack, seedCyr: Boolean): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        try {
            val q1 = URLEncoder.encode("${seed.artist} ${seed.title}", "UTF-8")
            val r1 = client.newCall(Request.Builder().url("https://apple.com").build()).execute().use { if (it.isSuccessful) it.body?.string() else null }
            val genre = r1?.let { JSONObject(it).optJSONArray("results")?.optJSONObject(0)?.optString("primaryGenreName") }?.takeIf { it.isNotBlank() } ?: "Indie"
            val searchTerm = if (seedCyr) "$genre русская музыка" else "$genre alternative"
            val country = if (seedCyr) "RU" else "US"
            val q2 = URLEncoder.encode(searchTerm, "UTF-8")
            val r2 = client.newCall(Request.Builder().url("https://apple.com").build()).execute().use { if (it.isSuccessful) it.body?.string() else null } ?: return emptyList()
            val arr = JSONObject(r2).optJSONArray("results") ?: return emptyList()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val art = o.optString("artistName").trim()
                val tit = o.optString("trackName").trim()
                if (art.isEmpty() || tit.isEmpty()) continue
                if (WaveEngine.hasCyrillic("$art $tit") != seedCyr) continue
                if (isCleanMeta(art, tit)) out.add(art to tit)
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
        val allLocal = db.getAllTracks()
        val candidates = fetchRelatedFromDeezer(client, seed.artist, seedCyr)
            .ifEmpty { fetchFallbackByItunesGenre(client, seed, seedCyr) }

        val knownKeys = allLocal.map { "${it.artist.lowercase()}|${it.title.lowercase()}" }.toSet()
        val dislikedKeys = db.getAllDisliked().map { "${it.artist.lowercase()}|${it.title.lowercase()}" }.toSet()
        val meanVec = computeMean(allLocal)
        val seedCentered = center(seed.embedding, meanVec)

        val downloaded = mutableListOf<Pair<Float, LocalTrack>>()
        for ((art, tit) in candidates) {
            if (downloaded.size >= limit) break
            val k = "${art.lowercase()}|${tit.lowercase()}"
            if (k in knownKeys || k in dislikedKeys || !isCleanMeta(art, tit)) continue
            val hits = StandaloneFetcher.searchStandalone(client, "$art - $tit")
            val match = hits.firstOrNull { isCleanMeta(it.artist, it.title) } ?: continue
            val vid = StandaloneFetcher.downloadStandalone(context, client, db, match, saveToMain = false) ?: continue
            if (vid in existingIds) continue
            val tr = db.getAllTracks().find { it.id == vid } ?: continue
            val emb = if (tr.localPath.isNotEmpty()) OnnxAudioEmbedder.computeAndSave(context, db, vid, tr.localPath) else null
            val updatedTr = db.getAllTracks().find { it.id == vid } ?: tr
            val sim = cosine(seedCentered, center(emb, meanVec))
            if (seedCentered != null && emb != null && sim < 0.18f) continue
            downloaded.add(sim to updatedTr)
        }
        downloaded.sortedByDescending { it.first }.map { it.second }
    }

    private fun computeMean(tracks: List<LocalTrack>): FloatArray? {
        val vecs = tracks.mapNotNull { it.embedding }.filter { it.isNotEmpty() }
        if (vecs.size < 5) return null
        val dim = vecs[0].size
        val m = FloatArray(dim)
        var c = 0
        for (v in vecs) if (v.size == dim) { for (i in 0 until dim) m[i] += v[i]; c++ }
        if (c == 0) return null
        for (i in 0 until dim) m[i] /= c.toFloat()
        return m
    }

    private fun center(v: FloatArray?, mean: FloatArray?): FloatArray? {
        if (v == null) return null
        if (mean == null || v.size != mean.size) return WaveEngine.normalize(v)
        return WaveEngine.normalize(FloatArray(v.size) { v[it] - mean[it] })
    }

    private fun cosine(a: FloatArray?, b: FloatArray?): Float {
        if (a == null || b == null || a.size != b.size) return 0.5f
        var dot = 0f; var na = 0f; var nb = 0f
        for (i in a.indices) { dot += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i] }
        val d = sqrt(na) * sqrt(nb)
        return if (d > 1e-6f) dot / d else 0.5f
    }
}
