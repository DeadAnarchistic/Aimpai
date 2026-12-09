package com.punk.aimpai

import kotlin.math.pow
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

    fun repelNegative(currentVec: FloatArray?, badVec: FloatArray?, beta: Float = 0.32f): FloatArray? {
        if (currentVec == null || badVec == null || currentVec.size != badVec.size) return currentVec
        return normalize(FloatArray(currentVec.size) { currentVec[it] - beta * badVec[it] })
    }

    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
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
        sessionDislikedIds: Set<Int>,
        seedCyrillic: Boolean? = null,
        seedVec: FloatArray? = null
    ): LocalTrack? {
        val basePool = allTracks.filter { it.id !in recentIds && it.id !in sessionDislikedIds && it.isDownloaded }
            .ifEmpty { allTracks.filter { it.id !in sessionDislikedIds && it.isDownloaded } }
        if (basePool.isEmpty()) return null

        val langPool = if (seedCyrillic != null) {
            basePool.filter { hasCyrillic("${it.artist} ${it.title}") == seedCyrillic }.ifEmpty { basePool }
        } else basePool

        val recentArtSet = recentArtists.takeLast(14).map { it.trim().lowercase() }.toSet()
        val freshArtistPool = langPool.filter { it.artist.trim().lowercase() !in recentArtSet }.ifEmpty { langPool }

        val normTarget = targetVec?.let { normalize(it) }
        val normSeed = seedVec?.let { normalize(it) } ?: normTarget
        val targetProf = normTarget?.let { ClapAnchorScorer.getFullProfile(it) }
        val seedProf = normSeed?.let { ClapAnchorScorer.getFullProfile(it) } ?: targetProf
        val dislikedVecs = disliked.mapNotNull { it.embedding }.map { normalize(it) }

        val scored = freshArtistPool.map { cand ->
            val rawVec = cand.embedding
            val normCand = if (rawVec != null && rawVec.isNotEmpty()) normalize(rawVec) else null

            val baseSim = if (normTarget != null && normCand != null && normCand.size == normTarget.size) {
                val rawSeedDot = if (normSeed != null && normSeed.size == normCand.size) cosineSimilarity(normSeed, normCand) else 0f
                if (rawSeedDot > 0.996f) {
                    0.05f
                } else {
                    val mTarget = ClapAnchorScorer.scoreMatch(normTarget, targetProf, normCand)
                    val mSeed = if (normSeed != null && normSeed.size == normCand.size) {
                        ClapAnchorScorer.scoreMatch(normSeed, seedProf, normCand)
                    } else mTarget
                    mTarget * 0.45f + mSeed * 0.55f
                }
            } else {
                0.15f + Random.nextFloat() * 0.04f
            }

            var maxDisSim = 0f
            if (normCand != null) {
                for (dVec in dislikedVecs) {
                    val d = cosineSimilarity(normCand, dVec)
                    if (d > maxDisSim) maxDisSim = d
                }
            }

            val weightBonus = ((cand.tasteWeight - 1.0f) * 0.06f).coerceIn(-0.12f, 0.12f)
            val dislikePenalty = if (maxDisSim > 0.58f) (maxDisSim - 0.58f) * 0.95f else 0f
            val jitter = Random.nextFloat() * 0.025f

            cand to (baseSim + weightBonus - dislikePenalty + jitter)
        }

        val strictPool = scored.filter { it.second >= 0.43f }.ifEmpty { scored }
        val topPool = strictPool.sortedByDescending { it.second }.take(5)
        if (topPool.size == 1) return topPool[0].first
        val weights = topPool.mapIndexed { idx, _ -> (topPool.size - idx).toDouble().pow(2.4) }
        val totalW = weights.sum()
        var r = Random.nextDouble() * totalW
        for (i in topPool.indices) {
            r -= weights[i]
            if (r <= 0.0) return topPool[i].first
        }
        return topPool.first().first
    }
}
