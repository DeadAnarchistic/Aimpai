package com.punk.aimpai

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.sqrt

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

        val dailyTracks = pool.map { it to (it.playCount * 0.4f + it.tasteWeight + (0..10).random() * 0.08f) }.sortedByDescending { it.second }.take(16).map { it.first }
        val result = mutableListOf(DailyPlaylistUi("daily", "Плейлист дня", "На основе твоих недавних прослушиваний", "Локально", dailyTracks))

        val anchors = pool.filter { it.embedding != null }.shuffled().take(3)
        anchors.forEachIndexed { idx, anchor ->
            val (title, sub) = VIBE_POOLS[idx % VIBE_POOLS.size].random()
            val similar = pool.map { tr -> tr to (cosine(anchor.embedding, tr.embedding) + (0..10).random() * 0.03f) }.sortedByDescending { it.second }.take(15).map { it.first }
            result.add(DailyPlaylistUi("vibe_$idx", title, sub, "Локально", similar))
        }
        saveCachedPlaylists(context, result)
        return result
    }

    suspend fun generateAutonomousWithDiscoveries(context: Context, db: LocalDatabase): List<DailyPlaylistUi> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        try {
            val base = loadOrGenerateOffline(context, db.getAllTracks(), forceNew = true)
            if (base.isEmpty()) return@withContext base
            val seeds = db.getAllTracks().filter { it.isDownloaded && it.isPinned }.shuffled().take(3)
            if (seeds.isEmpty()) return@withContext base
            val client = okhttp3.OkHttpClient()
            val seen = db.getAllTracks().map { it.id }.toMutableSet()
            val discoveries = mutableListOf<LocalTrack>()
            for (sd in seeds) {
                val batch = MobileAiCurator.buildAutonomousWaveBatch(context, client, db, sd, seen + discoveries.map { it.id }, limit = 4)
                discoveries.addAll(batch)
            }
            if (discoveries.isEmpty()) return@withContext base
            var globalIdx = 0
            val enriched = base.map { pl ->
                val sub = mutableListOf<LocalTrack>()
                repeat(4) {
                    if (discoveries.isNotEmpty()) {
                        sub.add(discoveries[globalIdx % discoveries.size])
                        globalIdx++
                    }
                }
                val uniqueSub = sub.distinctBy { it.id }
                var di = 0
                val mixed = mutableListOf<LocalTrack>()
                for ((i, tr) in pl.tracks.withIndex()) {
                    mixed.add(tr)
                    if (i % 3 == 0 && di < uniqueSub.size) mixed.add(uniqueSub[di++])
                }
                pl.copy(updatedAt = "Автономный ИИ", tracks = mixed.take(15))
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
