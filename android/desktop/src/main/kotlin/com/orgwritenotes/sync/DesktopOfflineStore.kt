@file:Suppress("ktlint")

package com.orgwritenotes.sync

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

/**
 * Desktop Linux implementation of `OfflineStore` backed by atomic JSON files in
 * `~/.local/share/org-writenotes/offline_store_<name>/` with `0700` dir / `0600` file permissions.
 * Implements [OfflinePersistence] to match Android's `OfflineStore` contract cleanly.
 */
class OfflineStore(
    private val context: Context,
    name: String = "org_writenotes.db"
) : OfflinePersistence {

    companion object {
        const val KEY_ACTIVE_SNAPSHOT = OfflinePersistence.KEY_ACTIVE_SNAPSHOT
        const val KEY_ACTIVE_NODE = OfflinePersistence.KEY_ACTIVE_NODE
        const val KEY_SUMMARIES = OfflinePersistence.KEY_SUMMARIES
        const val KEY_KNOWN_ETAGS = OfflinePersistence.KEY_KNOWN_ETAGS
        const val DEFAULT_MAX_SNAPSHOTS = OfflinePersistence.DEFAULT_MAX_SNAPSHOTS
        fun snapshotKey(nodeId: String): String = OfflinePersistence.snapshotKey(nodeId)
    }

    private val storeDir = File(context.filesDir, "offline_store_${name.replace('.', '_')}").also {
        ensureDirSecure(it)
    }
    private val kvFile = File(storeDir, "kv.json")
    private val queueFile = File(storeDir, "queue.json")
    private val kvMap = LinkedHashMap<String, String>()
    private val queueList = mutableListOf<Pair<String, String>>()
    private var accessCounter = 0L
    private val snapshotAccessOrder = LinkedHashMap<String, Long>(64, 0.75f, true)

    init {
        loadFromDisk()
    }

    private fun ensureDirSecure(dir: File) {
        if (!dir.exists()) {
            Files.createDirectories(dir.toPath())
        }
        runCatching {
            Files.setPosixFilePermissions(dir.toPath(), PosixFilePermissions.fromString("rwx------"))
        }
    }

    private fun writeFileAtomically(target: File, content: String) {
        ensureDirSecure(storeDir)
        val tmp = File(storeDir, "${target.name}.${UUID.randomUUID()}.tmp")
        val bytes = content.toByteArray(Charsets.UTF_8)
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            runCatching {
                Files.setPosixFilePermissions(tmp.toPath(), PosixFilePermissions.fromString("rw-------"))
            }
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            runCatching {
                Files.setPosixFilePermissions(target.toPath(), PosixFilePermissions.fromString("rw-------"))
            }
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(tmp.toPath()) }
            throw t
        }
    }

    @Synchronized
    private fun loadFromDisk() {
        try {
            if (kvFile.exists()) {
                val obj = JSONObject(kvFile.readText(Charsets.UTF_8))
                for (k in obj.keys()) {
                    val v = obj.optString(k, "")
                    kvMap[k] = v
                    if (k.startsWith(OfflinePersistence.SNAPSHOT_PREFIX)) {
                        snapshotAccessOrder[k] = ++accessCounter
                    }
                }
            }
            if (queueFile.exists()) {
                val arr = JSONArray(queueFile.readText(Charsets.UTF_8))
                queueList.clear()
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    queueList.add(item.optString("method", "") to item.optString("params", ""))
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun serializeKv(map: Map<String, String>): String {
        val obj = JSONObject()
        for ((k, v) in map) {
            obj.put(k, v)
        }
        return obj.toString()
    }

    private fun serializeQueue(items: List<Pair<String, String>>): String {
        val arr = JSONArray()
        for ((m, p) in items) {
            arr.put(
                JSONObject().apply {
                    put("method", m)
                    put("params", p)
                }
            )
        }
        return arr.toString()
    }

    @Synchronized
    override fun putKv(key: String, value: String) {
        val prev = kvMap.put(key, value)
        try {
            writeFileAtomically(kvFile, serializeKv(kvMap))
            if (key.startsWith(OfflinePersistence.SNAPSHOT_PREFIX)) {
                snapshotAccessOrder[key] = ++accessCounter
            }
        } catch (t: Throwable) {
            if (prev == null) kvMap.remove(key) else kvMap[key] = prev
            throw t
        }
    }

    @Synchronized
    override fun getKv(key: String): String? {
        val v = kvMap[key] ?: return null
        if (key.startsWith(OfflinePersistence.SNAPSHOT_PREFIX)) {
            snapshotAccessOrder[key] = ++accessCounter
        }
        return v
    }

    @Synchronized
    override fun deleteKv(key: String) {
        if (!kvMap.containsKey(key)) return
        val prev = kvMap.remove(key)
        try {
            writeFileAtomically(kvFile, serializeKv(kvMap))
            snapshotAccessOrder.remove(key)
        } catch (t: Throwable) {
            if (prev != null) kvMap[key] = prev
            throw t
        }
    }

    @Synchronized
    override fun listKeysWithPrefix(prefix: String): List<String> =
        kvMap.keys.filter { it.startsWith(prefix) }.sorted()

    @Synchronized
    override fun replaceQueue(items: List<Pair<String, String>>) {
        val serialized = serializeQueue(items)
        writeFileAtomically(queueFile, serialized)
        queueList.clear()
        queueList.addAll(items)
    }

    @Synchronized
    override fun loadQueue(): List<Pair<String, String>> = queueList.toList()

    @Synchronized
    override fun pruneSnapshotsLru(maxEntries: Int) {
        if (maxEntries <= 0) return
        val snapKeys = kvMap.keys.filter { it.startsWith(OfflinePersistence.SNAPSHOT_PREFIX) }
        if (snapKeys.size <= maxEntries) return
        val protectedKey = kvMap[KEY_ACTIVE_NODE]?.takeIf { it.isNotEmpty() }?.let { snapshotKey(it) }
        val ranked = snapKeys.sortedByDescending { key ->
            if (key == protectedKey) Long.MAX_VALUE else (snapshotAccessOrder[key] ?: 0L)
        }
        val toEvict = ranked.drop(maxEntries)
        if (toEvict.isEmpty()) return
        val removed = mutableMapOf<String, String>()
        for (k in toEvict) {
            kvMap.remove(k)?.let { removed[k] = it }
        }
        try {
            writeFileAtomically(kvFile, serializeKv(kvMap))
            toEvict.forEach { snapshotAccessOrder.remove(it) }
        } catch (t: Throwable) {
            kvMap.putAll(removed)
            throw t
        }
    }

    @Synchronized
    override fun pruneOrphanBlobs() {
        if (!storeDir.exists()) return
        storeDir.listFiles()?.forEach { f ->
            if (f.name.endsWith(".tmp") || (f.name != kvFile.name && f.name != queueFile.name)) {
                runCatching { f.delete() }
            }
        }
    }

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

    override fun close() {}
}
