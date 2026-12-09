package com.punk.aimpai

import android.content.Context
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

object ClapAnchorScorer {
    data class Profile(val vec: FloatArray, val label: String, val topScore: Float)
    data class FullProfile(val mood: Profile, val genre: Profile, val era: Profile) {
        fun summary(): String = "${genre.label} | ${mood.label} | ${era.label}"
    }

    @Volatile private var loaded = false
    private val profileCache = ConcurrentHashMap<Long, FullProfile>()
    private var moodLabels: List<String> = emptyList()
    private var moodMatrix: Array<FloatArray> = emptyArray()
    private var genreLabels: List<String> = emptyList()
    private var genreMatrix: Array<FloatArray> = emptyArray()
    private var eraLabels: List<String> = emptyList()
    private var eraMatrix: Array<FloatArray> = emptyArray()

    fun ensureLoaded(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            try {
                val raw = context.assets.open("clap_anchors.json").bufferedReader().use { it.readText() }
                val obj = JSONObject(raw)
                moodLabels = parseLabels(obj, "mood_labels")
                moodMatrix = parseMatrix(obj, "mood_matrix")
                genreLabels = parseLabels(obj, "genre_labels")
                genreMatrix = parseMatrix(obj, "genre_matrix")
                eraLabels = parseLabels(obj, "era_labels")
                eraMatrix = parseMatrix(obj, "era_matrix")
                loaded = moodMatrix.isNotEmpty() && genreMatrix.isNotEmpty() && eraMatrix.isNotEmpty()
            } catch (e: Throwable) {
                AiDiagLog.error("CLAP", "Ошибка загрузки clap_anchors.json", e)
            }
        }
    }

    private fun parseLabels(obj: JSONObject, key: String): List<String> {
        val arr = obj.optJSONArray(key) ?: return emptyList()
        return List(arr.length()) { arr.getString(it) }
    }

    private fun parseMatrix(obj: JSONObject, key: String): Array<FloatArray> {
        val arr = obj.optJSONArray(key) ?: return emptyArray()
        return Array(arr.length()) { i ->
            val row = arr.getJSONArray(i)
            FloatArray(row.length()) { j -> row.getDouble(j).toFloat() }
        }
    }

    private fun getAnchorProfile(audioVec: FloatArray, labels: List<String>, matrix: Array<FloatArray>): Profile? {
        if (!loaded || matrix.isEmpty() || matrix[0].size != audioVec.size) return null
        val sims = FloatArray(matrix.size) { r ->
            var dot = 0f
            val row = matrix[r]
            for (c in audioVec.indices) dot += row[c] * audioVec[c]
            dot
        }
        var topIdx = 0
        var sum = 0f
        for (i in sims.indices) {
            if (sims[i] > sims[topIdx]) topIdx = i
            sum += sims[i]
        }
        val mean = sum / sims.size
        val centered = FloatArray(sims.size) { sims[it] - mean }
        var sq = 0f
        for (v in centered) sq += v * v
        val norm = sqrt(sq)
        val profVec = if (norm > 1e-8f) {
            FloatArray(centered.size) { centered[it] / norm }
        } else {
            WaveEngine.normalize(sims)
        }
        return Profile(profVec, labels[topIdx], sims[topIdx])
    }

    fun getFullProfile(audioVec: FloatArray): FullProfile? {
        if (!loaded || audioVec.isEmpty()) return null
        val key = (audioVec.contentHashCode().toLong() shl 32) or (audioVec.size.toLong() and 0xffffffffL)
        profileCache[key]?.let { return it }
        val normAudio = WaveEngine.normalize(audioVec)
        val m = getAnchorProfile(normAudio, moodLabels, moodMatrix) ?: return null
        val g = getAnchorProfile(normAudio, genreLabels, genreMatrix) ?: return null
        val e = getAnchorProfile(normAudio, eraLabels, eraMatrix) ?: return null
        return FullProfile(m, g, e).also { if (profileCache.size < 4000) profileCache[key] = it }
    }

    fun scoreMatch(targetVec: FloatArray, targetProf: FullProfile?, candVec: FloatArray): Float {
        val rawDot = WaveEngine.cosineSimilarity(targetVec, candVec)
        // Калиброванная шкала под реальный разброс CLAP (0.45..0.95) с усилением близких треков
        val linearAudio = ((rawDot - 0.84f) / 0.145f).coerceIn(0f, 1f)
        val audioScore = linearAudio.pow(1.6f)
        if (!loaded || targetProf == null) return audioScore
        val candProf = getFullProfile(candVec) ?: return audioScore

        val moodDot = WaveEngine.cosineSimilarity(targetProf.mood.vec, candProf.mood.vec)
        val moodScore = max(0f, min(1f, (moodDot + 1f) / 2f))

        val genreDot = WaveEngine.cosineSimilarity(targetProf.genre.vec, candProf.genre.vec)
        val genreScore = max(0f, min(1f, (genreDot + 1f) / 2f))

        val eraDot = WaveEngine.cosineSimilarity(targetProf.era.vec, candProf.era.vec)
        val eraScore = max(0f, min(1f, (eraDot + 1f) / 2f))

        var score = 0.46f * audioScore + 0.27f * moodScore + 0.19f * genreScore + 0.08f * eraScore

        val calmMoods = setOf("Меланхолия", "Чилл", "Спокойный", "Атмосферный")
        val aggressiveMoods = setOf("Драйв", "Танцевальный", "Мрачный", "Агрессивный", "Энергичный")
        val aggressiveGenres = setOf("Метал", "Фонк", "Электроника", "Панк", "Хардкор")

        val tCalm = targetProf.mood.label in calmMoods
        val cCalm = candProf.mood.label in calmMoods
        val cAgg = candProf.mood.label in aggressiveMoods || candProf.genre.label in aggressiveGenres
        val tAgg = targetProf.mood.label in aggressiveMoods || targetProf.genre.label in aggressiveGenres

        if (tCalm && cAgg) {
            score *= if (moodDot < 0.45f) 0.22f else 0.45f
        } else if (tAgg && cCalm && moodDot < 0.45f) {
            score *= 0.28f
        }

        if (targetProf.genre.label != candProf.genre.label) {
            score *= if (genreDot < 0.40f) 0.50f else 0.82f
        }
        if (targetProf.mood.label != candProf.mood.label) {
            score *= if (moodDot < 0.45f) 0.52f else 0.84f
        }
        return score.coerceIn(0f, 0.98f)
    }
}
