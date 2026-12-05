package com.orgwritenotes.sync

import java.io.File

/**
 * Shared contract for durable key-value + offline mutation queue storage across
 * Android (`OfflineStore` backed by SQLite + sidecar blobs) and Linux Desktop
 * (`DesktopOfflineStore` backed by atomic JSON files).
 */
interface OfflinePersistence : AutoCloseable {
    fun putKv(key: String, value: String)
    fun getKv(key: String): String?
    fun deleteKv(key: String)
    fun listKeysWithPrefix(prefix: String): List<String>
    fun replaceQueue(items: List<Pair<String, String>>)
    fun loadQueue(): List<Pair<String, String>>
    fun pruneOrphanBlobs()
    fun migrateLegacyJson(dir: File)
    fun pruneSnapshotsLru(maxEntries: Int = DEFAULT_MAX_SNAPSHOTS)

    companion object {
        const val KEY_ACTIVE_SNAPSHOT = "active_snapshot"
        const val KEY_ACTIVE_NODE = "active_node_id"
        const val KEY_SUMMARIES = "node_summaries"
        const val KEY_KNOWN_ETAGS = "known_etags"
        const val SNAPSHOT_PREFIX = "snapshot:"
        const val DEFAULT_MAX_SNAPSHOTS = 40

        fun snapshotKey(nodeId: String): String = "$SNAPSHOT_PREFIX$nodeId"
    }
}
