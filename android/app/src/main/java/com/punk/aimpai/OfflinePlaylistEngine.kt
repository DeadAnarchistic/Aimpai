package com.punk.aimpai

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.sqrt
import kotlin.random.Random

object OfflinePlaylistEngine {
    private const val CACHE_KEY = "cached_playlists_v150_json"
    private const val DATE_KEY = "last_pl_msk_date_v150"

    private val VIBE_POOLS = listOf(
        listOf("Ночной эфир" to "Поздний час, тишина и меланхолия", "После полуночи" to "Спокойные частоты для ночной дороги", "Низкие частоты" to "Спокойный, вязкий звук для усталой головы"),
        listOf("Гараж и перегруз" to "Плотный звук, ритм и резкий темп", "Белый шум" to "Быстрый темп, грязь и гитарный напор", "Без тормозов" to "Резкая подача и высокий ритм"),
        listOf("Вне эфира" to "Редкие треки и неочевидные связки", "Скрытая дорожка" to "То, что редко попадает в основной поток", "Другая сторона" to "Неожиданный срез твоей медиатеки и находок")
    )

    fun recordPlay(context: Context, db: LocalDatabase, trackId: Int, completionRatio: Float = 1.0f) {
        db.writableDatabase.execSQL(
            "UPDATE tracks SET play_count = play_count + 1, last_accessed = ? WHERE id = ?",
            arrayOf(System.currentTimeMillis(), trackId)
        )
        runCatching { db.logPlayEvent(trackId, completionRatio) }
        if (trackId < 1_000_000) {
            val prefs = context.getSharedPreferences("aimpai_prefs", Context.MODE_PRIVATE)
            val set = (prefs.getString("pending_plays", "") ?: "").split(",").filter { it.isNotBlank() }.toMutableList()
            set.add(trackId.toString())
            prefs.edit().putString("pending_plays", set.takeLast(100).joinToString(",")).apply()
        }
    }

    fun popPendingPlays(context: Context): List<Int> {
        val prefs = context.getSharedPreferences("aimpai_prefs", Context.MODE_PRIVATE)
        val ids = (prefs.getString("pending_plays", "") ?: "").split(",").mapNotNull { it.toIntOrNull() }
        prefs.edit().remove("pending_plays").apply()
        return ids
    }

    fun saveCachedPlaylists(context: Context, list: List<DailyPlaylistUi>) {
        val arr = JSONArray()
        list.forEach { p ->
            arr.put(JSONObject().apply {
                put("slug", p.slug); put("title", p.title); put("subtitle", p.subtitle); put("updatedAt", p.updatedAt)
                put("ids", JSONArray(p.tracks.map { it.id }))
            })
        }
        context.getSharedPreferences("aimpai_prefs", Context.MODE_PRIVATE).edit().putString(CACHE_KEY, arr.toString()).apply()
    }

    private fun pickDiverseAnchors(pool: List<LocalTrack>, recentAffinity: Map<Int, Float>, count: Int): List<LocalTrack> {
        val candidates = pool.filter { it.embedding != null && it.tasteWeight >= 0.85f }
            .map { it to ((recentAffinity[it.id] ?: 0f) + Random.nextFloat() * 0.6f) }
            .sortedByDescending { it.second }
            .map { it.first }
        if (candidates.isEmpty()) return emptyList()
        val chosen = mutableListOf(candidates.first())
        for (cand in candidates.drop(1)) {
            if (chosen.size >= count) break
            val maxSim = chosen.maxOf { cosine(it.embedding, cand.embedding) }
            if (maxSim < 0.54f && chosen.none { it.artist.equals(cand.artist, ignoreCase = true) }) {
                chosen.add(cand)
            }
        }
        if (chosen.size < count) {
            for (cand in candidates) {
                if (chosen.size >= count) break
                if (chosen.none { it.id == cand.id }) chosen.add(cand)
            }
        }
        return chosen
    }

    private fun takeArtistCapped(scored: List<Pair<LocalTrack, Float>>, limit: Int, maxPerArtist: Int = 2): List<LocalTrack> {
        val out = mutableListOf<LocalTrack>()
        val counts = mutableMapOf<String, Int>()
        for ((tr, _) in scored.sortedByDescending { it.second }) {
            if (out.size >= limit) break
            val key = tr.artist.trim().lowercase()
            val c = counts[key] ?: 0
            if (c < maxPerArtist) {
                out.add(tr)
                counts[key] = c + 1
            }
        }
        return out
    }

