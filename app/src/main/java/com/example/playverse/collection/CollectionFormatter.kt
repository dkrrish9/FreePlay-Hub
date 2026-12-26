package com.example.playverse.collection

import java.util.Locale

/**
 * Handles CSV/JSON serialization, tag normalization, search matching, and
 * statistics aggregation for offline game collections.
 */
class CollectionFormatter {

    /**
     * Serializes collection entries into RFC-4180 style CSV text.
     */
    fun exportToCsv(entries: List<CollectionEntry>): String {
        val builder = StringBuilder()
        builder.appendLine(CSV_HEADER)
        for (entry in entries) {
            if (entry.deleted) continue
            val row = listOf(
                escapeCsv(entry.entryId),
                entry.gameId.toString(),
                escapeCsv(entry.title),
                escapeCsv(entry.genre),
                escapeCsv(entry.platform),
                entry.releaseDate,
                entry.rating?.toString().orEmpty(),
                entry.playtimeMinutes.toString(),
                entry.completed.toString(),
                escapeCsv(normalizeTags(entry.tags).joinToString(";")),
                escapeCsv(entry.notes)
            )
            builder.appendLine(row.joinToString(","))
        }
        return builder.toString()
    }

    /**
     * Parses CSV text produced by [exportToCsv] into [CollectionEntry] items.
     */
    fun importFromCsv(collectionId: String, csvContent: String): List<CollectionEntry> {
        val rows = parseCsvRows(csvContent)
        if (rows.isEmpty()) return emptyList()

        val hasHeader = rows.first().firstOrNull()?.trim() == "entry_id" &&
            rows.first().getOrNull(1)?.trim() == "game_id"
        val dataRows = if (hasHeader) rows.drop(1) else rows
        val parsed = mutableListOf<CollectionEntry>()
        for (cols in dataRows) {
            if (cols.size < 11) continue
            val gameId = cols[1].trim().toIntOrNull() ?: continue
            val tags = cols[9]
                .split(";")
                .filter { it.isNotBlank() }
            parsed.add(
                CollectionEntry(
                    entryId = cols[0],
                    collectionId = collectionId,
                    gameId = gameId,
                    title = cols[2],
                    genre = cols[3],
                    platform = cols[4],
                    releaseDate = cols[5].trim(),
                    rating = cols[6].trim().toIntOrNull(),
                    playtimeMinutes = cols[7].trim().toIntOrNull() ?: 0,
                    completed = cols[8].trim().equals("true", ignoreCase = true),
                    tags = normalizeTags(tags),
                    notes = cols[10],
                    syncStatus = SyncStatus.PENDING_UPLOAD
                )
            )
        }
        return parsed
    }

