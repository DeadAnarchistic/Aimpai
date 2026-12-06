package com.punk.aimpai

import java.io.File
import kotlin.math.sqrt
import kotlin.random.Random

object WaveEngine {

    private fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f
        var dot = 0f
        var normA = 0f
        var normB = 0f
        for (i in a.indices) {
            dot += a[i] * b[i]
            normA += a[i] * a[i]
            normB += b[i] * b[i]
        }
        val denom = sqrt(normA) * sqrt(normB)
        return if (denom > 1e-8f) dot / denom else 0f
    }

    fun pickNextTrackForSeed(
        seed: LocalTrack,
        allTracks: List<LocalTrack>,
        disliked: List<DislikedTrack>,
        recentIds: Set<Int>
    ): LocalTrack? {
        val candidates = allTracks.filter {
            it.id != seed.id && it.id !in recentIds && File(it.localPath).exists()
        }
        if (candidates.isEmpty()) return null

        val seedVec = seed.embedding ?: return candidates.random()
        val dislikedVecs = disliked.mapNotNull { it.embedding }

        val scored = candidates.mapNotNull { cand ->
            val candVec = cand.embedding ?: return@mapNotNull null
            val sim = cosineSimilarity(seedVec, candVec)

            if (sim > 0.96f) return@mapNotNull null

            var maxDislikeSim = 0f
            for (dVec in dislikedVecs) {
                val dSim = cosineSimilarity(candVec, dVec)
                if (dSim > maxDislikeSim) maxDislikeSim = dSim
            }
            if (maxDislikeSim > 0.85f) return@mapNotNull null

            val weightBonus = ((cand.tasteWeight - 1.0f) * 0.12f).coerceIn(-0.15f, 0.20f)
            val dislikePenalty = if (maxDislikeSim > 0.70f) (maxDislikeSim - 0.70f) * 0.5f else 0f
            val finalScore = sim + weightBonus - dislikePenalty

            cand to finalScore
        }

        if (scored.isEmpty()) return candidates.random()

        val topPool = scored.sortedByDescending { it.second }.take(7)
        return topPool[Random.nextInt(topPool.size)].first
    }
}