    fun currentMskDateKey(): String {
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("Europe/Moscow")
        return fmt.format(java.util.Date())
    }

    fun shouldRefreshDailyMsk(context: Context): Boolean {
        val prefs = context.getSharedPreferences("aimpai_prefs", Context.MODE_PRIVATE)
        val savedDate = prefs.getString(DATE_KEY, "") ?: ""
        val todayMsk = currentMskDateKey()
        if (savedDate != todayMsk) return true
        val raw = prefs.getString(CACHE_KEY, null) ?: return true
        return !raw.contains("50/50")
    }

    fun markRefreshedTodayMsk(context: Context) {
        context.getSharedPreferences("aimpai_prefs", Context.MODE_PRIVATE)
            .edit().putString(DATE_KEY, currentMskDateKey()).apply()
    }

    private fun computeRecentTasteProfile(db: LocalDatabase?, allTracks: List<LocalTrack>): Pair<Map<Int, Float>, FloatArray?> {
        val events = runCatching { db?.getRecentPlayEvents(days = 4) }.getOrNull().orEmpty()
        if (events.isEmpty()) return emptyMap<Int, Float>() to null
        val byId = allTracks.associateBy { it.id }
        val now = System.currentTimeMillis()
        val affinity = mutableMapOf<Int, Float>()
        var accVec: FloatArray? = null
        var weightSum = 0f

        for (ev in events) {
            val ageHours = ((now - ev.playedAt).coerceAtLeast(0L) / 3_600_000f)
            val recency = (1f / (1f + ageHours / 36f))
            val quality = if (ev.completionRatio >= 0.65f) 1.2f else 0.35f
            val w = recency * quality
            affinity[ev.trackId] = (affinity[ev.trackId] ?: 0f) + w
            val emb = byId[ev.trackId]?.embedding ?: continue
            if (accVec == null) accVec = FloatArray(emb.size)
            if (accVec.size == emb.size) {
                for (i in emb.indices) accVec[i] += emb[i] * w
                weightSum += w
            }
        }
        val normVec = if (accVec != null && weightSum > 1e-5f) {
            WaveEngine.normalize(FloatArray(accVec.size) { accVec[it] / weightSum })
        } else null
        return affinity to normVec
    }

    fun loadOrGenerateOffline(context: Context, allTracks: List<LocalTrack>, forceNew: Boolean = false, db: LocalDatabase? = null): List<DailyPlaylistUi> {
        val byId = allTracks.associateBy { it.id }
        if (!forceNew) {
            val raw = context.getSharedPreferences("aimpai_prefs", Context.MODE_PRIVATE).getString(CACHE_KEY, null)
            if (!raw.isNullOrEmpty()) {
                try {
                    val arr = JSONArray(raw)
                    val loaded = (0 until arr.length()).mapNotNull { i ->
                        val o = arr.getJSONObject(i)
                        val idsArr = o.getJSONArray("ids")
                        val trs = (0 until idsArr.length()).mapNotNull { j -> byId[idsArr.getInt(j)] }
                        if (trs.isEmpty()) null else DailyPlaylistUi(o.getString("slug"), o.getString("title"), o.getString("subtitle"), o.optString("updatedAt", "Офлайн"), trs)
                    }
                    if (loaded.isNotEmpty()) return loaded
                } catch (_: Exception) {}
            }
        }
        val pool = allTracks.filter { it.isDownloaded }.ifEmpty { allTracks.filter { it.isPinned } }
        if (pool.isEmpty()) return emptyList()

        val (recentAffinity, recentTasteVec) = computeRecentTasteProfile(db, allTracks)
        val dailyScored = pool.map { tr ->
            val histBoost = (recentAffinity[tr.id] ?: 0f).coerceAtMost(1.8f)
            val vecSim = if (recentTasteVec != null && tr.embedding != null && recentTasteVec.size == tr.embedding.size) {
                cosine(recentTasteVec, tr.embedding) * 0.85f
            } else 0f
            val total = tr.playCount * 0.25f + tr.tasteWeight * 1.15f + histBoost + vecSim + Random.nextFloat() * 0.35f
            tr to total
        }
        val dailyTracks = takeArtistCapped(dailyScored, 16, maxPerArtist = 2)
        val result = mutableListOf(DailyPlaylistUi("daily", "Плейлист дня", "На основе прослушиваний за последние дни", "Локально", dailyTracks))

        val anchors = pickDiverseAnchors(pool, recentAffinity, 3)
        anchors.forEachIndexed { idx, anchor ->
            val (title, sub) = VIBE_POOLS[idx % VIBE_POOLS.size].random()
            val isHiddenGem = idx == 2
            val scored = pool.map { tr ->
                val sim = cosine(anchor.embedding, tr.embedding)
                val rareBonus = if (isHiddenGem && tr.playCount == 0) 0.14f else 0f
                val recentBoost = ((recentAffinity[tr.id] ?: 0f) * 0.08f).coerceAtMost(0.20f)
                val tasteBonus = ((tr.tasteWeight - 1.0f) * 0.08f).coerceIn(-0.10f, 0.12f)
                tr to (sim + rareBonus + recentBoost + tasteBonus + Random.nextFloat() * 0.06f)
            }
            val similar = takeArtistCapped(scored, 15, maxPerArtist = 2)
            result.add(DailyPlaylistUi("vibe_$idx", title, sub, "Локально", similar))
        }
        saveCachedPlaylists(context, result)
        return result
    }

