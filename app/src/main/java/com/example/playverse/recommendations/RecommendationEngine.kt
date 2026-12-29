package com.example.playverse.recommendations

import com.example.playverse.data.model.Game
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.math.exp
import kotlin.math.roundToInt

class RecommendationEngine {

    fun buildTasteProfile(
        feedback: List<GameFeedbackEntry>,
        favoriteGames: List<Game> = emptyList(),
        nowMs: Long = System.currentTimeMillis()
    ): TasteProfile {
        val genreWeights = mutableMapOf<String, Double>()
        val platformWeights = mutableMapOf<String, Double>()
        val developerWeights = mutableMapOf<String, Double>()
        var totalSignals = 0

        for (entry in feedback) {
            val baseWeight = when (entry.feedback) {
                GameFeedbackType.LIKED -> WEIGHT_LIKED
                GameFeedbackType.DISLIKED -> WEIGHT_DISLIKED
                GameFeedbackType.NOT_INTERESTED -> WEIGHT_NOT_INTERESTED
            }
            val ageDays = ((nowMs - entry.updatedAtEpochMs).coerceAtLeast(0L)) / MILLIS_PER_DAY
            val decay = 0.5 + 0.5 * exp(-ageDays / DECAY_HALF_SCALE_DAYS)
            val weight = baseWeight * decay

            addWeight(genreWeights, entry.genre, weight)
            for (platform in parsePlatforms(entry.platform)) {
                addWeight(platformWeights, platform, weight)
            }
            addWeight(developerWeights, entry.developer, weight)
            totalSignals++
        }

        for (game in favoriteGames) {
            addWeight(genreWeights, game.genre, WEIGHT_FAVORITE)
            for (platform in parsePlatforms(game.platform)) {
                addWeight(platformWeights, platform, WEIGHT_FAVORITE)
            }
            addWeight(developerWeights, game.developer, WEIGHT_FAVORITE)
            totalSignals++
        }

        return TasteProfile(
            genreWeights = genreWeights.toMap(),
            platformWeights = platformWeights.toMap(),
            developerWeights = developerWeights.toMap(),
            totalSignals = totalSignals
        )
    }

    fun rankGames(
        catalog: List<Game>,
        profile: TasteProfile,
        feedbackByGameId: Map<Int, GameFeedbackEntry> = emptyMap(),
        filter: RecommendationFilter = RecommendationFilter(),
        nowMs: Long = System.currentTimeMillis()
    ): List<ScoredRecommendation> {
        if (filter.maxResults <= 0 || catalog.isEmpty()) return emptyList()

        val normalizedPreferredPlatform = filter.preferredPlatform
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.lowercase(Locale.US)
        val normalizedExcludedGenres = filter.excludedGenres
            .map { normalizeKey(it) }
            .filter { it.isNotEmpty() }
            .toSet()
        val dateParser = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
            isLenient = false
        }

