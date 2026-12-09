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

object MobileAiCurator {
    @Volatile var lastDebugInfo: String = ""
    @Volatile var pauseForLiveWave: Boolean = false
    private val RELATED_ARTISTS_CACHE = java.util.concurrent.ConcurrentHashMap<String, Set<String>>()

    fun getCachedRelatedArtists(artist: String): Set<String> =
        RELATED_ARTISTS_CACHE[artist.trim().lowercase()] ?: emptySet()

    private val GLOBAL_RECENT_ARTISTS = ArrayDeque<String>(60)
    fun resetMemory() {
        synchronized(GLOBAL_RECENT_ARTISTS) { GLOBAL_RECENT_ARTISTS.clear() }
        RELATED_ARTISTS_CACHE.clear()
    }

    private val DEEZER_HOST = "api." + "deezer.com"
    private val ITUNES_HOST = "itunes." + "apple.com"
    private val PARTY_TRASH_ARTISTS = setOf(
        "дети rave", "2rbina 2rista", "cmh", "dlb", "gspd", "хлеб", "instasamka",
        "dead blonde", "моргенштерн", "большая русская босс", "big russian boss",
        "катя самбука", "пошлая молли", "lida", "марьяна ро"
    )
    private val LYRIC_REFLECT_ARTISTS = setOf(
        "mzlff", "pyrokinesis", "плм", "нексюша", "noize mc", "дайте танк (!)",
        "дайте танк", "алёна швец", "алёна швец.", "земфира", "сплин", "дельфин",
        "мёртвые дельфины", "овсянкин", "егор летов", "гражданская оборона",
        "кишлак", "вышел покурить", "три дня дождя", "монеточка", "гречка", "хаски"
    )
    private val BANNED_ARTISTS = setOf("алиса", "княzz", "король и шут", "сплин", "би-2", "валентин стрыкало")
    private val STOP_WORDS = listOf("убий", "хардбас", "hardbass", "death", "gore", "grind", "phonk", "nightcore", "sped up", "slowed", "karaoke", "караоке", "ringtone", "рингтон", "cover", "кавер", "minus", "минус")
    private val CJK_RX = Regex("[\u3040-\u30ff\uac00-\ud7af\u4e00-\u9fff]")
    private const val UA = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 Chrome/124.0.0.0 Mobile Safari/537.36"

    private fun foreignClient(c: OkHttpClient) = c.newBuilder()
        .connectTimeout(3200, TimeUnit.MILLISECONDS)
        .readTimeout(4200, TimeUnit.MILLISECONDS)
        .followRedirects(true).build()

    private val SPAM_META_WORDS = listOf(
        "музыка в машину", "дискотека", "сборник", "русский хит", "музыка со словами",
        "instrumental", "beats", "beat", "lofi", "lo-fi", "type beat", "remix", "ремикс",
        "mashup", "мэшап", "bass boosted", "8d audio", "sped up", "slowed", "nightcore",
        "karaoke", "караоке", "ringtone", "рингтон", "cover", "кавер", "minus", "минус"
    )

    private fun isCleanMeta(artist: String, title: String, requireCyrillic: Boolean = false): Boolean {
        if (artist.length > 42 || title.length > 68) return false
        if (artist.count { it == ',' } >= 2 || artist.count { it == '/' } >= 2) return false
        val full = "$artist $title"
        if (CJK_RX.containsMatchIn(full)) return false
        if (requireCyrillic && !WaveEngine.hasCyrillic(full)) return false
        val low = full.lowercase()
        if (artist.lowercase().trim() in BANNED_ARTISTS) return false
        if (STOP_WORDS.any { low.contains(it) }) return false
        return SPAM_META_WORDS.none { low.contains(it) }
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
            .filter { it.second >= 0.50f }
            .sortedByDescending { it.second }
            .map { it.first }
            .distinctBy { it.lowercase() }
            .take(5)
    }

