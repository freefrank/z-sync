package com.z63.sync.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Remembers every file that reached the destination, so re-syncs skip duplicates even after the
 * camera renumbers handles (handles are per-session, so the key is built from stable metadata).
 */
class HistoryDb(ctx: Context) : SQLiteOpenHelper(ctx, "history.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE done(
                k TEXT PRIMARY KEY,
                camera TEXT NOT NULL,
                name TEXT NOT NULL,
                size INTEGER NOT NULL,
                captured TEXT NOT NULL,
                dest TEXT NOT NULL,
                ts INTEGER NOT NULL)"""
        )
        db.execSQL("CREATE TABLE camera(id TEXT PRIMARY KEY, since TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    @Synchronized
    fun isDone(key: String): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM done WHERE k=?", arrayOf(key)).use { it.moveToFirst() }

    @Synchronized
    fun doneKeys(camera: String): Set<String> =
        readableDatabase.rawQuery("SELECT k FROM done WHERE camera=?", arrayOf(camera)).use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(0)) }
        }

    @Synchronized
    fun markDone(key: String, camera: String, name: String, size: Long, captured: String, dest: String) {
        writableDatabase.insertWithOnConflict(
            "done", null,
            ContentValues().apply {
                put("k", key); put("camera", camera); put("name", name); put("size", size)
                put("captured", captured); put("dest", dest); put("ts", System.currentTimeMillis())
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    @Synchronized
    fun count(): Long =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM done", null).use { if (it.moveToFirst()) it.getLong(0) else 0 }

    @Synchronized
    fun clear() {
        writableDatabase.delete("done", null, null)
    }

    /**
     * "New only" watermark per camera, as a PTP date string (yyyyMMdd'T'HHmmss). The first time a
     * camera is seen the watermark is set to the newest capture on the card, so only later shots
     * count as new.
     */
    @Synchronized
    fun since(camera: String): String? =
        readableDatabase.rawQuery("SELECT since FROM camera WHERE id=?", arrayOf(camera))
            .use { if (it.moveToFirst()) it.getString(0) else null }

    @Synchronized
    fun setSince(camera: String, since: String) {
        writableDatabase.insertWithOnConflict(
            "camera", null,
            ContentValues().apply { put("id", camera); put("since", since) },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    @Synchronized
    fun resetSince() {
        writableDatabase.delete("camera", null, null)
    }

    companion object {
        fun key(camera: String, name: String, size: Long, captured: String) = "$camera|$name|$size|$captured"
    }
}