    private fun parseCsvRows(content: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        val fields = mutableListOf<String>()
        val current = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < content.length) {
            val ch = content[i]
            when {
                ch == '"' -> {
                    if (inQuotes && i + 1 < content.length && content[i + 1] == '"') {
                        current.append('"')
                        i++
                    } else {
                        inQuotes = !inQuotes
                    }
                }
                ch == ',' && !inQuotes -> {
                    fields.add(current.toString())
                    current.clear()
                }
                (ch == '\n' || ch == '\r') && !inQuotes -> {
                    if (ch == '\r' && i + 1 < content.length && content[i + 1] == '\n') i++
                    fields.add(current.toString())
                    current.clear()
                    if (fields.any { it.isNotEmpty() }) {
                        rows.add(fields.toList())
                    }
                    fields.clear()
                }
                else -> current.append(ch)
            }
            i++
        }
        if (current.isNotEmpty() || fields.isNotEmpty()) {
            fields.add(current.toString())
            if (fields.any { it.isNotEmpty() }) {
                rows.add(fields.toList())
            }
        }
        return rows
    }

    /**
     * Returns entries whose normalized titles appear more than once in the collection.
     */
    fun findDuplicateTitles(entries: List<CollectionEntry>): List<CollectionEntry> {
        val active = entries.filterNot { it.deleted }
        val counts = active.groupingBy { it.title.trim().lowercase(Locale.ROOT) }.eachCount()
        return active.filter { (counts[it.title.trim().lowercase(Locale.ROOT)] ?: 0) > 1 }
    }

    /**
     * Builds a compact text summary of all tags and how many entries reference each tag.
     */
    fun buildTagSummary(entries: List<CollectionEntry>): String {
        val counts = LinkedHashMap<String, Int>()
        for (entry in entries) {
            if (entry.deleted) continue
            for (tag in normalizeTags(entry.tags)) {
                counts[tag] = (counts[tag] ?: 0) + 1
            }
        }
        return counts.entries.joinToString(", ") { "${it.key}:${it.value}" }
    }

    /**
     * Serializes entries into a compact JSON array without external dependencies.
     */
    fun exportToJson(collection: GameCollection, entries: List<CollectionEntry>): String {
        val sb = StringBuilder()
        sb.append("{\n")
        sb.append("  \"id\": \"").append(escapeJson(collection.id)).append("\",\n")
        sb.append("  \"name\": \"").append(escapeJson(collection.name)).append("\",\n")
        sb.append("  \"version\": ").append(collection.version).append(",\n")
        sb.append("  \"entries\": [\n")
        val active = entries.filterNot { it.deleted }
        active.forEachIndexed { idx, entry ->
            sb.append("    {\n")
            sb.append("      \"entryId\": \"").append(escapeJson(entry.entryId)).append("\",\n")
            sb.append("      \"gameId\": ").append(entry.gameId).append(",\n")
            sb.append("      \"title\": \"").append(escapeJson(entry.title)).append("\",\n")
            sb.append("      \"genre\": \"").append(escapeJson(entry.genre)).append("\",\n")
            sb.append("      \"platform\": \"").append(escapeJson(entry.platform)).append("\",\n")
            sb.append("      \"rating\": ").append(entry.rating?.toString() ?: "null").append(",\n")
            sb.append("      \"playtimeMinutes\": ").append(entry.playtimeMinutes).append(",\n")
            sb.append("      \"completed\": ").append(entry.completed).append(",\n")
            sb.append("      \"tags\": [")
                .append(normalizeTags(entry.tags).joinToString(", ") { "\"${escapeJson(it)}\"" })
                .append("],\n")
            sb.append("      \"notes\": \"").append(escapeJson(entry.notes)).append("\"\n")
            sb.append("    }")
            if (idx < active.lastIndex) sb.append(",")
            sb.append("\n")
        }
        sb.append("  ]\n")
        sb.append("}\n")
        return sb.toString()
    }

    /**
     * Normalizes tag labels: trims whitespace, collapses internal spaces, lowercases,
     * strips invalid symbols, and preserves first-seen order without duplicates.
     */
    fun normalizeTags(rawTags: List<String>): List<String> {
        val seen = LinkedHashSet<String>()
        for (raw in rawTags) {
            val cleaned = raw.trim()
                .lowercase(Locale.ROOT)
                .replace(MULTI_SPACE_REGEX, "-")
                .replace(INVALID_TAG_CHARS_REGEX, "")
                .take(MAX_TAG_LENGTH)
            if (cleaned.isNotEmpty()) {
                seen.add(cleaned)
            }
        }
        return seen.toList().take(MAX_TAGS_PER_ENTRY)
    }

    /**
     * Checks whether [entry] matches the provided search query across title, genre,
     * platform, tags, and user notes.
     */
    fun matchesQuery(entry: CollectionEntry, rawQuery: String): Boolean {
        val query = rawQuery.trim()
        if (query.isEmpty()) return true
        val pattern = Regex(Regex.escape(query), RegexOption.IGNORE_CASE)
        if (pattern.containsMatchIn(entry.title)) return true
        if (pattern.containsMatchIn(entry.genre)) return true
        if (pattern.containsMatchIn(entry.platform)) return true
        if (pattern.containsMatchIn(entry.notes)) return true
        return entry.tags.any { pattern.containsMatchIn(it) }
    }

    /**
     * Filters and sorts entries according to [filter].
     */
    fun filterAndSort(entries: List<CollectionEntry>, filter: CollectionFilter): List<CollectionEntry> {
        val normalizedRequiredTags = normalizeTags(filter.requiredTags.toList()).toSet()
        val filtered = entries.filter { entry ->
            if (!filter.includeDeleted && entry.deleted) return@filter false
            if (!filter.genre.isNullOrBlank() && !entry.genre.equals(filter.genre, ignoreCase = true)) {
                return@filter false
            }
            if (!filter.platform.isNullOrBlank() && !entry.platform.contains(filter.platform, ignoreCase = true)) {
                return@filter false
            }
            if (filter.onlyCompleted && !entry.completed) return@filter false
            if (filter.minRating != null) {
                val score = entry.rating ?: return@filter false
                if (score < filter.minRating) return@filter false
            }
            if (normalizedRequiredTags.isNotEmpty()) {
                val entryTags = normalizeTags(entry.tags).toSet()
                if (!entryTags.containsAll(normalizedRequiredTags)) return@filter false
            }
            matchesQuery(entry, filter.query)
        }

        return when (filter.sortOrder) {
            SortOrder.ADDED_DESC -> filtered.sortedByDescending { it.addedAtMs }
            SortOrder.ADDED_ASC -> filtered.sortedBy { it.addedAtMs }
            SortOrder.TITLE_ASC -> filtered.sortedBy { it.title.lowercase(Locale.ROOT) }
            SortOrder.TITLE_DESC -> filtered.sortedByDescending { it.title.lowercase(Locale.ROOT) }
            SortOrder.PLAYTIME_DESC -> filtered.sortedByDescending { it.playtimeMinutes }
            SortOrder.RATING_DESC -> filtered.sortedWith(
                compareByDescending<CollectionEntry> { it.rating ?: -1 }
                    .thenBy { it.title.lowercase(Locale.ROOT) }
            )
            SortOrder.RELEASE_DATE_DESC -> filtered.sortedByDescending { it.releaseDate }
        }
    }

    /**
     * Computes display statistics for non-deleted entries in a collection.
     */
    fun computeStats(entries: List<CollectionEntry>): CollectionStats {
        val active = entries.filterNot { it.deleted }
        val completedCount = active.count { it.completed }
        val ratedEntries = active.filter { it.rating != null }
        val ratedGamesCount = ratedEntries.size
        val totalPlaytimeMinutes = active.sumOf { it.playtimeMinutes }
        val avgPlaytimePerRated = if (ratedGamesCount > 0) {
            totalPlaytimeMinutes / ratedGamesCount
        } else {
            0
        }
        val avgRating = if (ratedGamesCount > 0) {
            ratedEntries.sumOf { it.rating ?: 0 }.toDouble() / ratedGamesCount
        } else {
            0.0
        }

        val genreCounts = mutableMapOf<String, Int>()
        val platformCounts = mutableMapOf<String, Int>()
        for (entry in active) {
            val g = entry.genre.ifBlank { "Unknown" }
            genreCounts[g] = (genreCounts[g] ?: 0) + 1
            val p = entry.platform.ifBlank { "Unknown" }
            platformCounts[p] = (platformCounts[p] ?: 0) + 1
        }
        val topGenres = genreCounts.entries
            .sortedByDescending { it.value }
            .take(5)
            .map { it.key to it.value }

        return CollectionStats(
            totalGames = active.size,
            completedGames = completedCount,
            ratedGames = ratedGamesCount,
            totalPlaytimeMinutes = totalPlaytimeMinutes,
            averagePlaytimePerRatedGame = avgPlaytimePerRated,
            averageRating = avgRating,
            topGenres = topGenres,
            platformBreakdown = platformCounts
        )
    }

    private fun escapeCsv(value: String): String {
        val needsQuotes = value.contains(',') || value.contains('"') || value.contains('\n') || value.contains('\r')
        return if (needsQuotes) {
            "\"${value.replace("\"", "\"\"")}\""
        } else {
            value
        }
    }

    private fun escapeJson(value: String): String = buildString(value.length + 8) {
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
    }

    companion object {
        private const val CSV_HEADER =
            "entry_id,game_id,title,genre,platform,release_date,rating,playtime_minutes,completed,tags,notes"
        private const val MAX_TAG_LENGTH = 28
        private const val MAX_TAGS_PER_ENTRY = 12
        private val MULTI_SPACE_REGEX = Regex("\\s+")
        private val INVALID_TAG_CHARS_REGEX = Regex("[^a-z0-9\\-]")
    }
}
