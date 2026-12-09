package com.punk.aimpai

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.math.abs

object StandaloneFetcher {
    private val URL_CACHE = java.util.concurrent.ConcurrentHashMap<String, String>()
    private const val UA = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    fun registerUrl(artist: String, title: String, url: String) {
        URL_CACHE["${artist.lowercase()}|${title.lowercase()}"] = url
    }

    private fun fastSearchClient(c: OkHttpClient) = c.newBuilder()
        .connectTimeout(3500, TimeUnit.MILLISECONDS)
        .readTimeout(6000, TimeUnit.MILLISECONDS)
        .followRedirects(true).build()

    private fun downloadClient(c: OkHttpClient) = c.newBuilder()
        .connectTimeout(5000, TimeUnit.MILLISECONDS)
        .readTimeout(15000, TimeUnit.MILLISECONDS)
        .followRedirects(true).build()

    private fun stripTags(s: String): String =
        s.replace(Regex("<[^>]+>"), " ")
            .replace("&amp;", "&").replace("&quot;", "\"").replace("&#039;", "'").replace("&nbsp;", " ")
            .replace(Regex("\\s+"), " ").trim()

    private fun parseMuzofondHtml(html: String): List<OnlineSearchItem> {
        val out = mutableListOf<OnlineSearchItem>()
        val urlRx = Regex("data-url=\"(https?://[^\"]+)\"")
        val artRx = Regex("class=\"artist\"[^>]*>(.*?)</", RegexOption.DOT_MATCHES_ALL)
        val trkRx = Regex("class=\"track\"[^>]*>(.*?)</", RegexOption.DOT_MATCHES_ALL)

        val chunks = html.split("<li class=\"item\"")
        for (block in chunks.drop(1).take(35)) {
            val mp3 = urlRx.find(block)?.groupValues?.get(1)?.trim() ?: continue
            val art = stripTags(artRx.find(block)?.groupValues?.get(1).orEmpty())
            val tit = stripTags(trkRx.find(block)?.groupValues?.get(1).orEmpty())
            if (art.isNotEmpty() && tit.isNotEmpty() && mp3.startsWith("http")) {
                URL_CACHE["${art.lowercase()}|${tit.lowercase()}"] = mp3
                out.add(OnlineSearchItem(art, tit, "MP3 • Muzofond"))
            }
        }
        return out
    }

