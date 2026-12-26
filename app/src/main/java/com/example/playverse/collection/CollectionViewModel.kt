package com.example.playverse.collection

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.ArrayDeque
import java.util.UUID

/**
 * Repository contract consumed by [CollectionViewModel].
 */
interface CollectionRepository {
    fun observeCollection(collectionId: String): Flow<List<CollectionEntry>>
    suspend fun getCollection(collectionId: String): GameCollection?
    suspend fun saveEntry(entry: CollectionEntry)
    suspend fun deleteEntry(entryId: String)
    suspend fun restoreEntry(entry: CollectionEntry)
    suspend fun sync(collectionId: String): SyncResult
}

/**
 * Immutable UI snapshot exposed to the collection detail screen.
 */
data class CollectionUiState(
    val collection: GameCollection? = null,
    val visibleEntries: List<CollectionEntry> = emptyList(),
    val filter: CollectionFilter = CollectionFilter(),
    val stats: CollectionStats? = null,
    val isLoading: Boolean = false,
    val isSyncing: Boolean = false,
    val canUndo: Boolean = false,
    val errorMessage: String? = null
)

/**
 * ViewModel powering offline collections: filtering, sorting, optimistic mutations,
 * undo history, batch edits, and export generation.
 */
class CollectionViewModel(
    private val repository: CollectionRepository,
    private val formatter: CollectionFormatter = CollectionFormatter()
) : ViewModel() {

    private val _uiState = MutableStateFlow(CollectionUiState())
    val uiState: StateFlow<CollectionUiState> = _uiState.asStateFlow()

    private val _exportedPayload = MutableStateFlow<String?>(null)
    val exportedPayload: StateFlow<String?> = _exportedPayload.asStateFlow()

    private val undoStack = ArrayDeque<UndoRecord>()
    private var activeCollectionId: String? = null
    private var observeJob: Job? = null
    private var lastLoadedEntries: List<CollectionEntry> = emptyList()

    /**
     * Opens a collection and loads its metadata and live entries.
     */
    fun openCollection(collectionId: String) {
        activeCollectionId = collectionId
        _uiState.value = _uiState.value.copy(isLoading = true, errorMessage = null)
        viewModelScope.launch {
            val collection = repository.getCollection(collectionId)
            _uiState.value = _uiState.value.copy(
                collection = collection,
                isLoading = false
            )
            applyFilter(_uiState.value.filter)
        }
    }

    /**
     * Updates the active filter and refreshes visible entries from the repository flow.
     */
    fun applyFilter(filter: CollectionFilter) {
        val collectionId = activeCollectionId ?: return
        _uiState.value = _uiState.value.copy(filter = filter, errorMessage = null)
        observeJob?.cancel()
        observeJob = viewModelScope.launch {
            repository.observeCollection(collectionId).collect { entries ->
                lastLoadedEntries = entries
                val visible = formatter.filterAndSort(entries, filter)
                val stats = formatter.computeStats(entries)
                _uiState.value = _uiState.value.copy(
                    visibleEntries = visible,
                    stats = stats,
                    isLoading = false,
                    canUndo = undoStack.isNotEmpty()
                )
            }
        }
    }

    /**
     * Convenience helper to update only the search query text.
     */
    fun updateSearchQuery(query: String) {
        applyFilter(_uiState.value.filter.copy(query = query))
    }

    /**
     * Convenience helper to change sort ordering.
     */
    fun updateSortOrder(sortOrder: SortOrder) {
        applyFilter(_uiState.value.filter.copy(sortOrder = sortOrder))
    }

    /**
     * Updates user notes for an entry and pushes the previous snapshot onto the undo stack.
     */
    fun updateNotes(entryId: String, newNotes: String) {
        val existing = lastLoadedEntries.firstOrNull { it.entryId == entryId } ?: return
        pushUndo(CollectionActionType.UPDATE_NOTES, existing, entryId)
        val updated = existing.copy(
            notes = newNotes.trim(),
            updatedAtMs = System.currentTimeMillis(),
            version = existing.version + 1L,
            syncStatus = SyncStatus.PENDING_UPLOAD
        )
        persistEntry(updated)
    }

    /**
     * Replaces tags on an entry using normalized tag names.
     */
    fun updateTags(entryId: String, tags: List<String>) {
        val existing = lastLoadedEntries.firstOrNull { it.entryId == entryId } ?: return
        pushUndo(CollectionActionType.UPDATE_TAGS, existing, entryId)
        val updated = existing.copy(
            tags = formatter.normalizeTags(tags),
            updatedAtMs = System.currentTimeMillis(),
            version = existing.version + 1L,
            syncStatus = SyncStatus.PENDING_UPLOAD
        )
        persistEntry(updated)
    }

    /**
     * Sets a 1-10 rating (or clears it when null) for an entry.
     */
    fun updateRating(entryId: String, rating: Int?) {
        val existing = lastLoadedEntries.firstOrNull { it.entryId == entryId } ?: return
        val clamped = rating?.coerceIn(1, 10)
        pushUndo(CollectionActionType.UPDATE_RATING, existing, entryId)
        val updated = existing.copy(
            rating = clamped,
            updatedAtMs = System.currentTimeMillis(),
            version = existing.version + 1L,
            syncStatus = SyncStatus.PENDING_UPLOAD
        )
        persistEntry(updated)
    }

    /**
     * Marks an entry deleted locally and pushes its previous state onto the undo stack.
     */
    fun removeEntry(entryId: String) {
        val existing = lastLoadedEntries.firstOrNull { it.entryId == entryId } ?: return
        pushUndo(CollectionActionType.REMOVE_ITEM, existing, entryId)
        viewModelScope.launch {
            try {
                repository.deleteEntry(entryId)
                _uiState.value = _uiState.value.copy(canUndo = undoStack.isNotEmpty())
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    errorMessage = e.message ?: "Failed to remove item"
                )
            }
        }
    }

    /**
     * Adds a tag across multiple entries in a single batch call.
     */
    fun addTagToBatch(entryIds: Set<String>, tag: String) {
        if (entryIds.isEmpty() || tag.isBlank()) return
        val normalized = formatter.normalizeTags(listOf(tag))
        if (normalized.isEmpty()) return
        val now = System.currentTimeMillis()
        viewModelScope.launch {
            for (entry in lastLoadedEntries) {
                if (entry.entryId !in entryIds) continue
                val mergedTags = formatter.normalizeTags(entry.tags + normalized)
                repository.saveEntry(
                    entry.copy(
                        tags = mergedTags,
                        updatedAtMs = now,
                        version = entry.version + 1L,
                        syncStatus = SyncStatus.PENDING_UPLOAD
                    )
                )
            }
        }
    }

    /**
     * Reverts the most recent reversible mutation.
     */
    fun undoLastAction() {
        val record = undoStack.pollFirst() ?: return
        _uiState.value = _uiState.value.copy(canUndo = undoStack.isNotEmpty())
        viewModelScope.launch {
            try {
                val previous = record.previousEntry
                if (previous != null) {
                    val currentVersion = lastLoadedEntries
                        .firstOrNull { it.entryId == previous.entryId }
                        ?.version ?: previous.version
                    repository.restoreEntry(
                        previous.copy(
                            updatedAtMs = System.currentTimeMillis(),
                            version = maxOf(previous.version, currentVersion) + 1L,
                            syncStatus = SyncStatus.PENDING_UPLOAD
                        )
                    )
                } else {
                    repository.deleteEntry(record.targetEntryId)
                }
            } catch (e: Exception) {
                undoStack.addFirst(record)
                _uiState.value = _uiState.value.copy(
                    canUndo = undoStack.isNotEmpty(),
                    errorMessage = e.message ?: "Undo failed"
                )
            }
        }
    }

    /**
     * Triggers an on-demand sync for the currently open collection.
     */
    fun triggerSync() {
        val collectionId = activeCollectionId ?: return
        if (_uiState.value.isSyncing) return
        _uiState.value = _uiState.value.copy(isSyncing = true, errorMessage = null)
        viewModelScope.launch {
            try {
                val result = repository.sync(collectionId)
                _uiState.value = _uiState.value.copy(
                    isSyncing = false,
                    errorMessage = result.errorMessage
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isSyncing = false,
                    errorMessage = e.message ?: "Sync failed"
                )
            }
        }
    }

    /**
     * Generates a CSV export payload for the active collection's entries.
     */
    fun exportCsv() {
        _exportedPayload.value = formatter.exportToCsv(lastLoadedEntries)
    }

    /**
     * Generates a JSON export payload for the active collection.
     */
    fun exportJson() {
        val collection = _uiState.value.collection ?: return
        _exportedPayload.value = formatter.exportToJson(collection, lastLoadedEntries)
    }

    /**
     * Clears the transient error banner.
     */
    fun clearError() {
        _uiState.value = _uiState.value.copy(errorMessage = null)
    }

    private fun persistEntry(entry: CollectionEntry) {
        viewModelScope.launch {
            try {
                repository.saveEntry(entry)
                _uiState.value = _uiState.value.copy(canUndo = undoStack.isNotEmpty())
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    errorMessage = e.message ?: "Failed to save changes"
                )
            }
        }
    }

    private fun pushUndo(
        type: CollectionActionType,
        previous: CollectionEntry?,
        targetEntryId: String
    ) {
        undoStack.addFirst(
            UndoRecord(
                id = UUID.randomUUID().toString(),
                type = type,
                previousEntry = previous,
                targetEntryId = targetEntryId
            )
        )
        while (undoStack.size > MAX_UNDO_HISTORY) {
            undoStack.removeLast()
        }
    }

    companion object {
        private const val MAX_UNDO_HISTORY = 25
    }
}
