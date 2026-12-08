package com.punk.aimpai

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.random.Random

object MobileAiCurator {
    @Volatile var lastDebugInfo: String = ""

    private val DEEZER_HOST = "api." + "deezer.com"
    private val BANNED_ARTISTS = setOf("алиса", "княzz", "король и шут", "сплин", "би-2", "валентин стрыкало")
    private val STOP_WORDS = listOf("убий", "хардбас", "hardbass", "death", "gore", "grind", "phonk", "nightcore", "sped up", "slowed", "karaoke", "караоке", "ringtone", "рингтон", "cover", "кавер", "minus", "минус")
    private val CJK_RX = Regex("[\u3040-\u30ff\uac00-\ud7af\u4e00-\u9fff]")
    private const val UA = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 Chrome/124.0.0.0 Mobile Safari/537.36"

    private fun fastClient(c: OkHttpClient) = c.newBuilder()
        .connectTimeout(5000, TimeUnit.MILLISECONDS)
        .readTimeout(8000, TimeUnit.MILLISECONDS)
        .followRedirects(true).build()

    private fun isCleanMeta(artist: String, title: String, requireCyrillic: Boolean = false): Boolean {
        val full = "$artist $title"
        if (CJK_RX.containsMatchIn(full)) return false
        if (requireCyrillic && !WaveEngine.hasCyrillic(full)) return false
        val low = full.lowercase()
        return artist.lowercase().trim() !in BANNED_ARTISTS && STOP_WORDS.none { low.contains(it) }
    }

