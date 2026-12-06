package com.punk.aimpai

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class LocalDatabase(context: Context) : SQLiteOpenHelper(context, "aimpai_mobile.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS tracks (
                id INTEGER PRIMARY KEY,
                artist TEXT NOT NULL,
                title TEXT NOT NULL,
                file_name TEXT NOT NULL,
                local_path TEXT NOT NULL,
                taste_weight REAL DEFAULT 1.0,
                play_count INTEGER DEFAULT 0,
                embedding BLOB
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS disliked_tracks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                artist TEXT,
                title TEXT,
                embedding BLOB
            )
        """)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS tracks")
        db.execSQL("DROP TABLE IF EXISTS disliked_tracks")
        onCreate(db)
    }

    fun getAllTracks(): List<LocalTrack> {
        val list = mutableListOf<LocalTrack>()
        val cursor = readableDatabase.rawQuery(
            "SELECT id, artist, title, file_name, local_path, taste_weight, play_count, embedding FROM tracks ORDER BY id DESC",
            null
        )
        cursor.use { c ->
            while (c.moveToNext()) {
                list.add(
                    LocalTrack(
                        id = c.getInt(0),
                        artist = c.getString(1),
                        title = c.getString(2),
                        fileName = c.getString(3),
                        localPath = c.getString(4),
                        tasteWeight = c.getFloat(5),
                        playCount = c.getInt(6),
                        embedding = VectorUtils.bytesToFloatArray(c.getBlob(7))
                    )
                )
            }
        }
        return list
    }

    fun upsertTrack(track: LocalTrack) {
        val values = ContentValues().apply {
            put("id", track.id)
            put("artist", track.artist)
            put("title", track.title)
            put("file_name", track.fileName)
            put("local_path", track.localPath)
            put("taste_weight", track.tasteWeight)
            put("play_count", track.playCount)
            put("embedding", VectorUtils.floatArrayToBytes(track.embedding))
        }
        writableDatabase.insertWithOnConflict("tracks", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun updateTrackMetadataOnly(id: Int, tasteWeight: Float, playCount: Int, embedding: FloatArray?) {
        val values = ContentValues().apply {
            put("taste_weight", tasteWeight)
            put("play_count", playCount)
            if (embedding != null) {
                put("embedding", VectorUtils.floatArrayToBytes(embedding))
            }
        }
        writableDatabase.update("tracks", values, "id = ?", arrayOf(id.toString()))
    }

    fun deleteTrackById(id: Int) {
        writableDatabase.delete("tracks", "id = ?", arrayOf(id.toString()))
    }

    fun replaceDislikedTracks(items: List<DislikedTrack>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("disliked_tracks", null, null)
            for (item in items) {
                val values = ContentValues().apply {
                    put("artist", item.artist)
                    put("title", item.title)
                    put("embedding", VectorUtils.floatArrayToBytes(item.embedding))
                }
                db.insert("disliked_tracks", null, values)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getAllDisliked(): List<DislikedTrack> {
        val list = mutableListOf<DislikedTrack>()
        val cursor = readableDatabase.rawQuery("SELECT artist, title, embedding FROM disliked_tracks", null)
        cursor.use { c ->
            while (c.moveToNext()) {
                list.add(
                    DislikedTrack(
                        artist = c.getString(0) ?: "",
                        title = c.getString(1) ?: "",
                        embedding = VectorUtils.bytesToFloatArray(c.getBlob(2))
                    )
                )
            }
        }
        return list
    }

    fun adjustTrackWeight(id: Int, delta: Float): Float {
        val cur = readableDatabase.rawQuery("SELECT taste_weight FROM tracks WHERE id = ?", arrayOf(id.toString()))
        var w = 1.0f
        cur.use { if (it.moveToFirst()) w = it.getFloat(0) }
        val newW = (w + delta).coerceIn(0.15f, 3.0f)
        val values = ContentValues().apply { put("taste_weight", newW) }
        writableDatabase.update("tracks", values, "id = ?", arrayOf(id.toString()))
        return newW
    }

}
