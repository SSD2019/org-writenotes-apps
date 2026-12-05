package com.orgwritenotes.sync

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID

/**
 * D3: SQLite-backed node cache + offline mutation queue.
 *
 * Replaces the earlier ad-hoc JSON files. Uses the framework SQLite API directly (no Room/KSP
 * dependency, so offline and CI builds stay simple). Legacy JSON files are imported once.
 *
 * Payloads larger than [BLOB_THRESHOLD_CHARS] are stored as content-addressed atomic sidecar files
 * in `filesDir/offline_blobs` with a [BLOB_PREFIX] sentinel in SQLite to avoid Android's 2 MB
 * `CursorWindow` row limit and eliminate write amplification when re-persisting the queue.
 */
class OfflineStore(private val context: Context, name: String = "org_writenotes.db") :
    SQLiteOpenHelper(context, name, null, DB_VERSION),
    OfflinePersistence {

    companion object {
        private const val DB_VERSION = 1
        private const val BLOB_PREFIX = "__BLOB_FILE__:"
        private const val BLOB_THRESHOLD_CHARS = 512 * 1024
        const val KEY_ACTIVE_SNAPSHOT = OfflinePersistence.KEY_ACTIVE_SNAPSHOT
        const val KEY_ACTIVE_NODE = OfflinePersistence.KEY_ACTIVE_NODE
        const val KEY_SUMMARIES = OfflinePersistence.KEY_SUMMARIES
        const val KEY_KNOWN_ETAGS = OfflinePersistence.KEY_KNOWN_ETAGS
        const val DEFAULT_MAX_SNAPSHOTS = OfflinePersistence.DEFAULT_MAX_SNAPSHOTS
        fun snapshotKey(nodeId: String): String = OfflinePersistence.snapshotKey(nodeId)

        private fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                val v = b.toInt() and 0xFF
                sb.append(Character.forDigit(v ushr 4, 16))
                sb.append(Character.forDigit(v and 0x0F, 16))
            }
            return sb.toString()
        }

        private fun escapeLike(prefix: String): String =
            buildString(prefix.length) {
                for (ch in prefix) {
                    if (ch == '\\' || ch == '%' || ch == '_') append('\\')
                    append(ch)
                }
            }
    }

    private var accessCounter = 0L
    private val snapshotAccessOrder = LinkedHashMap<String, Long>(64, 0.75f, true)

    init {
        setWriteAheadLoggingEnabled(true)
    }

    private val blobDir: File
        get() = File(context.filesDir, "offline_blobs").apply { mkdirs() }

    private fun writeBytesAtomicallyWithSync(target: File, bytes: ByteArray) {
        val dir = target.parentFile?.apply { mkdirs() } ?: blobDir
        val tmp = File(dir, "${target.name}.${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (!tmp.renameTo(target)) {
                FileOutputStream(target).use { fos ->
                    fos.write(bytes)
                    fos.flush()
                    runCatching { fos.fd.sync() }
                }
                tmp.delete()
            }
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
    }

    /**
     * Content-addressed sidecar encoding: identical multi-MB `.svgz` payloads map to the same
     * `<sha256>.blob` file, so `replaceQueue` on unrelated mutations never rewrites unchanged blobs.
     */
    private fun encodeValue(value: String, createdBlobs: MutableList<File>? = null): String {
        if (value.length <= BLOB_THRESHOLD_CHARS) return value
        val dir = blobDir
        val bytes = value.toByteArray(Charsets.UTF_8)
        val fileName = "${sha256Hex(bytes)}.blob"
        val target = File(dir, fileName)
        if (!target.exists() || target.length() == 0L) {
            writeBytesAtomicallyWithSync(target, bytes)
            createdBlobs?.add(target)
        }
        return "$BLOB_PREFIX$fileName"
    }

    private fun decodeValue(raw: String): String? {
        if (!raw.startsWith(BLOB_PREFIX)) return raw
        val fileName = raw.removePrefix(BLOB_PREFIX)
        val file = File(blobDir, fileName)
        if (!file.exists()) return null
        return file.readText(Charsets.UTF_8)
    }

    private fun blobFileFromRaw(raw: String?): File? =
        if (raw != null && raw.startsWith(BLOB_PREFIX)) {
            File(blobDir, raw.removePrefix(BLOB_PREFIX))
        } else {
            null
        }

    private fun isBlobReferenced(db: SQLiteDatabase, blobFileName: String): Boolean {
        val sentinel = "$BLOB_PREFIX$blobFileName"
        val inKv = db.query("kv", arrayOf("key"), "value = ?", arrayOf(sentinel), null, null, null, "1")
            .use { it.moveToFirst() }
        if (inKv) return true
        return db.query("queue", arrayOf("id"), "params = ?", arrayOf(sentinel), null, null, null, "1")
            .use { it.moveToFirst() }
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
    override fun putKv(key: String, value: String) {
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
            if (key.startsWith(OfflinePersistence.SNAPSHOT_PREFIX)) {
                snapshotAccessOrder[key] = ++accessCounter
            }
            if (oldBlob != null && oldBlob.name != stored.removePrefix(BLOB_PREFIX) && !isBlobReferenced(db, oldBlob.name)) {
                runCatching { oldBlob.delete() }
            }
        } catch (t: Throwable) {
            created.forEach { runCatching { it.delete() } }
            throw t
        }
    }

    @Synchronized
    override fun getKv(key: String): String? {
        val raw = readableDatabase.query("kv", arrayOf("value"), "key = ?", arrayOf(key), null, null, null).use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: return null
        if (key.startsWith(OfflinePersistence.SNAPSHOT_PREFIX)) {
            snapshotAccessOrder[key] = ++accessCounter
        }
        return decodeValue(raw)
    }

    @Synchronized
    override fun deleteKv(key: String) {
        val db = writableDatabase
        val oldRaw = db.query("kv", arrayOf("value"), "key = ?", arrayOf(key), null, null, null).use {
            if (it.moveToFirst()) it.getString(0) else null
        }
        db.delete("kv", "key = ?", arrayOf(key))
        snapshotAccessOrder.remove(key)
        val oldBlob = blobFileFromRaw(oldRaw)
        if (oldBlob != null && !isBlobReferenced(db, oldBlob.name)) {
            runCatching { oldBlob.delete() }
        }
    }

    @Synchronized
    override fun listKeysWithPrefix(prefix: String): List<String> {
        val pattern = "${escapeLike(prefix)}%"
        return readableDatabase.query(
            "kv",
            arrayOf("key"),
            "key LIKE ? ESCAPE '\\'",
            arrayOf(pattern),
            null,
            null,
            "key ASC"
        ).use { cursor ->
            val keys = mutableListOf<String>()
            while (cursor.moveToNext()) {
                val k = cursor.getString(0)
                if (k.startsWith(prefix)) {
                    keys.add(k)
                }
            }
            keys
        }
    }

    /** Replaces the whole queue atomically, preserving order and reusing unchanged sidecar blobs. */
    @Synchronized
    override fun replaceQueue(items: List<Pair<String, String>>) {
        val db = writableDatabase
        val oldBlobs = linkedSetOf<File>()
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
        val newBlobNames = encoded.mapNotNull { (_, stored) ->
            if (stored.startsWith(BLOB_PREFIX)) stored.removePrefix(BLOB_PREFIX) else null
        }.toSet()
        var committed = false
        db.beginTransaction()
        try {
            db.delete("queue", null, null)
            for ((method, params) in encoded) {
                db.insert(
                    "queue",
                    null,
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
                for (oldFile in oldBlobs) {
                    if (oldFile.name !in newBlobNames && !isBlobReferenced(db, oldFile.name)) {
                        runCatching { oldFile.delete() }
                    }
                }
            } else {
                created.forEach { runCatching { it.delete() } }
            }
        }
    }

    @Synchronized
    override fun loadQueue(): List<Pair<String, String>> =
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

    /** Evicts least-recently-used `snapshot:*` entries beyond [maxEntries] (never evicting active node). */
    @Synchronized
    override fun pruneSnapshotsLru(maxEntries: Int) {
        if (maxEntries <= 0) return
        val db = writableDatabase
        val rows = mutableListOf<Pair<Long, String>>()
        var maxRowId = 0L
        db.query(
            "kv",
            arrayOf("rowid", "key"),
            "key LIKE ?",
            arrayOf("${OfflinePersistence.SNAPSHOT_PREFIX}%"),
            null,
            null,
            "rowid ASC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val rowId = cursor.getLong(0)
                val key = cursor.getString(1)
                if (key.startsWith(OfflinePersistence.SNAPSHOT_PREFIX)) {
                    rows.add(rowId to key)
                    if (rowId > maxRowId) maxRowId = rowId
                }
            }
        }
        if (rows.size <= maxEntries) return

        val activeNodeId = db.query("kv", arrayOf("value"), "key = ?", arrayOf(KEY_ACTIVE_NODE), null, null, null)
            .use { if (it.moveToFirst()) decodeValue(it.getString(0)) else null }
        val protectedKey = activeNodeId?.takeIf { it.isNotEmpty() }?.let { snapshotKey(it) }

        val ranked = rows.sortedByDescending { (rowId, key) ->
            when {
                key == protectedKey -> Long.MAX_VALUE
                else -> snapshotAccessOrder[key]?.let { maxRowId + it } ?: rowId
            }
        }
        for ((_, evictedKey) in ranked.drop(maxEntries)) {
            deleteKv(evictedKey)
        }
    }

    /** Deletes any sidecar blob files (or stale `.tmp` files) not referenced by `kv` or `queue`. */
    @Synchronized
    override fun pruneOrphanBlobs() {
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
            if (file.name.endsWith(".tmp") || file.name !in referenced) {
                runCatching { file.delete() }
            }
        }
    }

    /** One-time import of the pre-SQLite JSON cache directory; imported files are deleted. */
    @Synchronized
    override fun migrateLegacyJson(dir: File) {
        if (getKv("migrated_v1") != null) return
        runCatching {
            File(dir, "active_snapshot.json").takeIf { it.exists() }?.let {
                putKv(KEY_ACTIVE_SNAPSHOT, it.readText(Charsets.UTF_8))
                it.delete()
            }
            File(dir, "node_summaries.json").takeIf { it.exists() }?.let {
                putKv(KEY_SUMMARIES, it.readText(Charsets.UTF_8))
                it.delete()
            }
            File(dir, "offline_queue.json").takeIf { it.exists() }?.let { f ->
                val arr = JSONArray(f.readText(Charsets.UTF_8))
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