    suspend fun generateAutonomousWithDiscoveries(context: Context, db: LocalDatabase): List<DailyPlaylistUi> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        try {
            val base = loadOrGenerateOffline(context, db.getAllTracks(), forceNew = true, db = db)
            if (base.isEmpty()) return@withContext base
            val client = okhttp3.OkHttpClient.Builder()
                .connectTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
                .build()
            val seen = java.util.Collections.synchronizedSet(db.getAllTracks().map { it.id }.toMutableSet())

            AiDiagLog.log("ПЛЕЙЛИСТЫ", "Запуск ночной/дневной сборки подборок 50/50 (МСК ${currentMskDateKey()})...")
            val enriched = base.toMutableList()
            for (idx in enriched.indices) {
                if (MobileAiCurator.pauseForLiveWave) { AiDiagLog.log("ПЛЕЙЛИСТЫ", "Сборка подборок уступила приоритет онлайн-волне"); break }
                val pl = enriched[idx]
                val anchor = pl.tracks.firstOrNull { it.embedding != null } ?: pl.tracks.firstOrNull() ?: continue
                val batch = kotlinx.coroutines.withTimeoutOrNull(45_000L) {
                    runCatching {
                        MobileAiCurator.buildAutonomousWaveBatch(
                            context, client, db, anchor, seen.toSet(), limit = 6, targetVec = anchor.embedding, logSource = "ПЛЕЙЛИСТЫ"
                        )
                    }.getOrDefault(emptyList())
                } ?: emptyList()
                seen.addAll(batch.map { it.id })
                if (batch.isNotEmpty()) {
                    val ownPart = pl.tracks.take(6)
                    val aiPart = batch.take(6)
                    val mixed = mutableListOf<LocalTrack>()
                    val maxLen = maxOf(ownPart.size, aiPart.size)
                    for (i in 0 until maxLen) {
                        if (i < ownPart.size) mixed.add(ownPart[i])
                        if (i < aiPart.size) mixed.add(aiPart[i])
                    }
                    enriched[idx] = pl.copy(updatedAt = "50/50 • Обновлено в 00:00 МСК", tracks = mixed)
                    saveCachedPlaylists(context, enriched)
                    AiDiagLog.log("ПЛЕЙЛИСТЫ", "Собрана подборка [${pl.title}]: ${ownPart.size} из коллекции + ${aiPart.size} рекомендаций")
                }
            }
            saveCachedPlaylists(context, enriched)
            if (enriched.any { it.tracks.any { t -> !t.isPinned } }) markRefreshedTodayMsk(context)
            enriched
        } catch (e: Throwable) {
            AiDiagLog.error("ПЛЕЙЛИСТЫ", "Сбой генерации подборок", e)
            loadOrGenerateOffline(context, db.getAllTracks(), forceNew = true, db = db)
        }
    }

    private fun cosine(a: FloatArray?, b: FloatArray?): Float {
        if (a == null || b == null || a.size != b.size) return 0f
        var dot = 0f; var na = 0f; var nb = 0f
        for (i in a.indices) { dot += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i] }
        val denom = sqrt(na) * sqrt(nb)
        return if (denom > 1e-6f) dot / denom else 0f
    }
}