    private fun fetchDynamicGenreTags(client: OkHttpClient, seedArtist: String, seedTitle: String, seedCyr: Boolean): List<String> {
        val tags = mutableSetOf<String>()
        try {
            val q = URLEncoder.encode("$seedArtist $seedTitle", "UTF-8")
            val trBody = client.newCall(Request.Builder().url("https://$DEEZER_HOST/search/track?q=$q&limit=1").header("User-Agent", UA).build())
                .execute().use { if (it.isSuccessful) it.body?.string() else null }
            val albumId = trBody?.let { JSONObject(it).optJSONArray("data")?.optJSONObject(0)?.optJSONObject("album")?.optLong("id") } ?: 0L
            if (albumId > 0L) {
                val albBody = client.newCall(Request.Builder().url("https://$DEEZER_HOST/album/$albumId").header("User-Agent", UA).build())
                    .execute().use { if (it.isSuccessful) it.body?.string() else null }
                val gArr = albBody?.let { JSONObject(it).optJSONObject("genres")?.optJSONArray("data") }
                if (gArr != null) {
                    for (i in 0 until gArr.length()) {
                        val gName = gArr.optJSONObject(i)?.optString("name")?.trim()?.lowercase().orEmpty()
                        if (gName.isNotEmpty() && gName != "all" && gName != "все") {
                            tags.add(if (seedCyr) "русский $gName" else "underground $gName")
                            tags.add(gName)
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        if (tags.isEmpty()) {
            return if (seedCyr) {
                listOf("русский инди", "пост-панк", "альтернативный рок", "русская электроника", "инди поп")
            } else {
                listOf("indie rock", "post-punk", "alt rock", "electronic indie", "underground music")
            }
        }
        return tags.toList().shuffled()
    }

    private fun fetchDeezerTieredArtists(client: OkHttpClient, seedArtist: String): Pair<List<String>, List<String>> {
        try {
            val enc = URLEncoder.encode(seedArtist, "UTF-8")
            val sBody = client.newCall(Request.Builder().url("https://$DEEZER_HOST/search/artist?q=$enc&limit=2").header("User-Agent", UA).build())
                .execute().use { if (it.isSuccessful) it.body?.string() else null } ?: return emptyList<String>() to emptyList()
            val artId = JSONObject(sBody).optJSONArray("data")?.optJSONObject(0)?.optLong("id") ?: return emptyList<String>() to emptyList()
            val relBody = client.newCall(Request.Builder().url("https://$DEEZER_HOST/artist/$artId/related?limit=16").header("User-Agent", UA).build())
                .execute().use { if (it.isSuccessful) it.body?.string() else null } ?: return emptyList<String>() to emptyList()
            val relArr = JSONObject(relBody).optJSONArray("data") ?: return emptyList<String>() to emptyList()
            val all = (0 until relArr.length()).mapNotNull {
                val obj = relArr.getJSONObject(it)
                val name = obj.optString("name").trim()
                val fans = obj.optInt("nb_fan", 0)
                if (name.isNotEmpty()) name to fans else null
            }.sortedByDescending { it.second }
            val famous = all.filter { it.second >= 15_000 }.map { it.first }.ifEmpty { all.take(4).map { it.first } }
            val mid = all.filter { it.second in 1_500..14_999 }.map { it.first }.ifEmpty { all.drop(4).take(6).map { it.first } }
            return famous.shuffled() to mid.shuffled()
        } catch (_: Exception) { return emptyList<String>() to emptyList() }
    }

    suspend fun buildAutonomousWaveBatch(context: Context, client: OkHttpClient, db: LocalDatabase, seed: LocalTrack, existingIds: Set<Int>, limit: Int = 3): List<LocalTrack> = withContext(Dispatchers.IO) {
        val fc = fastClient(client)
        val allLocal = db.getAllTracks()
        val seedCyr = WaveEngine.hasCyrillic("${seed.artist} ${seed.title}")
        val seedVec = seed.embedding?.let { WaveEngine.normalize(it) }

        val (famousRel, midRel) = fetchDeezerTieredArtists(fc, seed.artist)
        val dynamicTags = fetchDynamicGenreTags(fc, seed.artist, seed.title, seedCyr)
        val popularLocal = allLocal.filter { it.playCount > 0 || it.tasteWeight > 1.0f }.map { it.artist }.distinct().shuffled().take(2)

        val famousPool = mutableListOf<OnlineSearchItem>()
        for (q in (famousRel.take(2) + listOf(seed.artist) + popularLocal).distinct().take(3)) {
            famousPool.addAll(StandaloneFetcher.searchFullMp3(fc, q).take(8))
            if (famousPool.size >= 16) break
        }

        val midPool = mutableListOf<OnlineSearchItem>()
        for (q in midRel.take(2)) {
            midPool.addAll(StandaloneFetcher.searchFullMp3(fc, q).drop(2).take(8))
            if (midPool.size >= 12) break
        }

        val garagePool = StandaloneFetcher.searchFullMp3(fc, dynamicTags.first()).drop(4).take(12).toMutableList()

        val orderedCandidates = mutableListOf<OnlineSearchItem>()
        val fIt = famousPool.shuffled().iterator()
        val mIt = midPool.shuffled().iterator()
        val gIt = garagePool.shuffled().iterator()
        while (orderedCandidates.size < 30 && (fIt.hasNext() || mIt.hasNext() || gIt.hasNext())) {
            val roll = Random.nextInt(100)
            when {
                roll < 50 && fIt.hasNext() -> orderedCandidates.add(fIt.next())
                roll < 85 && mIt.hasNext() -> orderedCandidates.add(mIt.next())
                gIt.hasNext() -> orderedCandidates.add(gIt.next())
                fIt.hasNext() -> orderedCandidates.add(fIt.next())
                mIt.hasNext() -> orderedCandidates.add(mIt.next())
            }
        }

        val prefs = context.getSharedPreferences("aimpai_prefs", Context.MODE_PRIVATE)
        val seenWaveKeys = (prefs.getString("seen_wave_keys", "") ?: "").split(";;").filter { it.isNotBlank() }.toMutableSet()
        val knownKeys = allLocal.map { "${it.artist.lowercase()}|${it.title.lowercase()}" }.toSet() + seenWaveKeys
        val dislikedKeys = db.getAllDisliked().map { "${it.artist.lowercase()}|${it.title.lowercase()}" }.toSet()
        val downloaded = mutableListOf<LocalTrack>()
        val usedDiscoveryArtists = mutableSetOf<String>()
        var attempts = 0
        var rejectedByVibe = 0

        for (item in orderedCandidates.distinctBy { "${it.artist.lowercase()}|${it.title.lowercase()}" }) {
            if (downloaded.size >= limit || attempts >= 16) break
            val artLow = item.artist.trim().lowercase()
            if (artLow in usedDiscoveryArtists) continue
            val k = "$artLow|${item.title.lowercase()}"
            if (k in knownKeys || k in dislikedKeys || !isCleanMeta(item.artist, item.title, seedCyr)) continue
            attempts++
            val vid = StandaloneFetcher.downloadStandalone(context, fc, db, item, saveToMain = false) ?: continue
            if (vid in existingIds) continue
            val tr = db.getAllTracks().find { it.id == vid } ?: continue

            seenWaveKeys.add("${tr.artist.lowercase()}|${tr.title.lowercase()}")
            prefs.edit().putString("seen_wave_keys", seenWaveKeys.toList().takeLast(600).joinToString(";;")).apply()

            val candVec = if (tr.localPath.isNotEmpty()) OnnxAudioEmbedder.computeAndSave(context, db, vid, tr.localPath) else tr.embedding
            if (seedVec != null && candVec != null && seedVec.size == candVec.size) {
                val sim = WaveEngine.cosineSimilarity(seedVec, WaveEngine.normalize(candVec))
                if (sim < 0.48f) {
                    rejectedByVibe++
                    try { if (tr.localPath.isNotEmpty()) File(tr.localPath).delete() } catch (_: Exception) {}
                    db.deleteTrackById(vid)
                    continue
                }
            }

            val updatedTr = if (candVec != null) tr.copy(embedding = candVec) else tr
            usedDiscoveryArtists.add(artLow)
            downloaded.add(updatedTr)
        }
        lastDebugInfo = "Жанр: ${dynamicTags.firstOrNull() ?: "-"} | взято: ${downloaded.size}, отсеяно ИИ: $rejectedByVibe"
        downloaded
    }
}
