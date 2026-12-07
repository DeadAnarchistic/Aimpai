package com.punk.aimpai

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import kotlin.math.abs

object StandaloneFetcher {
    private val URL_CACHE = mutableMapOf<String, String>()

    fun searchStandalone(client: OkHttpClient, query: String): List<OnlineSearchItem> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val enc = URLEncoder.encode(q, "UTF-8")
        val out = mutableListOf<OnlineSearchItem>()

        // 1. Поиск полных MP3 через Hitmotop
        try {
            val host = listOf("https://", "rus.", "hitmotop", ".com/search?q=", enc).joinToString("")
            val req = Request.Builder().url(host)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36").build()
            val html = client.newCall(req).execute().use { if (it.isSuccessful) it.body?.string() else null } ?: ""
            val rx = Regex("""data-musmeta='(\{[^']+\})'""")
            for (m in rx.findAll(html).take(18)) {
                val obj = JSONObject(m.groupValues[1])
                val art = obj.optString("artist").trim()
                val tit = obj.optString("title").trim()
                val mp3 = obj.optString("url").trim()
                if (art.isNotEmpty() && tit.isNotEmpty() && mp3.startsWith("http")) {
                    URL_CACHE["${art.lowercase()}|${tit.lowercase()}"] = mp3
                    out.add(OnlineSearchItem(art, tit, "MP3 • Сеть"))
                }
            }
        } catch (_: Exception) {}

        if (out.isNotEmpty()) return out.distinctBy { "${it.artist.lowercase()}|${it.title.lowercase()}" }

        // 2. Фолбэк через iTunes Search API (превью 30 сек)
        try {
            val api = listOf("https://", "https://apple.com", "/search?term=", enc, "&media=music&limit=15").joinToString("")
            val body = client.newCall(Request.Builder().url(api).build()).execute().use { if (it.isSuccessful) it.body?.string() else null } ?: ""
            val arr = JSONObject(body).optJSONArray("results") ?: return emptyList()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val art = o.optString("artistName").trim()
                val tit = o.optString("trackName").trim()
                val prev = o.optString("previewUrl").trim()
                if (art.isNotEmpty() && tit.isNotEmpty() && prev.startsWith("http")) {
                    URL_CACHE["${art.lowercase()}|${tit.lowercase()}"] = prev
                    out.add(OnlineSearchItem(art, tit, "Превью • iTunes"))
                }
            }
        } catch (_: Exception) {}
        return out.distinctBy { "${it.artist.lowercase()}|${it.title.lowercase()}" }
    }

    fun downloadStandalone(context: Context, client: OkHttpClient, db: LocalDatabase, item: OnlineSearchItem, saveToMain: Boolean): Int? {
        val key = "${item.artist.lowercase()}|${item.title.lowercase()}"
        val audioUrl = URL_CACHE[key] ?: return null
        val vid = 1_500_000 + (abs(key.hashCode()) % 400_000)
        val cacheDir = File(context.filesDir, "music_cache").apply { mkdirs() }
        val ext = if (audioUrl.contains(".m4a")) "m4a" else "mp3"
        val fileName = "standalone_${vid}.$ext"
        val outFile = File(cacheDir, fileName)

        try {
            val req = Request.Builder().url(audioUrl).header("User-Agent", "Mozilla/5.0").build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.byteStream()?.use { inp -> outFile.outputStream().use { out -> inp.copyTo(out) } }
            }
            if (!outFile.exists() || outFile.length() < 8000L) return null
            db.upsertMetadata(vid, item.artist, item.title, fileName, if (saveToMain) 1.4f else 1.0f, 0, null)
            db.setTrackFile(vid, outFile.absolutePath, saveToMain)
            OnnxAudioEmbedder.computeAndSave(context, db, vid, outFile.absolutePath)
            if (saveToMain) {
                val prefs = context.getSharedPreferences("aimpai_prefs", Context.MODE_PRIVATE)
                val list = (prefs.getString("pending_pc_imports", "") ?: "").split(";;").filter { it.isNotBlank() }.toMutableList()
                list.add("${item.artist}|${item.title}")
                prefs.edit().putString("pending_pc_imports", list.distinct().joinToString(";;")).apply()
            }
            return vid
        } catch (_: Exception) {
            return null
        }
    }
}
