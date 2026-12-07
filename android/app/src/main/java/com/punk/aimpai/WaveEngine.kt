package com.punk.aimpai

import kotlin.math.sqrt
import kotlin.random.Random

object WaveEngine {
    private val CYR_RX = Regex("[а-яА-ЯёЁ]")

    fun hasCyrillic(text: String): Boolean = CYR_RX.containsMatchIn(text)

    fun normalize(v: FloatArray): FloatArray {
        var norm = 0f
        for (x in v) norm += x * x
        val s = sqrt(norm)
        return if (s > 1e-8f) FloatArray(v.size) { v[it] / s } else v.copyOf()
    }

    fun blendPositive(currentVec: FloatArray?, trackVec: FloatArray?, alpha: Float = 0.22f): FloatArray? {
        if (trackVec == null) return currentVec
        if (currentVec == null || currentVec.size != trackVec.size) return normalize(trackVec)
        return normalize(FloatArray(currentVec.size) { (1f - alpha) * currentVec[it] + alpha * trackVec[it] })
    }

    fun repelNegative(currentVec: FloatArray?, badVec: FloatArray?, beta: Float = 0.30f): FloatArray? {
        if (currentVec == null || badVec == null || currentVec.size != badVec.size) return currentVec
        return normalize(FloatArray(currentVec.size) { currentVec[it] - beta * badVec[it] })
    }

    private fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f
        var dot = 0f; var normA = 0f; var normB = 0f
        for (i in a.indices) { dot += a[i] * b[i]; normA += a[i] * a[i]; normB += b[i] * b[i] }
        val denom = sqrt(normA) * sqrt(normB)
        return if (denom > 1e-8f) dot / denom else 0f
    }

    private fun computeMeanVec(tracks: List<LocalTrack>): FloatArray? {
        val vecs = tracks.mapNotNull { it.embedding }.filter { it.isNotEmpty() }
        if (vecs.size < 5) return null
        val dim = vecs[0].size
        val mean = FloatArray(dim)
        var count = 0
        for (v in vecs) {
            if (v.size == dim) {
                for (i in 0 until dim) mean[i] += v[i]
                count++
            }
        }
        if (count == 0) return null
        for (i in 0 until dim) mean[i] /= count.toFloat()
        return mean
    }

    private fun centerAndNorm(v: FloatArray, mean: FloatArray?): FloatArray {
        if (mean == null || v.size != mean.size) return normalize(v)
        return normalize(FloatArray(v.size) { v[it] - mean[it] })
    }

    fun pickNextTrack(
        targetVec: FloatArray?,
        allTracks: List<LocalTrack>,
        disliked: List<DislikedTrack>,
        recentIds: Set<Int>,
        recentArtists: List<String>,
        sessionDislikedIds: Set<Int>,
        seedCyrillic: Boolean? = null
    ): LocalTrack? {
        val basePool = allTracks.filter { it.id !in recentIds && it.id !in sessionDislikedIds && it.isDownloaded }
            .ifEmpty { allTracks.filter { it.id !in sessionDislikedIds && it.isDownloaded } }
        if (basePool.isEmpty()) return null

        val langPool = if (seedCyrillic != null) {
            basePool.filter { hasCyrillic("${it.artist} ${it.title}") == seedCyrillic }.ifEmpty { basePool }
        } else basePool

        if (targetVec == null) return langPool.random()

        val meanVec = computeMeanVec(allTracks)
        val centeredTarget = centerAndNorm(targetVec, meanVec)
        val dislikedVecs = disliked.mapNotNull { it.embedding }.map { centerAndNorm(it, meanVec) }
        val recent8 = recentArtists.takeLast(8).map { it.trim().lowercase() }

        val scored = langPool.mapNotNull { cand ->
            val rawVec = cand.embedding ?: return@mapNotNull null
            if (cosineSimilarity(targetVec, rawVec) > 0.992f) return@mapNotNull null
            val candCentered = centerAndNorm(rawVec, meanVec)
            val sim = cosineSimilarity(centeredTarget, candCentered)

            var maxDisSim = 0f
            for (dVec in dislikedVecs) {
                val d = cosineSimilarity(candCentered, dVec)
                if (d > maxDisSim) maxDisSim = d
            }

            val weightBonus = ((cand.tasteWeight - 1.0f) * 0.03f).coerceIn(-0.05f, 0.05f)
            val dislikePenalty = if (maxDisSim > 0.50f) (maxDisSim - 0.50f) * 0.70f else 0f
            val artLower = cand.artist.trim().lowercase()
            val artIdx = recent8.lastIndexOf(artLower)
            val artistPenalty = if (artIdx >= 0) 0.16f + (artIdx + 1) * 0.04f else 0f

            cand to (sim + weightBonus - dislikePenalty - artistPenalty)
        }

        if (scored.isEmpty()) return langPool.random()
        val topPool = scored.sortedByDescending { it.second }.take(2)
        return topPool[Random.nextInt(topPool.size)].first
    }
}
