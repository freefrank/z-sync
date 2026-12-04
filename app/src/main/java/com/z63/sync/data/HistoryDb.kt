package com.z63.sync.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.z63.sync.ptp.ObjectInfo

/**
 * Remembers every file that reached the destination, so re-syncs skip duplicates even after the
 * camera renumbers handles (handles are per-session, so the key is built from stable metadata).
 */
class HistoryDb(ctx: Context) : SQLiteOpenHelper(ctx, "history.db", null, 2) {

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
        createObjects(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createObjects(db)
    }

    private fun createObjects(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS object(
                camera TEXT NOT NULL,
                handle INTEGER NOT NULL,
                storage INTEGER NOT NULL,
                format INTEGER NOT NULL,
                csize INTEGER NOT NULL,
                size INTEGER NOT NULL,
                tformat INTEGER NOT NULL,
                tsize INTEGER NOT NULL,
                w INTEGER NOT NULL,
                h INTEGER NOT NULL,
                parent INTEGER NOT NULL,
                assoc INTEGER NOT NULL,
                name TEXT NOT NULL,
                captured TEXT NOT NULL,
                modified TEXT NOT NULL,
                PRIMARY KEY(camera, handle))"""
        )
    }

    // ------------------------------------------------------------------ object metadata cache

    /**
     * ObjectInfo per camera and handle, kept across sessions so a reconnect only reads new
     * handles. The caller verifies a sample against the camera before trusting it.
     */
    @Synchronized
    fun loadObjects(camera: String): Map<Int, Pair<ObjectInfo, Long>> =
        readableDatabase.rawQuery(
            "SELECT handle,storage,format,csize,size,tformat,tsize,w,h,parent,assoc,name,captured,modified FROM object WHERE camera=?",
            arrayOf(camera),
        ).use { c ->
            buildMap {
                while (c.moveToNext()) {
                    val h = c.getLong(0).toInt()
                    val oi = ObjectInfo(
                        handle = h, storageId = c.getLong(1).toInt(), format = c.getInt(2),
                        compressedSize = c.getLong(3), thumbFormat = c.getInt(5), thumbSize = c.getLong(6),
                        width = c.getInt(7), height = c.getInt(8), parent = c.getLong(9).toInt(),
                        associationType = c.getInt(10), fileName = c.getString(11),
                        captureDate = c.getString(12), modificationDate = c.getString(13),
                    )
                    put(h, oi to c.getLong(4))
                }
            }
        }

    @Synchronized
    fun putObjects(camera: String, items: Collection<Pair<ObjectInfo, Long>>) {
        if (items.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val st = db.compileStatement("INSERT OR REPLACE INTO object VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")
            for ((oi, size) in items) {
                st.clearBindings()
                st.bindString(1, camera)
                st.bindLong(2, oi.handle.toLong() and 0xFFFFFFFFL)
                st.bindLong(3, oi.storageId.toLong() and 0xFFFFFFFFL)
                st.bindLong(4, oi.format.toLong())
                st.bindLong(5, oi.compressedSize)
                st.bindLong(6, size)
                st.bindLong(7, oi.thumbFormat.toLong())
                st.bindLong(8, oi.thumbSize)
                st.bindLong(9, oi.width.toLong())
                st.bindLong(10, oi.height.toLong())
                st.bindLong(11, oi.parent.toLong() and 0xFFFFFFFFL)
                st.bindLong(12, oi.associationType.toLong())
                st.bindString(13, oi.fileName)
                st.bindString(14, oi.captureDate)
                st.bindString(15, oi.modificationDate)
                st.executeInsert()
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun deleteObjects(camera: String, handles: Collection<Int>) {
        if (handles.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            handles.forEach { db.delete("object", "camera=? AND handle=?", arrayOf(camera, (it.toLong() and 0xFFFFFFFFL).toString())) }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun clearObjects(camera: String? = null) {
        if (camera == null) writableDatabase.delete("object", null, null)
        else writableDatabase.delete("object", "camera=?", arrayOf(camera))
    }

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

        /** Saved name of a resized copy, shared by Wi-Fi and Bluetooth. */
        fun resizedName(fileName: String, pick: Pick) = "${fileName.substringBeforeLast('.')}_${pick.label}.JPG"

        /** A resized copy's size is only known once made, so its key has none. */
        fun resizedKey(camera: String, fileName: String, pick: Pick, captured: String) =
            key(camera, resizedName(fileName, pick), 0, captured)
    }
}