    fun searchFullMp3(client: OkHttpClient, query: String): List<OnlineSearchItem> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val fc = fastSearchClient(client)
        val encPlus = URLEncoder.encode(q, "UTF-8")
        val encPath = encPlus.replace("+", "%20")
        val host = "https://" + "muzofond.fm"
        val urls = listOf(
            host + "/search/" + encPath
        )
        for (u in urls) {
            try {
                val req = Request.Builder()
                    .url(u)
                    .header("User-Agent", UA)
                    .header("Referer", "https://muzofond.fm/")
                    .header("Accept", "text/html,application/xhtml+xml")
                    .build()
                val html = fc.newCall(req).execute().use {
                    if (!it.isSuccessful) {
                        AiDiagLog.log("MP3", "Muzofond HTTP ${it.code} для '$q'")
                        null
                    } else it.body?.string()
                } ?: ""
                if (html.isNotEmpty()) {
                    val parsed = parseMuzofondHtml(html)
                    if (parsed.isNotEmpty()) {
                        return parsed.distinctBy { "${it.artist.lowercase()}|${it.title.lowercase()}" }
                    }
                }
            } catch (e: Exception) {
                AiDiagLog.error("MP3", "Ошибка РУ-поиска '$q'", e)
            }
        }
        return emptyList()
    }

    fun searchRuSimilarFast(client: OkHttpClient, artist: String, title: String, moodTag: String?, genreTag: String?): List<OnlineSearchItem> {
        val queries = linkedSetOf<String>()
        val cleanArt = artist.split(",", "&", "feat.", "ft.", " x ").first().trim()
        if (cleanArt.isNotEmpty()) queries.add(cleanArt)
        if (!genreTag.isNullOrBlank() && !moodTag.isNullOrBlank()) {
            queries.add("$genreTag $moodTag")
        } else if (!genreTag.isNullOrBlank()) {
            queries.add(genreTag)
        }

        val exec = java.util.concurrent.Executors.newFixedThreadPool(2)
        val futures = queries.take(2).map { q ->
            exec.submit<List<OnlineSearchItem>> { searchFullMp3(client, q) }
        }
        val combined = mutableListOf<OnlineSearchItem>()
        for (f in futures) {
            runCatching { combined.addAll(f.get(6, TimeUnit.SECONDS)) }
        }
        exec.shutdown()
        return combined.distinctBy { "${it.artist.lowercase()}|${it.title.lowercase()}" }
    }

    fun searchStandalone(client: OkHttpClient, query: String): List<OnlineSearchItem> {
        val full = searchFullMp3(client, query)
        if (full.isNotEmpty()) return full
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val fc = fastSearchClient(client)
        val enc = URLEncoder.encode(q, "UTF-8")
        val out = mutableListOf<OnlineSearchItem>()
        try {
            val url = "https://apple.com"
            val body = fc.newCall(Request.Builder().url(url).header("User-Agent", UA).build())
                .execute().use { if (it.isSuccessful) it.body?.string() else null } ?: ""
            val arr = JSONObject(body).optJSONArray("results") ?: return emptyList()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val art = o.optString("artistName").trim(); val tit = o.optString("trackName").trim(); val prev = o.optString("previewUrl").trim()
                if (art.isNotEmpty() && tit.isNotEmpty() && prev.startsWith("http")) {
                    URL_CACHE["${art.lowercase()}|${tit.lowercase()}"] = prev
                    out.add(OnlineSearchItem(art, tit, "Превью • 30с"))
                }
            }
        } catch (e: Exception) {
            AiDiagLog.error("MP3", "Ошибка iTunes fallback '$q'", e)
        }
        return out.distinctBy { "${it.artist.lowercase()}|${it.title.lowercase()}" }
    }

    fun downloadPreviewTemp(context: Context, client: OkHttpClient, artist: String, title: String): File? {
        val fc = fastSearchClient(client)
        val cleanArt = artist.split(",", "&", "feat.", "ft.").first().trim()
        val q = URLEncoder.encode("$cleanArt $title", "UTF-8")
        var prevUrl: String? = null
        try {
            val dzUrl = "https://deezer.com"
            val dzJson = fc.newCall(Request.Builder().url(dzUrl).header("User-Agent", UA).build()).execute().use {
                if (it.isSuccessful) it.body?.string() else null
            }
            prevUrl = dzJson?.let { JSONObject(it).optJSONArray("data")?.optJSONObject(0)?.optString("preview") }
                ?.takeIf { it.startsWith("http") }
        } catch (_: Exception) {}
        if (prevUrl == null) {
            try {
                val itUrl = "https://apple.com"
                val itJson = fc.newCall(Request.Builder().url(itUrl).header("User-Agent", UA).build()).execute().use {
                    if (it.isSuccessful) it.body?.string() else null
                }
                prevUrl = itJson?.let { JSONObject(it).optJSONArray("results")?.optJSONObject(0)?.optString("previewUrl") }
                    ?.takeIf { it.startsWith("http") }
            } catch (_: Exception) {}
        }
        val url = prevUrl ?: return null
        val tmpFile = File(context.cacheDir, "prev_${abs((artist + title).hashCode())}.mp3")
        return try {
            fc.newCall(Request.Builder().url(url).header("User-Agent", UA).build()).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.byteStream()?.use { inp -> tmpFile.outputStream().use { out -> inp.copyTo(out) } }
            }
            if (tmpFile.exists() && tmpFile.length() > 15_000L) tmpFile else { tmpFile.delete(); null }
        } catch (_: Exception) { tmpFile.delete(); null }
    }

    fun downloadStandalone(context: Context, client: OkHttpClient, db: LocalDatabase, item: OnlineSearchItem, saveToMain: Boolean): Int? {
        val key = "${item.artist.lowercase()}|${item.title.lowercase()}"
        val audioUrl = URL_CACHE[key] ?: searchFullMp3(client, "${item.artist} ${item.title}").firstOrNull()?.let { URL_CACHE[key] } ?: return null
        val vid = 1_500_000 + (abs(key.hashCode()) % 400_000)
        val cacheDir = File(context.filesDir, "music_cache").apply { mkdirs() }
        val ext = if (audioUrl.contains(".m4a")) "m4a" else "mp3"
        val fileName = "standalone_${vid}.$ext"
        val outFile = File(cacheDir, fileName)
        val dc = downloadClient(client)
        try {
            val req = Request.Builder().url(audioUrl).header("User-Agent", UA).header("Referer", "https://muzofond.fm/").build()
            dc.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    AiDiagLog.log("MP3", "Не удалось скачать (${resp.code}): ${item.artist} - ${item.title}")
                    return null
                }
                resp.body?.byteStream()?.use { inp -> outFile.outputStream().use { out -> inp.copyTo(out) } }
            }
            if (!outFile.exists() || outFile.length() < 45_000L) { outFile.delete(); return null }
            val head = outFile.inputStream().use { inp -> ByteArray(64).also { inp.read(it) } }.toString(Charsets.UTF_8).trimStart()
            if (head.startsWith("<") || head.startsWith("{")) { outFile.delete(); return null }
            db.upsertMetadata(vid, item.artist, item.title, fileName, if (saveToMain) 1.4f else 1.0f, 0, null)
            db.setTrackFile(vid, outFile.absolutePath, saveToMain)
            if (saveToMain) {
                val prefs = context.getSharedPreferences("aimpai_prefs", Context.MODE_PRIVATE)
                val list = (prefs.getString("pending_pc_imports", "") ?: "").split(";;").filter { it.isNotBlank() }.toMutableList()
                list.add("${item.artist}|${item.title}")
                prefs.edit().putString("pending_pc_imports", list.distinct().joinToString(";;")).apply()
            }
            return vid
        } catch (e: Exception) {
            AiDiagLog.error("MP3", "Сбой скачивания ${item.artist} - ${item.title}", e)
            if (outFile.exists()) outFile.delete()
            return null
        }
    }
}