    private fun buildSmartRuTags(prof: ClapAnchorScorer.FullProfile?, seedCyr: Boolean): List<String> {
        val mood = prof?.mood?.label?.lowercase().orEmpty()
        val genre = prof?.genre?.label?.lowercase().orEmpty()
        val tags = mutableListOf<String>()
        if (genre.isNotEmpty() && mood.isNotEmpty()) tags.add(if (seedCyr) "русский $genre $mood" else "$genre $mood")
        if (genre.isNotEmpty()) tags.add(if (seedCyr) "русский $genre" else "$genre indie")
        if (mood.contains("меланх") || mood.contains("чилл")) tags.add(if (seedCyr) "русский инди грустный" else "melancholic indie")
        else if (mood.contains("драйв") || mood.contains("танц")) tags.add(if (seedCyr) "русский альтернативный рок" else "alternative drive rock")
        if (tags.isEmpty()) {
            tags.addAll(if (seedCyr) listOf("русский инди рок", "пост-панк", "русская альтернатива") else listOf("indie rock", "post-punk", "alt rock"))
        }
        return tags.distinct().shuffled()
    }

    private fun fetchDeezerRelatedArtists(client: OkHttpClient, seedArtist: String): List<String> {
        return try {
            val primary = seedArtist.split(",", "&", "feat.", "ft.", " x ").first().trim()
            val enc = URLEncoder.encode(primary, "UTF-8")
            val sBody = client.newCall(Request.Builder().url("https://$DEEZER_HOST/search/artist?q=$enc&limit=2").header("User-Agent", UA).build())
                .execute().use { if (it.isSuccessful) it.body?.string() else null } ?: return emptyList()
            val artId = JSONObject(sBody).optJSONArray("data")?.optJSONObject(0)?.optLong("id") ?: return emptyList()
            val relBody = client.newCall(Request.Builder().url("https://$DEEZER_HOST/artist/$artId/related?limit=16").header("User-Agent", UA).build())
                .execute().use { if (it.isSuccessful) it.body?.string() else null } ?: return emptyList()
            val relArr = JSONObject(relBody).optJSONArray("data") ?: return emptyList()
            val names = (0 until relArr.length()).mapNotNull { relArr.getJSONObject(it).optString("name").trim().takeIf { n -> n.isNotEmpty() } }
            RELATED_ARTISTS_CACHE[seedArtist.trim().lowercase()] = names.map { it.lowercase() }.toSet()
            names.shuffled()
        } catch (_: Exception) { emptyList() }
    }

    private fun fetchItunesFallbackArtists(client: OkHttpClient, seedArtist: String, seedCyr: Boolean): List<String> {
        return try {
            val q = URLEncoder.encode(seedArtist, "UTF-8")
            val body = client.newCall(Request.Builder().url("https://$ITUNES_HOST/search?term=$q&media=music&entity=song&limit=8").header("User-Agent", UA).build())
                .execute().use { if (it.isSuccessful) it.body?.string() else null } ?: return emptyList()
            val arr = JSONObject(body).optJSONArray("results") ?: return emptyList()
            val genre = (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("primaryGenreName")?.takeIf { g -> g.isNotBlank() } }.firstOrNull() ?: return emptyList()
            val gQuery = URLEncoder.encode(if (seedCyr) "русский $genre" else genre, "UTF-8")
            val gBody = client.newCall(Request.Builder().url("https://$ITUNES_HOST/search?term=$gQuery&media=music&entity=song&limit=20").header("User-Agent", UA).build())
                .execute().use { if (it.isSuccessful) it.body?.string() else null } ?: return emptyList()
            val gArr = JSONObject(gBody).optJSONArray("results") ?: return emptyList()
            val seedLow = seedArtist.trim().lowercase()
            (0 until gArr.length()).mapNotNull { gArr.optJSONObject(it)?.optString("artistName")?.trim() }
                .filter { it.isNotEmpty() && it.lowercase() != seedLow && (!seedCyr || WaveEngine.hasCyrillic(it)) }
                .distinctBy { it.lowercase() }.shuffled().take(6)
        } catch (_: Exception) { emptyList() }
    }

