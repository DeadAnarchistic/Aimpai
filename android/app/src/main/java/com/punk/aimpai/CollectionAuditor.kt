package com.punk.aimpai

import android.content.Context
import android.media.MediaMetadataRetriever
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.math.abs

data class AuditIssue(
    val track: LocalTrack,
    val reason: String
)

object CollectionAuditor {
    private val DEEZER_HOST = "api." + "deezer.com"
    private val UNWANTED_TAGS = listOf("live", "концерт", "concert", "cover", "кавер", "minusovki", "минус", "karaoke", "караоке", "slowed", "sped up", "nightcore", "ringtone")

    private fun norm(s: String): String =
        s.lowercase().replace(Regex("[^a-zа-яё0-9]"), "")

    private fun fetchRefDurationSec(client: OkHttpClient, artist: String, title: String): Int? {
        try {
            val q = URLEncoder.encode("$artist $title", "UTF-8")
            val req = Request.Builder()
                .url("https://$DEEZER_HOST/search?q=$q&limit=3")
                .header("User-Agent", "Mozilla/5.0")
                .build()
            val body = client.newCall(req).execute().use { if (it.isSuccessful) it.body?.string() else null } ?: return null
            val arr = JSONObject(body).optJSONArray("data") ?: return null
            val nArt = norm(artist)
            val nTit = norm(title)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val rArt = norm(o.optJSONObject("artist")?.optString("name") ?: "")
                val rTit = norm(o.optString("title_short").ifBlank { o.optString("title") })
                if ((nArt.isNotEmpty() && (nArt in rArt || rArt in nArt)) && (nTit.isNotEmpty() && (nTit in rTit || rTit in nTit))) {
                    val dur = o.optInt("duration", 0)
                    if (dur > 40) return dur
                }
            }
        } catch (_: Exception) {}
        return null
    }

    suspend fun scanCollection(
        tracks: List<LocalTrack>,
        onProgress: (Int, Int) -> Unit
    ): List<AuditIssue> = withContext(Dispatchers.IO) {
        val issues = mutableListOf<AuditIssue>()
        val target = tracks.filter { it.isPinned }
        val client = OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
        val mmr = MediaMetadataRetriever()
        try {
            target.forEachIndexed { idx, tr ->
                if (idx % 15 == 0 || idx == target.lastIndex) {
                    onProgress(idx + 1, target.size)
                }
                val path = tr.localPath
                if (path.isBlank()) {
                    issues.add(AuditIssue(tr, "Файл не скачан"))
                    return@forEachIndexed
                }
                val file = File(path)
                if (!file.exists() || file.length() < 150_000L) {
                    issues.add(AuditIssue(tr, "Файл повреждён или пуст (<150 КБ)"))
                    return@forEachIndexed
                }
                try {
                    mmr.setDataSource(path)
                    val durMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                    val bitrate = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull() ?: 0
                    val sampleRate = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE)?.toIntOrNull() ?: 0
                    val tagArt = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.trim() ?: ""
                    val tagTit = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.trim() ?: ""

                    val durSec = (durMs / 1000L).toInt()
                    if (durSec in 1..54) {
                        issues.add(AuditIssue(tr, "Короткий обрезок (${durSec}с)"))
                        return@forEachIndexed
                    }
                    if (bitrate in 1..95_999) {
                        issues.add(AuditIssue(tr, "Низкое качество записи (${bitrate / 1000} kbps)"))
                        return@forEachIndexed
                    }
                    if (sampleRate in 1..31_999) {
                        issues.add(AuditIssue(tr, "Глухая дорожка (${sampleRate} Hz)"))
                        return@forEachIndexed
                    }

                    val expectedLow = "${tr.artist} ${tr.title}".lowercase()
                    val actualLow = "$tagArt $tagTit ${file.nameWithoutExtension}".lowercase()
                    val badTag = UNWANTED_TAGS.firstOrNull { tag -> tag in actualLow && tag !in expectedLow }
                    if (badTag != null) {
                        issues.add(AuditIssue(tr, "Лайв / кавер / ремикс ($badTag)"))
                        return@forEachIndexed
                    }

                    val nArt = norm(tr.artist)
                    val nTagArt = norm(tagArt)
                    if (nArt.length >= 4 && nTagArt.length >= 4 && "unknown" !in tagArt.lowercase()) {
                        if (nArt !in nTagArt && nTagArt !in nArt) {
                            issues.add(AuditIssue(tr, "В тегах другой автор: $tagArt — $tagTit"))
                            return@forEachIndexed
                        }
                    }

                    val refSec = fetchRefDurationSec(client, tr.artist, tr.title)
                    if (refSec != null && durSec > 0 && abs(durSec - refSec) > 25) {
                        issues.add(AuditIssue(tr, "Длительность не сходится (${durSec}с vs оригинал ${refSec}с)"))
                        return@forEachIndexed
                    }
                } catch (_: Exception) {
                    issues.add(AuditIssue(tr, "Ошибка чтения аудиопотока"))
                }
            }
        } finally {
            runCatching { mmr.release() }
        }
        issues
    }

    suspend fun repairIssues(
        context: Context,
        db: LocalDatabase,
        issues: List<AuditIssue>,
        onProgress: (Int, Int, Int) -> Unit
    ): Int = withContext(Dispatchers.IO) {
        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
        val mmr = MediaMetadataRetriever()
        var fixed = 0
        try {
            issues.forEachIndexed { idx, issue ->
                val tr = issue.track
                val expectedLow = "${tr.artist} ${tr.title}".lowercase()
                val hits = StandaloneFetcher.searchFullMp3(client, "${tr.artist} ${tr.title}")
                val cleanHits = hits.filter { h ->
                    val hLow = "${h.artist} ${h.title}".lowercase()
                    UNWANTED_TAGS.none { tag -> tag in hLow && tag !in expectedLow }
                }.ifEmpty { hits }

                val match = cleanHits.firstOrNull {
                    norm(tr.title).take(5) in norm(it.title) || norm(it.title).take(5) in norm(tr.title)
                } ?: cleanHits.firstOrNull()

                if (match != null) {
                    val tempVid = StandaloneFetcher.downloadStandalone(context, client, db, match, saveToMain = false)
                    val downloaded = tempVid?.let { vid -> db.getAllTracks().find { it.id == vid } }
                    if (downloaded != null && downloaded.localPath.isNotBlank()) {
                        val newFile = File(downloaded.localPath)
                        var durSec = 0
                        var bitrate = 0
                        runCatching {
                            mmr.setDataSource(newFile.absolutePath)
                            durSec = ((mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) / 1000L).toInt()
                            bitrate = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull() ?: 0
                        }
                        val goodQuality = bitrate == 0 || bitrate >= 120_000
                        if (newFile.exists() && durSec >= 55 && goodQuality) {
                            if (tr.localPath.isNotBlank()) File(tr.localPath).delete()
                            db.setTrackFile(tr.id, newFile.absolutePath, true)
                            db.deleteTrackById(downloaded.id)
                            fixed++
                        } else {
                            newFile.delete()
                            db.deleteTrackById(downloaded.id)
                        }
                    }
                }
                onProgress(idx + 1, issues.size, fixed)
            }
        } finally {
            runCatching { mmr.release() }
        }
        fixed
    }
}
