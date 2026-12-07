package com.punk.aimpai

import kotlin.math.sqrt
import kotlin.random.Random

object WaveEngine {

    fun normalize(v: FloatArray): FloatArray {
        var norm = 0f
        for (x in v) norm += x * x
        val s = sqrt(norm)
        return if (s > 1e-8f) FloatArray(v.size) { v[it] / s } else v.copyOf()
    }

    fun blendPositive(currentVec: FloatArray?, trackVec: FloatArray?, alpha: Float = 0.28f): FloatArray? {
        if (trackVec == null) return currentVec
        if (currentVec == null || currentVec.size != trackVec.size) return normalize(trackVec)
        return normalize(FloatArray(currentVec.size) { (1f - alpha) * currentVec[it] + alpha * trackVec[it] })
    }

    fun repelNegative(currentVec: FloatArray?, badVec: FloatArray?, beta: Float = 0.35f): FloatArray? {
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

    fun pickNextTrack(
        targetVec: FloatArray?,
        allTracks: List<LocalTrack>,
        disliked: List<DislikedTrack>,
        recentIds: Set<Int>,
        recentArtists: List<String>,
        sessionDislikedIds: Set<Int>
    ): LocalTrack? {
        val pool = allTracks.filter { it.id !in recentIds && it.id !in sessionDislikedIds && it.isDownloaded }
            .ifEmpty { allTracks.filter { it.id !in sessionDislikedIds && it.isDownloaded } }
        if (pool.isEmpty()) return null
        if (targetVec == null) return pool.random()

        val dislikedVecs = disliked.mapNotNull { it.embedding }
        val recent8 = recentArtists.takeLast(8).map { it.trim().lowercase() }

        val scored = pool.mapNotNull { cand ->
            val candVec = cand.embedding ?: return@mapNotNull null
            val sim = cosineSimilarity(targetVec, candVec)
            if (sim > 0.985f) return@mapNotNull null

            var maxDisSim = 0f
            for (dVec in dislikedVecs) {
                val d = cosineSimilarity(candVec, dVec)
                if (d > maxDisSim) maxDisSim = d
            }

            val weightBonus = ((cand.tasteWeight - 1.0f) * 0.14f).coerceIn(-0.20f, 0.25f)
            val rarityBonus = when {
                cand.playCount == 0 -> 0.06f
                cand.playCount <= 2 -> 0.03f
                else -> 0f
            }
            val dislikePenalty = if (maxDisSim > 0.68f) (maxDisSim - 0.68f) * 0.75f else 0f
            val artLower = cand.artist.trim().lowercase()
            val artIdx = recent8.lastIndexOf(artLower)
            val artistPenalty = if (artIdx >= 0) 0.12f + (artIdx + 1) * 0.03f else 0f

            val jitter = Random.nextFloat() * 0.04f
            cand to (sim + weightBonus + rarityBonus - dislikePenalty - artistPenalty + jitter)
        }

        if (scored.isEmpty()) return pool.random()
        val topPool = scored.sortedByDescending { it.second }.take(6)
        return topPool[Random.nextInt(topPool.size)].first
    }
}