    suspend fun buildFastRuWaveBatch(
        context: Context,
        client: OkHttpClient,
        db: LocalDatabase,
        seed: LocalTrack,
        existingIds: Set<Int>,
        limit: Int = 3,
        targetVec: FloatArray? = null,
        logSource: String = "ВОЛНА-ОНЛАЙН"
    ): List<LocalTrack> = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        ClapAnchorScorer.ensureLoaded(context)
        val devCfg = DeviceProfile.get(context)
        val allLocal = db.getAllTracks()
        val seedCyr = WaveEngine.hasCyrillic("${seed.artist} ${seed.title}")
        val seedVec = seed.embedding?.let { WaveEngine.normalize(it) }
        val normTarget = targetVec?.let { WaveEngine.normalize(it) } ?: seedVec
        val seedProf = seedVec?.let { ClapAnchorScorer.getFullProfile(it) }
        val targetProf = normTarget?.let { ClapAnchorScorer.getFullProfile(it) } ?: seedProf

        val clapTwins = findClapTwinArtists(allLocal, normTarget, seed.artist, seedCyr)
        val ruTags = buildSmartRuTags(targetProf, seedCyr)
        val cachedRel = getCachedRelatedArtists(seed.artist).toList().shuffled().take(2)

        AiDiagLog.log(
            logSource,
            "Быстрый РУ-поиск по '${seed.artist} — ${seed.title}' [профиль: ${targetProf?.summary() ?: "анализ"}] (twins=${clapTwins.take(2)}, tags=${ruTags.take(1)})"
        )

        val twinArtists = (clapTwins + cachedRel).distinct().shuffled().take(3)
        val exec = java.util.concurrent.Executors.newFixedThreadPool(2)
        val fDirect = exec.submit<List<OnlineSearchItem>> {
            val cleanArt = seed.artist.split(",", "&", "feat.", "ft.", " x ").first().trim()
            StandaloneFetcher.searchFullMp3(client, cleanArt).take(12)
        }
        val fTwins = exec.submit<List<OnlineSearchItem>> {
            val out = mutableListOf<OnlineSearchItem>()
            for (art in twinArtists.take(2)) {
                out.addAll(StandaloneFetcher.searchFullMp3(client, art).take(10))
            }
            out
        }

        val candidates = mutableListOf<OnlineSearchItem>()
        runCatching { candidates.addAll(fDirect.get(5, TimeUnit.SECONDS)) }
        runCatching { candidates.addAll(fTwins.get(5, TimeUnit.SECONDS)) }
        exec.shutdown()

        val dtSearch = System.currentTimeMillis() - t0
        AiDiagLog.log("$logSource/СЕТЬ", "РУ-поиск завершён за ${dtSearch}мс: найдено ${candidates.size} кандидатов")

