package com.punk.aimpai

import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.random.Random

object WaveEngine {
    private val globalRecentWaveIds = ArrayDeque<Int>(160)
    fun resetMemory() { globalRecentWaveIds.clear() }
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
        seedVec: FloatArray? = null,
        sessionDepth: Int = 0
    ): LocalTrack? {
        val combinedRecent = recentIds + globalRecentWaveIds
        val basePool = allTracks.filter { it.id !in combinedRecent && it.id !in sessionDislikedIds && it.isDownloaded }
            .ifEmpty { allTracks.filter { it.id !in recentIds && it.id !in sessionDislikedIds && it.isDownloaded } }
            .ifEmpty { allTracks.filter { it.id !in sessionDislikedIds && it.isDownloaded } }
        if (basePool.isEmpty()) {
            AiDiagLog.log("ВОЛНА-ОФЛАЙН", "Пул кандидатов пуст (все треки прослушаны или не скачаны)")
            return null
        }

        val langPool = if (seedCyrillic != null) {
            basePool.filter { hasCyrillic("${it.artist} ${it.title}") == seedCyrillic }.ifEmpty { basePool }
        } else basePool

        val recentArtSet = recentArtists.takeLast(12).map { it.trim().lowercase() }.toSet()
        val freshArtistPool = langPool.filter { it.artist.trim().lowercase() !in recentArtSet }.ifEmpty { langPool }

        val normTarget = targetVec?.let { normalize(it) }
        val normSeed = seedVec?.let { normalize(it) } ?: normTarget
        val targetProf = normTarget?.let { ClapAnchorScorer.getFullProfile(it) }
        val seedProf = normSeed?.let { ClapAnchorScorer.getFullProfile(it) } ?: targetProf
        val dislikedVecs = disliked.mapNotNull { it.embedding }.map { normalize(it) }

        // Чем глубже сессия (sessionDepth), тем сильнее плавный дрейф от оригинала к текущему вектору
        val driftRatio = (sessionDepth * 0.035f).coerceIn(0f, 0.45f)
        val seedWeight = 0.65f - driftRatio * 0.5f
        val targetWeight = 1f - seedWeight

        val lyricSet = setOf("mzlff", "pyrokinesis", "плм", "нексюша", "noize mc", "дайте танк (!)", "дайте танк", "алёна швец", "алёна швец.", "земфира", "сплин", "дельфин", "мёртвые дельфины", "егор летов", "кишлак", "вышел покурить", "три дня дождя", "монеточка", "гречка", "хаски")
        val partySet = setOf("дети rave", "2rbina 2rista", "cmh", "dlb", "gspd", "хлеб", "instasamka", "dead blonde", "моргенштерн", "big russian boss", "пошлая молли", "lida")
        val seedArtLow = recentArtists.firstOrNull()?.trim()?.lowercase().orEmpty()
        val isLyricWave = seedArtLow in lyricSet || targetProf?.mood?.label in setOf("Меланхолия", "Чилл")
        val isPartyWave = seedArtLow in partySet || targetProf?.mood?.label in setOf("Танцевальный", "Драйв")
        val vibeFilteredPool = freshArtistPool.filter { tr ->
            val a = tr.artist.trim().lowercase()
            when {
                isLyricWave -> a !in partySet
                isPartyWave -> a !in lyricSet
                else -> true
            }
        }.ifEmpty { freshArtistPool }

        val scored = vibeFilteredPool.map { cand ->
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
                    mTarget * targetWeight + mSeed * seedWeight
                }
            } else {
                0.18f + Random.nextFloat() * 0.05f
            }

            var maxDisSim = 0f
            if (normCand != null) {
                for (dVec in dislikedVecs) {
                    val d = cosineSimilarity(normCand, dVec)
                    if (d > maxDisSim) maxDisSim = d
                }
            }

            val relatedSet = MobileAiCurator.getCachedRelatedArtists(seedArtLow)
            val candArtLow = cand.artist.trim().lowercase()
            val relatedBonus = if (candArtLow in relatedSet) 0.14f else 0f
            val weightBonus = ((cand.tasteWeight - 1.0f) * 0.06f).coerceIn(-0.10f, 0.12f)
            val dislikePenalty = if (maxDisSim > 0.56f) (maxDisSim - 0.56f) * 1.15f else 0f
            val jitter = Random.nextFloat() * 0.02f

            cand to (baseSim + relatedBonus + weightBonus - dislikePenalty + jitter)
        }

        val sorted = scored.sortedByDescending { it.second }
        val minThreshold = (0.46f - sessionDepth * 0.008f).coerceAtLeast(0.30f)
        val strictPool = sorted.filter { it.second >= minThreshold }.ifEmpty { sorted.take(12) }
        val topPool = strictPool.take(8)

        fun rememberAndReturn(t: LocalTrack, score: Float): LocalTrack {
            if (globalRecentWaveIds.size >= 140) globalRecentWaveIds.removeFirst()
            globalRecentWaveIds.addLast(t.id)
            val candProf = t.embedding?.let { ClapAnchorScorer.getFullProfile(it)?.summary() } ?: "без CLAP"
            val rawSim = if (normSeed != null && t.embedding != null && normSeed.size == t.embedding.size) cosineSimilarity(normSeed, normalize(t.embedding)) else 0f
            AiDiagLog.log("ВОЛНА-ОФЛАЙН", "Следующий в очереди: ${t.artist} — ${t.title} (итог=${String.format("%.2f", score)}, звук=${String.format("%.3f", rawSim)}, шаг=$sessionDepth, [$candProf])")
            return t
        }

        if (topPool.size == 1) return rememberAndReturn(topPool[0].first, topPool[0].second)
        val weights = topPool.mapIndexed { idx, (_, sc) -> (sc.coerceAtLeast(0.05f).toDouble()).pow(2.2) * (topPool.size - idx) }
        val totalW = weights.sum()
        var r = Random.nextDouble() * totalW
        for (i in topPool.indices) {
            r -= weights[i]
            if (r <= 0.0) return rememberAndReturn(topPool[i].first, topPool[i].second)
        }
        return rememberAndReturn(topPool.first().first, topPool.first().second)
    }
}
