package com.orgwritenotes.sync

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File
import java.util.UUID
import org.json.JSONArray

/**
 * D3: SQLite-backed node cache + offline mutation queue.
 *
 * Replaces the earlier ad-hoc JSON files. Uses the framework SQLite API directly (no Room/KSP
 * dependency, so offline and CI builds stay simple). Legacy JSON files are imported once.
 *
 * Payloads larger than [BLOB_THRESHOLD_CHARS] are stored as atomic sidecar files in
 * `filesDir/offline_blobs` with a [BLOB_PREFIX] sentinel in SQLite to avoid Android's
 * 2 MB `CursorWindow` row limit.
 */
class OfflineStore(private val context: Context, name: String = "org_writenotes.db") :
    SQLiteOpenHelper(context, name, null, DB_VERSION) {

    companion object {
        private const val DB_VERSION = 1
        private const val BLOB_PREFIX = "__BLOB_FILE__:"
        private const val BLOB_THRESHOLD_CHARS = 512 * 1024
        const val KEY_ACTIVE_SNAPSHOT = "active_snapshot"
        const val KEY_ACTIVE_NODE = "active_node_id"
        const val KEY_SUMMARIES = "node_summaries"
        fun snapshotKey(nodeId: String) = "snapshot:$nodeId"
    }

    init {
        setWriteAheadLoggingEnabled(true)
    }

    private val blobDir: File
        get() = File(context.filesDir, "offline_blobs").apply { mkdirs() }

    private fun encodeValue(value: String, createdBlobs: MutableList<File>? = null): String {
        if (value.length <= BLOB_THRESHOLD_CHARS) return value
        val dir = blobDir
        val fileName = "${UUID.randomUUID()}.blob"
        val target = File(dir, fileName)
        val tmp = File(dir, "$fileName.tmp")
        tmp.writeText(value)
        if (!tmp.renameTo(target)) {
            target.writeText(value)
            tmp.delete()
        }
        createdBlobs?.add(target)
        return "$BLOB_PREFIX$fileName"
    }

    private fun decodeValue(raw: String): String? {
        if (!raw.startsWith(BLOB_PREFIX)) return raw
        val fileName = raw.removePrefix(BLOB_PREFIX)
        val file = File(blobDir, fileName)
        if (!file.exists()) return null
        return file.readText()
    }

    private fun blobFileFromRaw(raw: String?): File? =
        if (raw != null && raw.startsWith(BLOB_PREFIX)) {
            File(blobDir, raw.removePrefix(BLOB_PREFIX))
        } else {
            null
        }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE kv (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
        db.execSQL(
            "CREATE TABLE queue (id INTEGER PRIMARY KEY AUTOINCREMENT, method TEXT NOT NULL, params TEXT NOT NULL)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // No schema changes yet.
    }

    @Synchronized
    fun putKv(key: String, value: String) {
        val db = writableDatabase
        val oldRaw = db.query("kv", arrayOf("value"), "key = ?", arrayOf(key), null, null, null).use {
            if (it.moveToFirst()) it.getString(0) else null
        }
        val oldBlob = blobFileFromRaw(oldRaw)
        val created = mutableListOf<File>()
        try {
            val stored = encodeValue(value, created)
            val cv = ContentValues().apply {
                put("key", key)
                put("value", stored)
            }
            db.insertWithOnConflict("kv", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            if (oldBlob != null && oldBlob.name != stored.removePrefix(BLOB_PREFIX)) {
                runCatching { oldBlob.delete() }
            }
        } catch (t: Throwable) {
            created.forEach { runCatching { it.delete() } }
            throw t
        }
    }

    @Synchronized
    fun getKv(key: String): String? {
        val raw = readableDatabase.query("kv", arrayOf("value"), "key = ?", arrayOf(key), null, null, null).use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: return null
        return decodeValue(raw)
    }

    /** Replaces the whole queue atomically, preserving order. */
    @Synchronized
    fun replaceQueue(items: List<Pair<String, String>>) {
        val db = writableDatabase
        val oldBlobs = mutableListOf<File>()
        db.query("queue", arrayOf("params"), "params LIKE ?", arrayOf("$BLOB_PREFIX%"), null, null, null).use {
            while (it.moveToNext()) {
                blobFileFromRaw(it.getString(0))?.let(oldBlobs::add)
            }
        }
        val created = mutableListOf<File>()
        val encoded = try {
            items.map { (method, params) -> method to encodeValue(params, created) }
        } catch (t: Throwable) {
            created.forEach { runCatching { it.delete() } }
            throw t
        }
        var committed = false
        db.beginTransaction()
        try {
            db.delete("queue", null, null)
            for ((method, params) in encoded) {
                db.insert(
                    "queue", null,
                    ContentValues().apply {
                        put("method", method)
                        put("params", params)
                    }
                )
            }
            db.setTransactionSuccessful()
            committed = true
        } finally {
            db.endTransaction()
            if (committed) {
                oldBlobs.forEach { runCatching { it.delete() } }
            } else {
                created.forEach { runCatching { it.delete() } }
            }
        }
    }

    @Synchronized
    fun loadQueue(): List<Pair<String, String>> =
        readableDatabase.query("queue", arrayOf("method", "params"), null, null, null, null, "id ASC").use {
            val out = mutableListOf<Pair<String, String>>()
            while (it.moveToNext()) {
                val method = it.getString(0)
                val rawParams = it.getString(1)
                val decoded = runCatching { decodeValue(rawParams) }.getOrNull() ?: continue
                out.add(method to decoded)
            }
            out
        }

    /** Deletes any sidecar blob files (or stale `.tmp` files) not referenced by `kv` or `queue`. */
    @Synchronized
    fun pruneOrphanBlobs() {
        val dir = File(context.filesDir, "offline_blobs")
        if (!dir.exists()) return
        val referenced = mutableSetOf<String>()
        val db = readableDatabase
        db.query("kv", arrayOf("value"), "value LIKE ?", arrayOf("$BLOB_PREFIX%"), null, null, null).use {
            while (it.moveToNext()) {
                referenced.add(it.getString(0).removePrefix(BLOB_PREFIX))
            }
        }
        db.query("queue", arrayOf("params"), "params LIKE ?", arrayOf("$BLOB_PREFIX%"), null, null, null).use {
            while (it.moveToNext()) {
                referenced.add(it.getString(0).removePrefix(BLOB_PREFIX))
            }
        }
        dir.listFiles()?.forEach { file ->
            if (file.name !in referenced) {
                runCatching { file.delete() }
            }
        }
    }

    /** One-time import of the pre-SQLite JSON cache directory; imported files are deleted. */
    @Synchronized
    fun migrateLegacyJson(dir: File) {
        if (getKv("migrated_v1") != null) return
        runCatching {
            File(dir, "active_snapshot.json").takeIf { it.exists() }?.let {
                putKv(KEY_ACTIVE_SNAPSHOT, it.readText()); it.delete()
            }
            File(dir, "node_summaries.json").takeIf { it.exists() }?.let {
                putKv(KEY_SUMMARIES, it.readText()); it.delete()
            }
            File(dir, "offline_queue.json").takeIf { it.exists() }?.let { f ->
                val arr = JSONArray(f.readText())
                val items = (0 until arr.length()).map {
                    val o = arr.getJSONObject(it)
                    o.getString("method") to o.getString("params")
                }
                replaceQueue(items)
                f.delete()
            }
            putKv("migrated_v1", "1")
        }
    }
}

