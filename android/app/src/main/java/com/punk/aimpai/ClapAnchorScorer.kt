package com.punk.aimpai

import android.content.Context
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

object ClapAnchorScorer {
    data class Profile(val vec: FloatArray, val label: String)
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
            } catch (_: Throwable) {}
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
        return Profile(profVec, labels[topIdx])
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
        val audioScore = max(0f, min(1f, (rawDot + 0.2f) / 1.1f))
        if (!loaded || targetProf == null) return rawDot
        val candProf = getFullProfile(candVec) ?: return rawDot

        val moodDot = WaveEngine.cosineSimilarity(targetProf.mood.vec, candProf.mood.vec)
        val moodScore = max(0f, min(1f, (moodDot + 1f) / 2f))

        val genreDot = WaveEngine.cosineSimilarity(targetProf.genre.vec, candProf.genre.vec)
        val genreScore = max(0f, min(1f, (genreDot + 1f) / 2f))

        val eraDot = WaveEngine.cosineSimilarity(targetProf.era.vec, candProf.era.vec)
        val eraScore = max(0f, min(1f, (eraDot + 1f) / 2f))

        var score = 0.50f * audioScore + 0.20f * moodScore + 0.15f * genreScore + 0.15f * eraScore
        if (genreScore < 0.50f) score *= 0.45f
        if (targetProf.mood.label != candProf.mood.label && moodScore < 0.50f) score *= 0.50f
        if (targetProf.era.label != candProf.era.label && eraScore < 0.53f) score *= 0.45f
        return score
    }
}
