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
    private val URL_CACHE = mutableMapOf<String, String>()
    private const val UA = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    fun registerUrl(artist: String, title: String, url: String) {
        URL_CACHE["${artist.lowercase()}|${title.lowercase()}"] = url
    }

    private fun fastClient(c: OkHttpClient) = c.newBuilder()
        .connectTimeout(6000, TimeUnit.MILLISECONDS)
        .readTimeout(15000, TimeUnit.MILLISECONDS)
        .followRedirects(true).build()

    fun searchFullMp3(client: OkHttpClient, query: String): List<OnlineSearchItem> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val fc = fastClient(client)
        val enc = URLEncoder.encode(q, "UTF-8")
        val out = mutableListOf<OnlineSearchItem>()
        val baseHost = "https://" + "rus." + "hitmotop" + ".com"
        try {
            val req = Request.Builder()
                .url("$baseHost/search?q=$enc")
                .header("User-Agent", UA)
                .header("Referer", "$baseHost/")
                .header("Accept", "text/html,application/xhtml+xml")
                .build()
            val html = fc.newCall(req).execute().use { if (it.isSuccessful) it.body?.string() else null } ?: ""
            val metaRx = Regex("""data-musmeta='(\{[^']+\})'""")
            val fullLinks = Regex("""href="(/get/music/[^"]+\.mp3)"""").findAll(html).map { it.groupValues[1] }.toList()
            for ((idx, m) in metaRx.findAll(html).take(25).withIndex()) {
                val obj = JSONObject(m.groupValues[1])
                val art = obj.optString("artist").trim()
                val tit = obj.optString("title").trim()
                var mp3 = obj.optString("url").replace("\\/", "/").trim()
                if (mp3.contains("/get/cuts/") || !mp3.endsWith(".mp3")) {
                    val idDigits = Regex("(\\d{6,})").find(obj.optString("id"))?.groupValues?.get(1)
                    mp3 = fullLinks.firstOrNull { idDigits != null && it.contains(idDigits) } ?: fullLinks.getOrNull(idx) ?: mp3
                }
                if (mp3.startsWith("/")) mp3 = baseHost + mp3
                if (art.isNotEmpty() && tit.isNotEmpty() && mp3.startsWith("http") && !mp3.contains("/get/cuts/")) {
                    URL_CACHE["${art.lowercase()}|${tit.lowercase()}"] = mp3
                    out.add(OnlineSearchItem(art, tit, "MP3 • Полный"))
                }
            }
        } catch (_: Exception) {}
        return out.distinctBy { "${it.artist.lowercase()}|${it.title.lowercase()}" }
    }

    fun searchStandalone(client: OkHttpClient, query: String): List<OnlineSearchItem> {
        val full = searchFullMp3(client, query)
        if (full.isNotEmpty()) return full
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val fc = fastClient(client)
        val enc = URLEncoder.encode(q, "UTF-8")
        val out = mutableListOf<OnlineSearchItem>()
        val itunesHost = "itunes." + "apple.com"
        try {
            val url = "https://$itunesHost/search?term=$enc&media=music&entity=song&limit=15"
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
        } catch (_: Exception) {}
        return out.distinctBy { "${it.artist.lowercase()}|${it.title.lowercase()}" }
    }

    fun downloadPreviewTemp(context: Context, client: OkHttpClient, artist: String, title: String): File? {
        val fc = fastClient(client)
        val q = URLEncoder.encode("$artist $title", "UTF-8")
        var prevUrl: String? = null
        try {
            val dzUrl = "https://" + "api." + "deezer.com" + "/search/track?q=$q&limit=1"
            val dzJson = fc.newCall(Request.Builder().url(dzUrl).header("User-Agent", UA).build()).execute().use {
                if (it.isSuccessful) it.body?.string() else null
            }
            prevUrl = dzJson?.let { JSONObject(it).optJSONArray("data")?.optJSONObject(0)?.optString("preview") }
                ?.takeIf { it.startsWith("http") }
        } catch (_: Exception) {}
        if (prevUrl == null) {
            try {
                val itUrl = "https://" + "itunes." + "apple.com" + "/search?term=$q&media=music&entity=song&limit=1"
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
        val audioUrl = URL_CACHE[key] ?: return null
        val vid = 1_500_000 + (abs(key.hashCode()) % 400_000)
        val cacheDir = File(context.filesDir, "music_cache").apply { mkdirs() }
        val ext = if (audioUrl.contains(".m4a")) "m4a" else "mp3"
        val fileName = "standalone_${vid}.$ext"
        val outFile = File(cacheDir, fileName)
        val fc = fastClient(client)
        val baseHost = "https://" + "rus." + "hitmotop" + ".com/"
        try {
            val req = Request.Builder().url(audioUrl).header("User-Agent", UA).header("Referer", baseHost + "search?q=" + URLEncoder.encode(item.artist, "UTF-8")).build()
            fc.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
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
        } catch (_: Exception) {
            if (outFile.exists()) outFile.delete()
            return null
        }
    }
}
