package com.example.playverse.collection

import com.example.playverse.data.model.Game

/**
 * Sync lifecycle state for a locally cached collection item or folder.
 */
enum class SyncStatus {
    SYNCED,
    PENDING_UPLOAD,
    PENDING_DELETE,
    CONFLICT,
    FAILED
}

/**
 * Supported sort orders for displaying games inside a collection.
 */
enum class SortOrder {
    ADDED_DESC,
    ADDED_ASC,
    TITLE_ASC,
    TITLE_DESC,
    PLAYTIME_DESC,
    RATING_DESC,
    RELEASE_DATE_DESC
}

/**
 * Strategy applied when local and remote revisions diverge during sync.
 */
enum class ConflictResolution {
    KEEP_LOCAL,
    KEEP_REMOTE,
    NEWEST_WINS,
    MANUAL
}

/**
 * High-level action types stored on the ViewModel undo stack.
 */
enum class CollectionActionType {
    ADD_ITEM,
    REMOVE_ITEM,
    UPDATE_NOTES,
    UPDATE_TAGS,
    UPDATE_RATING,
    MOVE_ITEM
}

/**
 * Represents a user-curated offline collection of games.
 */
data class GameCollection(
    val id: String,
    val name: String,
    val description: String = "",
    val isPinned: Boolean = false,
    val isPublic: Boolean = false,
    val ownerId: String = "local",
    val version: Long = 1L,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis(),
    val syncStatus: SyncStatus = SyncStatus.PENDING_UPLOAD
)

/**
 * Represents a single game entry inside a [GameCollection].
 */
data class CollectionEntry(
    val entryId: String,
    val collectionId: String,
    val gameId: Int,
    val title: String,
    val genre: String,
    val platform: String,
    val releaseDate: String = "",
    val rating: Int? = null,
    val playtimeMinutes: Int = 0,
    val completed: Boolean = false,
    val notes: String = "",
    val tags: List<String> = emptyList(),
    val addedAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis(),
    val deleted: Boolean = false,
    val version: Long = 1L,
    val syncStatus: SyncStatus = SyncStatus.PENDING_UPLOAD
) {
    fun toGameStub(): Game = Game(
        id = gameId,
        title = title,
        thumbnail = "",
        shortDescription = notes,
        gameUrl = "",
        genre = genre,
        platform = platform,
        publisher = "",
        developer = "",
        releaseDate = releaseDate,
        profileUrl = ""
    )
}

/**
 * Filter specification applied to the entries shown inside a collection screen.
 */
data class CollectionFilter(
    val query: String = "",
    val genre: String? = null,
    val platform: String? = null,
    val requiredTags: Set<String> = emptySet(),
    val minRating: Int? = null,
    val onlyCompleted: Boolean = false,
    val includeDeleted: Boolean = false,
    val sortOrder: SortOrder = SortOrder.ADDED_DESC
) {
    fun hasActiveConstraints(): Boolean =
        query.isNotBlank() ||
            !genre.isNullOrBlank() ||
            !platform.isNullOrBlank() ||
            requiredTags.isNotEmpty() ||
            minRating != null ||
            onlyCompleted
}

/**
 * Aggregated metrics computed for a collection header summary.
 */
data class CollectionStats(
    val totalGames: Int,
    val completedGames: Int,
    val ratedGames: Int,
    val totalPlaytimeMinutes: Int,
    val averagePlaytimePerRatedGame: Int,
    val averageRating: Double,
    val topGenres: List<Pair<String, Int>>,
    val platformBreakdown: Map<String, Int>
)

/**
 * Paginated response payload returned by the remote collection sync API.
 */
data class RemoteSyncPage(
    val items: List<CollectionEntry>,
    val nextCursor: String? = null,
    val serverTimeMs: Long = System.currentTimeMillis()
)

/**
 * Result returned after attempting a collection sync cycle.
 */
data class SyncResult(
    val collectionId: String,
    val pushedCount: Int,
    val pulledCount: Int,
    val conflictsResolved: Int,
    val durationMs: Long,
    val errorMessage: String? = null
) {
    val isSuccess: Boolean get() = errorMessage == null
}

/**
 * Snapshot stored on the undo stack for reversible user mutations.
 */
data class UndoRecord(
    val id: String,
    val type: CollectionActionType,
    val previousEntry: CollectionEntry?,
    val targetEntryId: String,
    val timestampMs: Long = System.currentTimeMillis()
)
