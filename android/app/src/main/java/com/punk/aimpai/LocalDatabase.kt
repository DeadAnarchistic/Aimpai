package com.punk.aimpai

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File

class LocalDatabase(context: Context) : SQLiteOpenHelper(context, "aimpai_mobile.db", null, 4) {

    data class PlayEvent(val trackId: Int, val playedAt: Long, val completionRatio: Float)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS tracks (
                id INTEGER PRIMARY KEY,
                artist TEXT NOT NULL,
                title TEXT NOT NULL,
                file_name TEXT NOT NULL,
                local_path TEXT NOT NULL DEFAULT '',
                taste_weight REAL DEFAULT 1.0,
                play_count INTEGER DEFAULT 0,
                embedding BLOB,
                is_pinned INTEGER DEFAULT 0,
                last_accessed INTEGER DEFAULT 0
            )
        """)
        db.execSQL("CREATE TABLE IF NOT EXISTS disliked_tracks (id INTEGER PRIMARY KEY AUTOINCREMENT, artist TEXT, title TEXT, embedding BLOB)")
        db.execSQL("CREATE TABLE IF NOT EXISTS play_history (id INTEGER PRIMARY KEY AUTOINCREMENT, track_id INTEGER NOT NULL, played_at INTEGER NOT NULL, completion_ratio REAL DEFAULT 1.0)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_play_history_time ON play_history(played_at)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldV: Int, newV: Int) {
        if (oldV < 2) {
            db.execSQL("ALTER TABLE tracks ADD COLUMN is_pinned INTEGER DEFAULT 0")
            db.execSQL("ALTER TABLE tracks ADD COLUMN last_accessed INTEGER DEFAULT 0")
        }
        if (oldV < 3) {
            db.execSQL("UPDATE tracks SET is_pinned = 0 WHERE id >= 1000000 AND taste_weight < 1.25")
            db.execSQL("DELETE FROM tracks WHERE id >= 1000000 AND EXISTS (SELECT 1 FROM tracks t2 WHERE t2.id < 1000000 AND LOWER(t2.artist) = LOWER(tracks.artist) AND LOWER(t2.title) = LOWER(tracks.title))")
        }
        if (oldV < 4) {
            db.execSQL("CREATE TABLE IF NOT EXISTS play_history (id INTEGER PRIMARY KEY AUTOINCREMENT, track_id INTEGER NOT NULL, played_at INTEGER NOT NULL, completion_ratio REAL DEFAULT 1.0)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_play_history_time ON play_history(played_at)")
        }
    }

    fun logPlayEvent(trackId: Int, completionRatio: Float = 1.0f) {
        val now = System.currentTimeMillis()
        val v = ContentValues().apply {
            put("track_id", trackId)
            put("played_at", now)
            put("completion_ratio", completionRatio.coerceIn(0f, 1f))
        }
        writableDatabase.insert("play_history", null, v)
        val cutoff = now - 14L * 24L * 3600L * 1000L
        writableDatabase.delete("play_history", "played_at < ?", arrayOf(cutoff.toString()))
    }

    fun getRecentPlayEvents(days: Int = 4): List<PlayEvent> {
        val since = System.currentTimeMillis() - days.toLong() * 24L * 3600L * 1000L
        val out = mutableListOf<PlayEvent>()
        readableDatabase.rawQuery(
            "SELECT track_id, played_at, completion_ratio FROM play_history WHERE played_at >= ? ORDER BY played_at DESC LIMIT 400",
            arrayOf(since.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(PlayEvent(c.getInt(0), c.getLong(1), c.getFloat(2)))
            }
        }
        return out
    }

    fun resetAllTasteWeights() {
        writableDatabase.execSQL("UPDATE tracks SET taste_weight = 1.0, play_count = 0")
        writableDatabase.execSQL("DELETE FROM play_history")
    }

    fun getAllTracks(): List<LocalTrack> {
        val list = mutableListOf<LocalTrack>()
        readableDatabase.rawQuery(
            "SELECT id, artist, title, file_name, local_path, taste_weight, play_count, embedding, is_pinned, last_accessed FROM tracks ORDER BY id DESC", null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(LocalTrack(
                    c.getInt(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4) ?: "",
                    c.getFloat(5), c.getInt(6), VectorUtils.bytesToFloatArray(c.getBlob(7)),
                    c.getInt(8) == 1, c.getLong(9)
                ))
            }
        }
        return list
    }

    fun upsertMetadata(id: Int, artist: String, title: String, fileName: String, weight: Float, pcount: Int, emb: FloatArray?) {
        var path = ""; var pinned = 0; var accessed = 0L
        readableDatabase.rawQuery("SELECT local_path, is_pinned, last_accessed FROM tracks WHERE id = ?", arrayOf(id.toString())).use {
            if (it.moveToFirst()) { path = it.getString(0) ?: ""; pinned = it.getInt(1); accessed = it.getLong(2) }
        }
        if (id < 1_000_000) {
            readableDatabase.rawQuery(
                "SELECT id, local_path FROM tracks WHERE id >= 1000000 AND LOWER(artist) = LOWER(?) AND LOWER(title) = LOWER(?)",
                arrayOf(artist, title)
            ).use { dup ->
                while (dup.moveToNext()) {
                    val dupId = dup.getInt(0)
                    val dupPath = dup.getString(1) ?: ""
                    if (path.isEmpty() && dupPath.isNotEmpty() && File(dupPath).exists()) path = dupPath
                    writableDatabase.delete("tracks", "id = ?", arrayOf(dupId.toString()))
                }
            }
        }
        val inCollection = if (id < 1_000_000) 1 else if (weight >= 1.25f) 1 else 0
        val v = ContentValues().apply {
            put("id", id); put("artist", artist); put("title", title); put("file_name", fileName)
            put("local_path", path); put("taste_weight", weight); put("play_count", pcount)
            put("is_pinned", if (inCollection == 1) 1 else pinned); put("last_accessed", accessed)
            if (emb != null) put("embedding", VectorUtils.floatArrayToBytes(emb))
        }
        writableDatabase.insertWithOnConflict("tracks", null, v, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun setTrackFile(id: Int, localPath: String, pinned: Boolean? = null) {
        val v = ContentValues().apply {
            put("local_path", localPath); put("last_accessed", System.currentTimeMillis())
            if (pinned != null) put("is_pinned", if (pinned) 1 else 0)
        }
        writableDatabase.update("tracks", v, "id = ?", arrayOf(id.toString()))
    }

    fun touchTrack(id: Int) {
        val v = ContentValues().apply { put("last_accessed", System.currentTimeMillis()) }
        writableDatabase.update("tracks", v, "id = ?", arrayOf(id.toString()))
    }

    fun adjustTrackWeight(id: Int, delta: Float, pinOnLike: Boolean = false): Float {
        val cur = readableDatabase.rawQuery("SELECT taste_weight FROM tracks WHERE id = ?", arrayOf(id.toString()))
        var w = 1.0f
        cur.use { if (it.moveToFirst()) w = it.getFloat(0) }
        val newW = (w + delta).coerceIn(0.15f, 3.0f)
        val v = ContentValues().apply { put("taste_weight", newW); if (pinOnLike) put("is_pinned", 1) }
        writableDatabase.update("tracks", v, "id = ?", arrayOf(id.toString()))
        return newW
    }

    fun unpinAndDeleteCache(id: Int) {
        readableDatabase.rawQuery("SELECT local_path FROM tracks WHERE id = ?", arrayOf(id.toString())).use {
            if (it.moveToFirst()) { val p = it.getString(0); if (!p.isNullOrEmpty()) File(p).delete() }
        }
        if (id >= 1_000_000) {
            writableDatabase.delete("tracks", "id = ?", arrayOf(id.toString()))
        } else {
            val v = ContentValues().apply { put("local_path", ""); put("is_pinned", 0); put("taste_weight", 1.0f) }
            writableDatabase.update("tracks", v, "id = ?", arrayOf(id.toString()))
        }
    }

    fun removeLocalFileOnly(id: Int) {
        readableDatabase.rawQuery("SELECT local_path FROM tracks WHERE id = ?", arrayOf(id.toString())).use {
            if (it.moveToFirst()) { val p = it.getString(0); if (!p.isNullOrEmpty()) File(p).delete() }
        }
        val v = ContentValues().apply { put("local_path", "") }
        writableDatabase.update("tracks", v, "id = ?", arrayOf(id.toString()))
    }

    fun replaceDislikedTracks(items: List<DislikedTrack>) {
        writableDatabase.beginTransaction()
        try {
            writableDatabase.delete("disliked_tracks", null, null)
            for (item in items) {
                val v = ContentValues().apply { put("artist", item.artist); put("title", item.title); put("embedding", VectorUtils.floatArrayToBytes(item.embedding)) }
                writableDatabase.insert("disliked_tracks", null, v)
            }
            writableDatabase.setTransactionSuccessful()
        } finally { writableDatabase.endTransaction() }
    }

    fun getAllDisliked(): List<DislikedTrack> {
        val list = mutableListOf<DislikedTrack>()
        readableDatabase.rawQuery("SELECT artist, title, embedding FROM disliked_tracks", null).use { c ->
            while (c.moveToNext()) list.add(DislikedTrack(c.getString(0) ?: "", c.getString(1) ?: "", VectorUtils.bytesToFloatArray(c.getBlob(2))))
        }
        return list
    }

    fun deleteTrackById(id: Int) { writableDatabase.delete("tracks", "id = ?", arrayOf(id.toString())) }
}
