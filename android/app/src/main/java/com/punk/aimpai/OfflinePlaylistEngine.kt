package com.punk.aimpai

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.sqrt
import kotlin.random.Random

object OfflinePlaylistEngine {
    private val VIBE_POOLS = listOf(
        listOf("Ночной эфир" to "Поздний час, тишина и меланхолия", "После полуночи" to "Спокойные частоты для ночной дороги", "Низкие частоты" to "Спокойный, вязкий звук для усталой головы"),
        listOf("Гараж и перегруз" to "Плотный звук, ритм и резкий темп", "Белый шум" to "Быстрый темп, грязь и гитарный напор", "Без тормозов" to "Резкая подача и высокий ритм"),
        listOf("Вне эфира" to "Редкие треки и неочевидные связки", "Скрытая дорожка" to "То, что редко попадает в основной поток", "Другая сторона" to "Неожиданный срез твоей медиатеки и находок")
    )

    fun recordPlay(context: Context, db: LocalDatabase, trackId: Int) {
        db.writableDatabase.execSQL("UPDATE tracks SET play_count = play_count + 1, last_accessed = ? WHERE id = ?", arrayOf(System.currentTimeMillis(), trackId))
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
        context.getSharedPreferences("aimpai_prefs", Context.MODE_PRIVATE).edit().putString("cached_playlists_json", arr.toString()).apply()
    }

    private fun pickDiverseAnchors(pool: List<LocalTrack>, count: Int): List<LocalTrack> {
        val candidates = pool.filter { it.embedding != null && it.tasteWeight >= 0.9f }.shuffled()
        if (candidates.isEmpty()) return emptyList()
        val chosen = mutableListOf(candidates.first())
        for (cand in candidates.drop(1)) {
            if (chosen.size >= count) break
            val maxSim = chosen.maxOf { cosine(it.embedding, cand.embedding) }
            if (maxSim < 0.52f && chosen.none { it.artist.equals(cand.artist, ignoreCase = true) }) {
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

    fun loadOrGenerateOffline(context: Context, allTracks: List<LocalTrack>, forceNew: Boolean = false): List<DailyPlaylistUi> {
        val byId = allTracks.associateBy { it.id }
        if (!forceNew) {
            val raw = context.getSharedPreferences("aimpai_prefs", Context.MODE_PRIVATE).getString("cached_playlists_json", null)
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

        val dailyScored = pool.map { it to (it.playCount * 0.35f + it.tasteWeight * 1.1f + Random.nextFloat() * 0.65f) }
        val dailyTracks = takeArtistCapped(dailyScored, 16, maxPerArtist = 2)
        val result = mutableListOf(DailyPlaylistUi("daily", "Плейлист дня", "На основе твоих предпочтений и ритма", "Локально", dailyTracks))

        val anchors = pickDiverseAnchors(pool, 3)
        anchors.forEachIndexed { idx, anchor ->
            val (title, sub) = VIBE_POOLS[idx % VIBE_POOLS.size].random()
            val isHiddenGem = idx == 2
            val scored = pool.map { tr ->
                val sim = cosine(anchor.embedding, tr.embedding)
                val rareBonus = if (isHiddenGem && tr.playCount == 0) 0.12f else 0f
                val tasteBonus = ((tr.tasteWeight - 1.0f) * 0.08f).coerceIn(-0.10f, 0.12f)
                tr to (sim + rareBonus + tasteBonus + Random.nextFloat() * 0.06f)
            }
            val similar = takeArtistCapped(scored, 15, maxPerArtist = 2)
            result.add(DailyPlaylistUi("vibe_$idx", title, sub, "Локально", similar))
        }
        saveCachedPlaylists(context, result)
        return result
    }

    suspend fun generateAutonomousWithDiscoveries(context: Context, db: LocalDatabase): List<DailyPlaylistUi> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        try {
            val base = loadOrGenerateOffline(context, db.getAllTracks(), forceNew = true)
            if (base.isEmpty()) return@withContext base
            val client = okhttp3.OkHttpClient()
            val seen = db.getAllTracks().map { it.id }.toMutableSet()

            val enriched = base.map { pl ->
                val anchor = pl.tracks.firstOrNull { it.embedding != null } ?: pl.tracks.firstOrNull()
                if (anchor == null) {
                    pl
                } else {
                    val batch = MobileAiCurator.buildAutonomousWaveBatch(
                        context, client, db, anchor, seen, limit = 3, targetVec = anchor.embedding
                    )
                    seen.addAll(batch.map { it.id })
                    if (batch.isEmpty()) {
                        pl
                    } else {
                        var di = 0
                        val mixed = mutableListOf<LocalTrack>()
                        for ((i, tr) in pl.tracks.withIndex()) {
                            mixed.add(tr)
                            if (i % 3 == 1 && di < batch.size) mixed.add(batch[di++])
                        }
                        pl.copy(updatedAt = "Автономный ИИ", tracks = mixed.take(15))
                    }
                }
            }
            saveCachedPlaylists(context, enriched)
            enriched
        } catch (_: Throwable) {
            loadOrGenerateOffline(context, db.getAllTracks(), forceNew = true)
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
