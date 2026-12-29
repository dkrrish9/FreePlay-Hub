package com.example.playverse.recommendations

import com.example.playverse.data.model.Game
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecommendationEngineTest {

    private val engine = RecommendationEngine()
    private val fixedNowMs = 1_767_000_000_000L // Dec 2025

    private fun game(
        id: Int,
        title: String,
        genre: String,
        platform: String = "PC (Windows)",
        developer: String = "Studio A",
        releaseDate: String = "2024-06-01"
    ) = Game(
        id = id,
        title = title,
        thumbnail = "",
        shortDescription = "",
        gameUrl = "",
        genre = genre,
        platform = platform,
        publisher = developer,
        developer = developer,
        releaseDate = releaseDate,
        profileUrl = ""
    )

    @Test
    fun buildTasteProfile_normalizesKeysAndWeightsFeedbackAndFavorites() {
        val feedback = listOf(
            GameFeedbackEntry(
                gameId = 1,
                genre = "  Shooter ",
                platform = "PC (Windows), Web Browser",
                developer = "Valve",
                feedback = GameFeedbackType.LIKED,
                updatedAtEpochMs = fixedNowMs
            ),
            GameFeedbackEntry(
                gameId = 2,
                genre = "MMORPG",
                platform = "PC (Windows)",
                developer = "BadStudio",
                feedback = GameFeedbackType.DISLIKED,
                updatedAtEpochMs = fixedNowMs
            ),
            GameFeedbackEntry(
                gameId = 3,
                genre = "Strategy",
                platform = "Web Browser",
                developer = "IgnoreDev",
                feedback = GameFeedbackType.NOT_INTERESTED,
                updatedAtEpochMs = fixedNowMs
            )
        )
        val favorites = listOf(
            game(id = 4, title = "Fav", genre = "SHOOTER", platform = "PC (Windows)", developer = "Valve")
        )

        val profile = engine.buildTasteProfile(feedback, favorites, nowMs = fixedNowMs)

        assertEquals(4, profile.totalSignals)
        assertTrue((profile.genreWeights["shooter"] ?: 0.0) > 1.5)
        assertTrue((profile.genreWeights["mmorpg"] ?: 0.0) < 0.0)
        assertTrue((profile.genreWeights["strategy"] ?: 0.0) < -1.0)
        assertTrue((profile.developerWeights["valve"] ?: 0.0) > 1.5)
        assertTrue((profile.platformWeights["pc (windows)"] ?: 0.0) > 0.0)
        assertTrue((profile.platformWeights["web browser"] ?: 0.0) < 0.0)
    }

    @Test
    fun rankGames_prioritizesLikedGenreAndDeveloper() {
        val profile = engine.buildTasteProfile(
            feedback = listOf(
                GameFeedbackEntry(
                    gameId = 10,
                    genre = "Shooter",
                    platform = "PC (Windows)",
                    developer = "Alpha Dev",
                    feedback = GameFeedbackType.LIKED,
                    updatedAtEpochMs = fixedNowMs
                ),
                GameFeedbackEntry(
                    gameId = 11,
                    genre = "Card Game",
                    platform = "PC (Windows)",
                    developer = "Beta Dev",
                    feedback = GameFeedbackType.DISLIKED,
                    updatedAtEpochMs = fixedNowMs
                )
            ),
            nowMs = fixedNowMs
        )

        val catalog = listOf(
            game(id = 1, title = "Card Clash", genre = "Card Game", developer = "Beta Dev"),
            game(id = 2, title = "Orbit Strike", genre = "Shooter", developer = "Alpha Dev"),
            game(id = 3, title = "Generic Quest", genre = "RPG", developer = "Gamma Dev")
        )

        val ranked = engine.rankGames(catalog, profile, nowMs = fixedNowMs)

        assertEquals(listOf(2, 3, 1), ranked.map { it.game.id })
        assertTrue(ranked.first().reasons.any { it.contains("Shooter") })
    }

    @Test
    fun rankGames_respectsNotInterestedAndExcludeAlreadyRated() {
        val liked = GameFeedbackEntry(
            gameId = 1,
            genre = "Shooter",
            platform = "PC (Windows)",
            developer = "Alpha",
            feedback = GameFeedbackType.LIKED,
            updatedAtEpochMs = fixedNowMs
        )
        val hidden = GameFeedbackEntry(
            gameId = 2,
            genre = "Shooter",
            platform = "PC (Windows)",
            developer = "Alpha",
            feedback = GameFeedbackType.NOT_INTERESTED,
            updatedAtEpochMs = fixedNowMs
        )
        val feedbackMap = mapOf(1 to liked, 2 to hidden)
        val catalog = listOf(
            game(id = 1, title = "One", genre = "Shooter"),
            game(id = 2, title = "Two", genre = "Shooter"),
            game(id = 3, title = "Three", genre = "Shooter")
        )

        val excludeRated = engine.rankGames(
            catalog = catalog,
            profile = engine.buildTasteProfile(feedbackMap.values.toList(), nowMs = fixedNowMs),
            feedbackByGameId = feedbackMap,
            filter = RecommendationFilter(excludeAlreadyRated = true),
            nowMs = fixedNowMs
        )
        assertEquals(listOf(3), excludeRated.map { it.game.id })

        val includeRated = engine.rankGames(
            catalog = catalog,
            profile = engine.buildTasteProfile(feedbackMap.values.toList(), nowMs = fixedNowMs),
            feedbackByGameId = feedbackMap,
            filter = RecommendationFilter(excludeAlreadyRated = false),
            nowMs = fixedNowMs
        )
        assertEquals(listOf(1, 3), includeRated.map { it.game.id })
    }

    @Test
    fun rankGames_appliesPlatformExcludedGenresAndMaxResults() {
        val catalog = listOf(
            game(id = 1, title = "A", genre = "Shooter", platform = "PC (Windows)"),
            game(id = 2, title = "B", genre = "Strategy", platform = "Web Browser"),
            game(id = 3, title = "C", genre = "MMORPG", platform = "PC (Windows), Web Browser"),
            game(id = 4, title = "D", genre = "RPG", platform = "Web Browser")
        )

        val ranked = engine.rankGames(
            catalog = catalog,
            profile = TasteProfile(),
            filter = RecommendationFilter(
                preferredPlatform = "web browser",
                excludedGenres = setOf("strategy"),
                maxResults = 1
            ),
            nowMs = fixedNowMs
        )

        assertEquals(1, ranked.size)
        assertEquals(3, ranked.first().game.id)
    }

    @Test
    fun rankGames_handlesEmptyCatalogMalformedDatesAndTieBreaking() {
        assertTrue(engine.rankGames(emptyList(), TasteProfile(), nowMs = fixedNowMs).isEmpty())

        val catalog = listOf(
            game(id = 20, title = "Zeta", genre = "RPG", releaseDate = "not-a-date"),
            game(id = 10, title = "Alpha", genre = "RPG", releaseDate = ""),
            game(id = 5, title = "Alpha", genre = "RPG", releaseDate = "2099-01-01")
        )

        val ranked = engine.rankGames(catalog, TasteProfile(), nowMs = fixedNowMs)

        assertEquals(listOf(5, 10, 20), ranked.map { it.game.id })
        assertTrue(ranked.all { it.matchPercent in 0..100 })
    }
}