        return catalog
            .asSequence()
            .filter { game ->
                val existingFeedback = feedbackByGameId[game.id]?.feedback
                if (existingFeedback == GameFeedbackType.NOT_INTERESTED) {
                    return@filter false
                }
                if (filter.excludeAlreadyRated && existingFeedback != null) {
                    return@filter false
                }
                if (normalizedPreferredPlatform != null &&
                    !game.platform.lowercase(Locale.US).contains(normalizedPreferredPlatform)
                ) {
                    return@filter false
                }
                val normalizedGenre = normalizeKey(game.genre)
                if (normalizedGenre.isNotEmpty() && normalizedGenre in normalizedExcludedGenres) {
                    return@filter false
                }
                true
            }
            .map { game -> scoreGame(game, profile, nowMs, dateParser) }
            .sortedWith(
                compareByDescending<ScoredRecommendation> { it.score }
                    .thenBy { it.game.title.lowercase(Locale.US) }
                    .thenBy { it.game.id }
            )
            .take(filter.maxResults)
            .toList()
    }

    private fun scoreGame(
        game: Game,
        profile: TasteProfile,
        nowMs: Long,
        dateParser: SimpleDateFormat
    ): ScoredRecommendation {
        val genreKey = normalizeKey(game.genre)
        val developerKey = normalizeKey(game.developer)
        val platformKeys = parsePlatforms(game.platform)

        val genreAffinity = if (genreKey.isNotEmpty()) {
            profile.genreWeights[genreKey] ?: 0.0
        } else {
            0.0
        }
        val developerAffinity = if (developerKey.isNotEmpty()) {
            profile.developerWeights[developerKey] ?: 0.0
        } else {
            0.0
        }
        val platformAffinity = platformKeys
            .mapNotNull { profile.platformWeights[it] }
            .maxOrNull() ?: 0.0

        val recencyBonus = computeRecencyBonus(game.releaseDate, nowMs, dateParser)

        val rawScore = (genreAffinity * FACTOR_GENRE) +
            (platformAffinity * FACTOR_PLATFORM) +
            (developerAffinity * FACTOR_DEVELOPER) +
            (recencyBonus * FACTOR_RECENCY)
        val safeScore = if (rawScore.isFinite()) rawScore else 0.0

        val matchPercent = if (profile.totalSignals <= 0) {
            (50.0 + recencyBonus * 30.0).roundToInt().coerceIn(0, 100)
        } else {
            val mapped = 50.0 + safeScore * 25.0
            if (mapped.isFinite()) mapped.roundToInt().coerceIn(0, 100) else 50
        }

        val reasons = buildList {
            if (genreAffinity > 0.0 && game.genre.isNotBlank()) {
                add("Matches your interest in ${game.genre.trim()}")
            }
            if (developerAffinity > 0.0 && game.developer.isNotBlank()) {
                add("From developer ${game.developer.trim()}")
            }
            if (platformAffinity > 0.0 && game.platform.isNotBlank()) {
                add("Available on ${game.platform.trim()}")
            }
            if (recencyBonus >= 0.5) {
                add("Recent release")
            }
        }.take(MAX_REASONS)

        return ScoredRecommendation(
            game = game,
            score = safeScore,
            matchPercent = matchPercent,
            reasons = reasons
        )
    }

    private fun computeRecencyBonus(
        releaseDate: String,
        nowMs: Long,
        dateParser: SimpleDateFormat
    ): Double {
        val trimmed = releaseDate.trim()
        if (trimmed.isEmpty()) return 0.0
        val parsedMs = try {
            dateParser.parse(trimmed)?.time ?: return 0.0
        } catch (_: Exception) {
            return 0.0
        }
        val ageMs = nowMs - parsedMs
        if (ageMs < 0L) return 0.0
        val ageDays = ageMs / MILLIS_PER_DAY
        return (1.0 - (ageDays / RECENCY_WINDOW_DAYS)).coerceIn(0.0, 1.0)
    }

    private fun addWeight(target: MutableMap<String, Double>, rawKey: String, delta: Double) {
        val key = normalizeKey(rawKey)
        if (key.isEmpty()) return
        target[key] = (target[key] ?: 0.0) + delta
    }

    private fun parsePlatforms(rawPlatform: String): List<String> {
        return rawPlatform
            .split(',')
            .map { normalizeKey(it) }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    private fun normalizeKey(raw: String): String = raw.trim().lowercase(Locale.US)

    companion object {
        private const val WEIGHT_LIKED = 1.0
        private const val WEIGHT_DISLIKED = -0.8
        private const val WEIGHT_NOT_INTERESTED = -1.2
        private const val WEIGHT_FAVORITE = 0.75

        private const val FACTOR_GENRE = 0.50
        private const val FACTOR_PLATFORM = 0.20
        private const val FACTOR_DEVELOPER = 0.20
        private const val FACTOR_RECENCY = 0.10

        private const val MILLIS_PER_DAY = 86_400_000.0
        private const val DECAY_HALF_SCALE_DAYS = 60.0
        private const val RECENCY_WINDOW_DAYS = 365.0 * 3.0
        private const val MAX_REASONS = 3
    }
}
