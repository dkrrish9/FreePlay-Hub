package com.example.playverse.recommendations

import com.example.playverse.data.model.Game

enum class GameFeedbackType {
    LIKED,
    DISLIKED,
    NOT_INTERESTED
}

data class GameFeedbackEntry(
    val gameId: Int,
    val genre: String,
    val platform: String,
    val developer: String,
    val feedback: GameFeedbackType,
    val updatedAtEpochMs: Long
)

data class TasteProfile(
    val genreWeights: Map<String, Double> = emptyMap(),
    val platformWeights: Map<String, Double> = emptyMap(),
    val developerWeights: Map<String, Double> = emptyMap(),
    val totalSignals: Int = 0
)

data class ScoredRecommendation(
    val game: Game,
    val score: Double,
    val matchPercent: Int,
    val reasons: List<String>
)

data class RecommendationFilter(
    val preferredPlatform: String? = null,
    val excludedGenres: Set<String> = emptySet(),
    val excludeAlreadyRated: Boolean = true,
    val maxResults: Int = 20
)