        return@withContext evaluateAndDownloadCandidates(
            context, client, db, seed, allLocal, candidates.shuffled(), existingIds, limit,
            seedVec, normTarget, seedProf, targetProf, seedCyr,
            devCfg.usePreviewBeforeMp3 || EcoModeManager.isEcoActive(context), logSource
        )
    }

    suspend fun enrichWithForeignSources(
        context: Context,
        client: OkHttpClient,
        db: LocalDatabase,
        seed: LocalTrack,
        existingIds: Set<Int>,
        limit: Int = 3,
        targetVec: FloatArray? = null,
        logSource: String = "ВОЛНА-ОНЛАЙН"
    ): List<LocalTrack> = withContext(Dispatchers.IO) {
        val fc = foreignClient(client)
        val allLocal = db.getAllTracks()
        val seedCyr = WaveEngine.hasCyrillic("${seed.artist} ${seed.title}")
        val seedVec = seed.embedding?.let { WaveEngine.normalize(it) }
        val normTarget = targetVec?.let { WaveEngine.normalize(it) } ?: seedVec
        val seedProf = seedVec?.let { ClapAnchorScorer.getFullProfile(it) }
        val targetProf = normTarget?.let { ClapAnchorScorer.getFullProfile(it) } ?: seedProf

        var relArtists = fetchDeezerRelatedArtists(fc, seed.artist)
        if (relArtists.isEmpty()) relArtists = fetchItunesFallbackArtists(fc, seed.artist, seedCyr)
        if (relArtists.isEmpty()) {
            AiDiagLog.log("$logSource/СЕТЬ", "Фоновый зарубежный поиск не дал новых артистов для '${seed.artist}'")
            return@withContext emptyList()
        }

        AiDiagLog.log("$logSource/СЕТЬ", "Фоновый добор из зарубежных источников: ${relArtists.take(3).joinToString()}")
        val candidates = mutableListOf<OnlineSearchItem>()
        for (art in relArtists.take(3)) {
            candidates.addAll(StandaloneFetcher.searchFullMp3(client, art).take(7))
        }
        return@withContext evaluateAndDownloadCandidates(
            context, client, db, seed, allLocal, candidates.shuffled(), existingIds, limit,
            seedVec, normTarget, seedProf, targetProf, seedCyr,
            DeviceProfile.get(context).usePreviewBeforeMp3 || EcoModeManager.isEcoActive(context), logSource
        )
    }

    suspend fun buildAutonomousWaveBatch(
        context: Context,
        client: OkHttpClient,
        db: LocalDatabase,
        seed: LocalTrack,
        existingIds: Set<Int>,
        limit: Int = 3,
        targetVec: FloatArray? = null,
        logSource: String = "ВОЛНА-ОНЛАЙН"
    ): List<LocalTrack> {
        val fast = buildFastRuWaveBatch(context, client, db, seed, existingIds, limit, targetVec, logSource)
        if (fast.size >= limit) return fast
        val extra = enrichWithForeignSources(context, client, db, seed, existingIds + fast.map { it.id }, limit - fast.size, targetVec, logSource)
        return (fast + extra).distinctBy { it.id }
    }

    private suspend fun evaluateAndDownloadCandidates(
        context: Context,
        client: OkHttpClient,
        db: LocalDatabase,
        seed: LocalTrack,
        allLocal: List<LocalTrack>,
        candidates: List<OnlineSearchItem>,
        existingIds: Set<Int>,
        limit: Int,
        seedVec: FloatArray?,
        normTarget: FloatArray?,
        seedProf: ClapAnchorScorer.FullProfile?,
        targetProf: ClapAnchorScorer.FullProfile?,
        seedCyr: Boolean,
        usePreviewFirst: Boolean,
        logSource: String
    ): List<LocalTrack> {
        val prefs = context.getSharedPreferences("aimpai_prefs", Context.MODE_PRIVATE)
        val seenWaveKeys = if (logSource == "ПЛЕЙЛИСТЫ") mutableSetOf<String>() else (prefs.getString("seen_wave_keys", "") ?: "").split(";;").filter { it.isNotBlank() }.toMutableSet()
        val knownExactKeys = allLocal.map { "${it.artist.lowercase()}|${it.title.lowercase()}" }.toSet() + seenWaveKeys
        val dislikedList = db.getAllDisliked()
        val dislikedKeys = dislikedList.map { "${it.artist.lowercase()}|${it.title.lowercase()}" }.toSet()
        val dislikedVecs = dislikedList.mapNotNull { it.embedding }.map { WaveEngine.normalize(it) }

        val downloaded = mutableListOf<LocalTrack>()
        val usedDiscoveryArtists = mutableSetOf<String>()
        var attempts = 0
        var rejectedByVibe = 0
        val seedPrimary = seed.artist.lowercase().split(",", "&", "feat.", "ft.", " x ").first().trim()

        for (item in candidates.distinctBy { "${it.artist.lowercase()}|${it.title.lowercase()}" }) {
            val maxTries = if (logSource == "ПЛЕЙЛИСТЫ") limit * 3 else limit + 3
            if (downloaded.size >= limit || attempts >= maxTries) break
            val primaryArt = item.artist.lowercase().split(",", "&", "feat.", "ft.", " x ").first().trim()
            if (primaryArt.isEmpty() || primaryArt in usedDiscoveryArtists) continue
            if (primaryArt == seedPrimary && candidates.size > 14) continue

            val seedIsLyric = seedPrimary in LYRIC_REFLECT_ARTISTS || targetProf?.mood?.label in setOf("Меланхолия", "Чилл")
            val seedIsParty = seedPrimary in PARTY_TRASH_ARTISTS || targetProf?.mood?.label in setOf("Танцевальный", "Драйв")
            if (seedIsLyric && primaryArt in PARTY_TRASH_ARTISTS) continue
            if (seedIsParty && primaryArt in LYRIC_REFLECT_ARTISTS) continue

            val k = "$primaryArt|${item.title.lowercase()}"
            if (k in knownExactKeys || k in dislikedKeys || !isCleanMeta(item.artist, item.title, seedCyr)) continue
            attempts++

            var precomputedVec: FloatArray? = null
            if (usePreviewFirst && (seedVec != null || normTarget != null)) {
                val prevFile = StandaloneFetcher.downloadPreviewTemp(context, client, item.artist, item.title)
                if (prevFile != null) {
                    val pVec = try { OnnxAudioEmbedder.computeOnly(context, prevFile.absolutePath) } finally { prevFile.delete() }
                    if (pVec != null) {
                        val normP = WaveEngine.normalize(pVec)
                        val sSeed = if (seedVec != null && seedVec.size == normP.size) ClapAnchorScorer.scoreMatch(seedVec, seedProf, normP) else 0.50f
                        val sTarget = if (normTarget != null && normTarget.size == normP.size) ClapAnchorScorer.scoreMatch(normTarget, targetProf, normP) else sSeed
                        val hybridScore = sSeed * 0.55f + sTarget * 0.45f
                        val maxDisSim = dislikedVecs.maxOfOrNull { if (it.size == normP.size) WaveEngine.cosineSimilarity(normP, it) else 0f } ?: 0f
                        val minScore = if (logSource == "ПЛЕЙЛИСТЫ") 0.39f else 0.44f
                if (hybridScore < minScore || maxDisSim > 0.58f) {
                            rejectedByVibe++
                            seenWaveKeys.add(k)
                            prefs.edit().putString("seen_wave_keys", seenWaveKeys.toList().takeLast(700).joinToString(";;")).apply()
                            continue
                        }
                        precomputedVec = normP
                    }
                }
            }

            val vid = StandaloneFetcher.downloadStandalone(context, client, db, item, saveToMain = false) ?: continue
            if (vid in existingIds) continue
            val tr = db.getAllTracks().find { it.id == vid } ?: continue

            seenWaveKeys.add(k)
            prefs.edit().putString("seen_wave_keys", seenWaveKeys.toList().takeLast(700).joinToString(";;")).apply()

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
                val hybridScore = sSeed * 0.55f + sTarget * 0.45f
                val maxDisSim = dislikedVecs.maxOfOrNull { if (it.size == normCand.size) WaveEngine.cosineSimilarity(normCand, it) else 0f } ?: 0f
                val candProfTag = ClapAnchorScorer.getFullProfile(normCand)?.summary() ?: "-"

                AiDiagLog.log("$logSource/CLAP", "${item.artist} — ${item.title}: score=${String.format("%.2f", hybridScore)}, dis=${String.format("%.2f", maxDisSim)} [$candProfTag]")
                if (hybridScore < 0.48f || maxDisSim > 0.58f) {
                    rejectedByVibe++
                    try { if (tr.localPath.isNotEmpty()) File(tr.localPath).delete() } catch (_: Exception) {}
                    db.deleteTrackById(vid)
                    continue
                }
            }

            AiDiagLog.log("$logSource/OK", "В очередь эфира: ${item.artist} — ${item.title}")
            val updatedTr = if (candVec != null) tr.copy(embedding = candVec) else tr
            usedDiscoveryArtists.add(primaryArt)
            downloaded.add(updatedTr)
        }

        val profHint = targetProf?.summary() ?: "-"
        lastDebugInfo = "Эталон: $profHint | взято: ${downloaded.size}, отсеяно CLAP: $rejectedByVibe"
        return downloaded
    }
}
