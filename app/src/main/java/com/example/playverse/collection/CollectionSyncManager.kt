package com.example.playverse.collection

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Storage contract used by [CollectionSyncManager] to persist local collection changes.
 */
interface CollectionLocalStore {
    suspend fun getPendingEntries(collectionId: String): List<CollectionEntry>
    suspend fun getEntryById(entryId: String): CollectionEntry?
    suspend fun upsertEntries(entries: List<CollectionEntry>)
    suspend fun markSynced(entryIds: List<String>, syncedAtMs: Long)
    suspend fun markConflict(entryId: String)
}

/**
 * Remote API contract used by [CollectionSyncManager] to push and pull collection state.
 */
interface CollectionRemoteApi {
    suspend fun pushEntries(collectionId: String, entries: List<CollectionEntry>): List<String>
    suspend fun pullEntriesPage(collectionId: String, cursor: String?, pageSize: Int): RemoteSyncPage
}

/**
 * Coordinates offline-first synchronization between [CollectionLocalStore] and
 * [CollectionRemoteApi], including exponential backoff retries, cursor pagination,
 * and conflict resolution.
 */
class CollectionSyncManager(
    private val localStore: CollectionLocalStore,
    private val remoteApi: CollectionRemoteApi,
    private val defaultStrategy: ConflictResolution = ConflictResolution.NEWEST_WINS,
    private val pageSize: Int = 50,
    private val maxRetries: Int = 3,
    private val baseBackoffMs: Long = 500L
) {
    private val _syncResults = MutableStateFlow<Map<String, SyncResult>>(emptyMap())
    val syncResults: StateFlow<Map<String, SyncResult>> = _syncResults.asStateFlow()

    private val _activeSyncs = MutableStateFlow<Set<String>>(emptySet())
    val activeSyncs: StateFlow<Set<String>> = _activeSyncs.asStateFlow()

    private val inFlight = ConcurrentHashMap<String, Long>()
    private val retryCounts = ConcurrentHashMap<String, Int>()

    /**
     * Synchronizes local pending changes for [collectionId] and pulls remote updates.
     */
    suspend fun syncCollection(
        collectionId: String,
        strategy: ConflictResolution = defaultStrategy
    ): SyncResult {
        val startedAt = System.currentTimeMillis()
        if (inFlight.putIfAbsent(collectionId, startedAt) != null) {
            return SyncResult(
                collectionId = collectionId,
                pushedCount = 0,
                pulledCount = 0,
                conflictsResolved = 0,
                durationMs = 0L,
                errorMessage = "Sync already running for $collectionId"
            )
        }

        _activeSyncs.value = inFlight.keys.toSet()

        var pushedCount = 0
        var pulledCount = 0
        var conflictsResolved = 0

        return try {
            val pending = localStore.getPendingEntries(collectionId)
            if (pending.isNotEmpty()) {
                val syncedIds = pushWithRetry(collectionId, pending)
                pushedCount = syncedIds.size
                if (syncedIds.isNotEmpty()) {
                    localStore.markSynced(syncedIds, System.currentTimeMillis())
                }
            }

            val remoteEntries = pullAllPages(collectionId)
            val mergeOutcome = mergeRemoteEntries(remoteEntries, strategy)
            pulledCount = mergeOutcome.appliedCount
            conflictsResolved = mergeOutcome.conflictsResolved

            retryCounts.remove(collectionId)
            val result = SyncResult(
                collectionId = collectionId,
                pushedCount = pushedCount,
                pulledCount = pulledCount,
                conflictsResolved = conflictsResolved,
                durationMs = System.currentTimeMillis() - startedAt
            )
            updateResult(result)
            result
        } catch (e: IOException) {
            val failures = (retryCounts[collectionId] ?: 0) + 1
            retryCounts[collectionId] = failures
            val result = SyncResult(
                collectionId = collectionId,
                pushedCount = pushedCount,
                pulledCount = pulledCount,
                conflictsResolved = conflictsResolved,
                durationMs = System.currentTimeMillis() - startedAt,
                errorMessage = e.message ?: "Network error during sync"
            )
            updateResult(result)
            result
        } finally {
            inFlight.remove(collectionId)
            _activeSyncs.value = inFlight.keys.toSet()
        }
    }

    /**
     * Pushes a batch of pending entries with exponential backoff for transient IO failures.
     */
    private suspend fun pushWithRetry(
        collectionId: String,
        entries: List<CollectionEntry>
    ): List<String> {
        var attempt = 0
        var lastError: IOException? = null
        while (attempt <= maxRetries) {
            try {
                return remoteApi.pushEntries(collectionId, entries)
            } catch (e: IOException) {
                lastError = e
                if (attempt == maxRetries) break
                val delayMs = baseBackoffMs * (1L shl attempt)
                delay(delayMs.coerceAtMost(MAX_BACKOFF_MS))
                attempt++
            }
        }
        throw lastError ?: IOException("Push failed after $maxRetries retries")
    }

    /**
     * Pulls every remote page sequentially using cursor pagination.
     */
    private suspend fun pullAllPages(collectionId: String): List<CollectionEntry> {
        val collected = mutableListOf<CollectionEntry>()
        var cursor: String? = null
        while (true) {
            val page = pullPageWithRetry(collectionId, cursor)
            if (page.items.isEmpty()) break
            collected.addAll(page.items)
            cursor = page.nextCursor ?: break
        }
        return collected
    }

    private suspend fun pullPageWithRetry(
        collectionId: String,
        cursor: String?
    ): RemoteSyncPage {
        var attempt = 0
        var lastError: IOException? = null
        while (attempt <= maxRetries) {
            try {
                return remoteApi.pullEntriesPage(collectionId, cursor, pageSize)
            } catch (e: IOException) {
                lastError = e
                if (attempt == maxRetries) break
                val delayMs = baseBackoffMs * (1L shl attempt)
                delay(delayMs.coerceAtMost(MAX_BACKOFF_MS))
                attempt++
            }
        }
        throw lastError ?: IOException("Pull page failed after $maxRetries retries")
    }

    /**
     * Resolves conflicts between local and remote entries and writes merged records.
     */
    private suspend fun mergeRemoteEntries(
        remoteEntries: List<CollectionEntry>,
        strategy: ConflictResolution
    ): MergeOutcome {
        val toUpsert = mutableListOf<CollectionEntry>()
        var conflictsResolved = 0

        for (remote in remoteEntries) {
            val local = localStore.getEntryById(remote.entryId)
            if (local == null) {
                toUpsert.add(remote.copy(syncStatus = SyncStatus.SYNCED))
                continue
            }

            if (local.syncStatus == SyncStatus.SYNCED) {
                if (remote.version >= local.version) {
                    toUpsert.add(remote.copy(syncStatus = SyncStatus.SYNCED))
                }
                continue
            }

            val resolved = resolveConflict(local, remote, strategy)
            if (resolved == null) {
                localStore.markConflict(local.entryId)
            } else {
                toUpsert.add(resolved)
                conflictsResolved++
            }
        }

        if (toUpsert.isNotEmpty()) {
            localStore.upsertEntries(toUpsert)
        }
        return MergeOutcome(appliedCount = toUpsert.size, conflictsResolved = conflictsResolved)
    }

    /**
     * Determines the winning entry version under [strategy], or returns null when manual
     * resolution is required.
     */
    fun resolveConflict(
        local: CollectionEntry,
        remote: CollectionEntry,
        strategy: ConflictResolution
    ): CollectionEntry? {
        return when (strategy) {
            ConflictResolution.KEEP_LOCAL -> local.copy(
                version = maxOf(local.version, remote.version) + 1L,
                syncStatus = SyncStatus.PENDING_UPLOAD
            )
            ConflictResolution.KEEP_REMOTE -> remote.copy(
                syncStatus = SyncStatus.SYNCED
            )
            ConflictResolution.NEWEST_WINS -> {
                if (local.updatedAtMs >= remote.updatedAtMs) {
                    local.copy(
                        version = maxOf(local.version, remote.version) + 1L,
                        syncStatus = SyncStatus.PENDING_UPLOAD
                    )
                } else {
                    remote.copy(syncStatus = SyncStatus.SYNCED)
                }
            }
            ConflictResolution.MANUAL -> null
        }
    }

    /**
     * Computes the number of consecutive failed sync attempts for [collectionId].
     */
    fun getRetryCount(collectionId: String): Int = retryCounts[collectionId] ?: 0

    /**
     * Clears cached sync metrics for [collectionId].
     */
    fun clearStatus(collectionId: String) {
        retryCounts.remove(collectionId)
        _syncResults.value = _syncResults.value - collectionId
    }

    private fun updateResult(result: SyncResult) {
        _syncResults.update { current -> current + (result.collectionId to result) }
    }

    private data class MergeOutcome(
        val appliedCount: Int,
        val conflictsResolved: Int
    )

    companion object {
        private const val MAX_BACKOFF_MS = 15_000L
    }
}
