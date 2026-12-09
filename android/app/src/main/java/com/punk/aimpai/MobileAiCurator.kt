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

    private fun findClapTwinArtists(allLocal: List<LocalTrack>, refVec: FloatArray?, seedArtist: String, seedCyr: Boolean): List<String> {
        if (refVec == null || refVec.isEmpty()) return emptyList()
        val normRef = WaveEngine.normalize(refVec)
        val seedLow = seedArtist.trim().lowercase()
        return allLocal
            .filter { it.embedding != null && it.embedding.size == normRef.size && it.artist.trim().lowercase() != seedLow }
            .filter { WaveEngine.hasCyrillic("${it.artist} ${it.title}") == seedCyr }
            .map { tr ->
                val sim = WaveEngine.cosineSimilarity(normRef, WaveEngine.normalize(tr.embedding!!))
                val bonus = ((tr.tasteWeight - 1.0f) * 0.05f).coerceIn(-0.05f, 0.08f)
                tr.artist.trim() to (sim + bonus)
            }
            .filter { it.second >= 0.52f }
            .sortedByDescending { it.second }
            .map { it.first }
            .distinctBy { it.lowercase() }
            .take(3)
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
            return if (seedCyr) listOf("русский инди", "пост-панк", "альтернативный рок", "русская электроника", "инди поп")
            else listOf("indie rock", "post-punk", "alt rock", "electronic indie", "underground music")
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

    suspend fun buildAutonomousWaveBatch(
        context: Context,
        client: OkHttpClient,
        db: LocalDatabase,
        seed: LocalTrack,
        existingIds: Set<Int>,
        limit: Int = 3,
        targetVec: FloatArray? = null
    ): List<LocalTrack> = withContext(Dispatchers.IO) {
        ClapAnchorScorer.ensureLoaded(context)
        val fc = fastClient(client)
        val allLocal = db.getAllTracks()
        val seedCyr = WaveEngine.hasCyrillic("${seed.artist} ${seed.title}")
        val seedVec = seed.embedding?.let { WaveEngine.normalize(it) }
        val normTarget = targetVec?.let { WaveEngine.normalize(it) } ?: seedVec
        val seedProf = seedVec?.let { ClapAnchorScorer.getFullProfile(it) }
        val targetProf = normTarget?.let { ClapAnchorScorer.getFullProfile(it) } ?: seedProf

        val (famousRel, midRel) = fetchDeezerTieredArtists(fc, seed.artist)
        val dynamicTags = fetchDynamicGenreTags(fc, seed.artist, seed.title, seedCyr)
        val clapTwins = findClapTwinArtists(allLocal, normTarget, seed.artist, seedCyr)
        val likedLocal = allLocal.filter { it.tasteWeight > 1.15f }.map { it.artist }.distinct().shuffled().take(2)

        val famousPool = mutableListOf<OnlineSearchItem>()
        for (q in (clapTwins.take(2) + famousRel.take(2) + likedLocal).distinct().take(3)) {
            famousPool.addAll(StandaloneFetcher.searchFullMp3(fc, q).take(8))
            if (famousPool.size >= 16) break
        }

        val midPool = mutableListOf<OnlineSearchItem>()
        for (q in (clapTwins.drop(2) + midRel.take(2)).distinct().take(2)) {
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
        val dislikedList = db.getAllDisliked()
        val dislikedKeys = dislikedList.map { "${it.artist.lowercase()}|${it.title.lowercase()}" }.toSet()
        val dislikedVecs = dislikedList.mapNotNull { it.embedding }.map { WaveEngine.normalize(it) }

        val downloaded = mutableListOf<LocalTrack>()
        val usedDiscoveryArtists = mutableSetOf<String>()
        var attempts = 0
        var rejectedByVibe = 0

        for (item in orderedCandidates.distinctBy { "${it.artist.lowercase()}|${it.title.lowercase()}" }) {
            if (downloaded.size >= limit || attempts >= limit * 3) break
            val artLow = item.artist.lowercase().trim()
            if (artLow == seed.artist.lowercase().trim() || artLow in usedDiscoveryArtists) continue
            val k = "$artLow|${item.title.lowercase()}"
            if (k in knownKeys || k in dislikedKeys || !isCleanMeta(item.artist, item.title, seedCyr)) continue
            attempts++
            val ecoMode = EcoModeManager.isEcoActive(context)
            var precomputedVec: FloatArray? = null
            if (ecoMode && (seedVec != null || normTarget != null)) {
                val prevFile = StandaloneFetcher.downloadPreviewTemp(context, fc, item.artist, item.title)
                if (prevFile != null) {
                    val pVec = try { OnnxAudioEmbedder.computeOnly(context, prevFile.absolutePath) } finally { prevFile.delete() }
                    if (pVec != null) {
                        val normP = WaveEngine.normalize(pVec)
                        val sSeed = if (seedVec != null && seedVec.size == normP.size) ClapAnchorScorer.scoreMatch(seedVec, seedProf, normP) else 0.50f
                        val sTarget = if (normTarget != null && normTarget.size == normP.size) ClapAnchorScorer.scoreMatch(normTarget, targetProf, normP) else sSeed
                        val hybridScore = sSeed * 0.60f + sTarget * 0.40f
                        val maxDisSim = dislikedVecs.maxOfOrNull { if (it.size == normP.size) WaveEngine.cosineSimilarity(normP, it) else 0f } ?: 0f
                        if (hybridScore < 0.45f || maxDisSim > 0.60f) {
                            rejectedByVibe++
                            seenWaveKeys.add(k)
                            prefs.edit().putString("seen_wave_keys", seenWaveKeys.toList().takeLast(600).joinToString(";;")).apply()
                            continue
                        }
                        precomputedVec = normP
                    }
                }
            }
            val vid = StandaloneFetcher.downloadStandalone(context, fc, db, item, saveToMain = false) ?: continue
            if (vid in existingIds) continue
            val tr = db.getAllTracks().find { it.id == vid } ?: continue

            seenWaveKeys.add("${tr.artist.lowercase()}|${tr.title.lowercase()}")
            prefs.edit().putString("seen_wave_keys", seenWaveKeys.toList().takeLast(600).joinToString(";;")).apply()

            val candVec = if (precomputedVec != null) {
                OnnxAudioEmbedder.saveEmbedding(db, vid, precomputedVec)
                precomputedVec
            } else if (tr.localPath.isNotEmpty()) {
                OnnxAudioEmbedder.computeAndSave(context, db, vid, tr.localPath)
            } else tr.embedding
            if (candVec != null && (seedVec != null || normTarget != null)) {
                val normCand = WaveEngine.normalize(candVec)
                val sSeed = if (seedVec != null && seedVec.size == normCand.size) ClapAnchorScorer.scoreMatch(seedVec, seedProf, normCand) else 0.50f
                val sTarget = if (normTarget != null && normTarget.size == normCand.size) ClapAnchorScorer.scoreMatch(normTarget, targetProf, normCand) else sSeed
                val hybridScore = sSeed * 0.60f + sTarget * 0.40f
                val maxDisSim = dislikedVecs.maxOfOrNull { if (it.size == normCand.size) WaveEngine.cosineSimilarity(normCand, it) else 0f } ?: 0f

                if (hybridScore < 0.45f || maxDisSim > 0.60f) {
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
        val profHint = targetProf?.summary() ?: (clapTwins.firstOrNull() ?: dynamicTags.firstOrNull() ?: "-")
        lastDebugInfo = "Эталон: $profHint | взято: ${downloaded.size}, отсеяно CLAP: $rejectedByVibe"
        downloaded
    }
}
