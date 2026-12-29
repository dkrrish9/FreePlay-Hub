package com.example.playverse.recommendations

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.playverse.data.model.Game
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class RecommendationUiState(
    val recommendations: List<ScoredRecommendation> = emptyList(),
    val tasteProfile: TasteProfile = TasteProfile(),
    val filter: RecommendationFilter = RecommendationFilter(),
    val feedbackByGameId: Map<Int, GameFeedbackEntry> = emptyMap(),
    val isLoading: Boolean = false,
    val errorMessage: String? = null
)

class RecommendationViewModel(
    private val store: RecommendationStore,
    private val engine: RecommendationEngine = RecommendationEngine(),
    private val savedStateHandle: SavedStateHandle = SavedStateHandle()
) : ViewModel() {

    private var filter: RecommendationFilter = restoreFilter(savedStateHandle)
    private val _uiState = MutableStateFlow(RecommendationUiState(filter = filter))
    val uiState: StateFlow<RecommendationUiState> = _uiState.asStateFlow()

    private val stateMutex = Mutex()
    private var catalog: List<Game> = emptyList()
    private var favorites: List<Game> = emptyList()
    private var feedbackByGameId: Map<Int, GameFeedbackEntry> = emptyMap()
    private var refreshJob: Job? = null
    @Volatile
    private var lastRefreshError: String? = null

    init {
        viewModelScope.launch {
            val loaded = try {
                stateMutex.withLock {
                    val entries = withContext(Dispatchers.IO) {
                        store.loadAll()
                    }
                    val map = entries.associateBy { it.gameId }
                    feedbackByGameId = map
                    lastRefreshError = null
                    _uiState.update {
                        it.copy(
                            feedbackByGameId = map,
                            errorMessage = null
                        )
                    }
                }
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastRefreshError = null
                _uiState.update { it.copy(errorMessage = e.message) }
                false
            }
            if (loaded) {
                refreshRecommendations()
            }
        }
    }

    fun setCatalog(games: List<Game>, favorites: List<Game> = emptyList()) {
        val catalogCopy = games.toList()
        val favoritesCopy = favorites.toList()
        viewModelScope.launch {
            try {
                stateMutex.withLock {
                    catalog = catalogCopy
                    this@RecommendationViewModel.favorites = favoritesCopy
                }
                refreshRecommendations()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastRefreshError = null
                _uiState.update { it.copy(errorMessage = e.message) }
            }
        }
    }

    fun recordFeedback(game: Game, feedback: GameFeedbackType) {
        viewModelScope.launch {
            val updated = try {
                stateMutex.withLock {
                    val entry = GameFeedbackEntry(
                        gameId = game.id,
                        genre = game.genre,
                        platform = game.platform,
                        developer = game.developer,
                        feedback = feedback,
                        updatedAtEpochMs = System.currentTimeMillis()
                    )
                    val entries = withContext(Dispatchers.IO) {
                        store.upsertFeedback(entry)
                    }
                    val map = entries.associateBy { it.gameId }
                    feedbackByGameId = map
                    lastRefreshError = null
                    _uiState.update {
                        it.copy(
                            feedbackByGameId = map,
                            errorMessage = null
                        )
                    }
                    true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastRefreshError = null
                _uiState.update { it.copy(errorMessage = e.message) }
                false
            }
            if (updated) {
                refreshRecommendations()
            }
        }
    }

    fun undoFeedback(gameId: Int) {
        viewModelScope.launch {
            val updated = try {
                stateMutex.withLock {
                    val entries = withContext(Dispatchers.IO) {
                        store.removeFeedback(gameId)
                    }
                    val map = entries.associateBy { it.gameId }
                    feedbackByGameId = map
                    lastRefreshError = null
                    _uiState.update {
                        it.copy(
                            feedbackByGameId = map,
                            errorMessage = null
                        )
                    }
                    true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastRefreshError = null
                _uiState.update { it.copy(errorMessage = e.message) }
                false
            }
            if (updated) {
                refreshRecommendations()
            }
        }
    }

    fun updateFilter(transform: (RecommendationFilter) -> RecommendationFilter) {
        viewModelScope.launch {
            try {
                stateMutex.withLock {
                    val nextFilter = transform(filter)
                    filter = nextFilter
                    persistFilter(nextFilter)
                    _uiState.update { it.copy(filter = nextFilter) }
                }
                refreshRecommendations()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastRefreshError = null
                _uiState.update { it.copy(errorMessage = e.message) }
            }
        }
    }

    fun resetPreferences() {
        viewModelScope.launch {
            val cleared = try {
                stateMutex.withLock {
                    withContext(Dispatchers.IO) {
                        store.clearAll()
                    }
                    feedbackByGameId = emptyMap()
                    lastRefreshError = null
                    _uiState.update {
                        it.copy(
                            feedbackByGameId = emptyMap(),
                            errorMessage = null
                        )
                    }
                    true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastRefreshError = null
                _uiState.update { it.copy(errorMessage = e.message) }
                false
            }
            if (cleared) {
                refreshRecommendations()
            }
        }
    }

    fun refreshRecommendations() {
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true) }
            try {
                val (catalogSnap, favoritesSnap, feedbackSnap, filterSnap) = stateMutex.withLock {
                    Snapshot(
                        catalog = catalog,
                        favorites = favorites,
                        feedbackByGameId = feedbackByGameId,
                        filter = filter
                    )
                }
                val (profile, ranked) = withContext(Dispatchers.Default) {
                    val builtProfile = engine.buildTasteProfile(
                        feedback = feedbackSnap.values.toList(),
                        favoriteGames = favoritesSnap
                    )
                    val scored = engine.rankGames(
                        catalog = catalogSnap,
                        profile = builtProfile,
                        feedbackByGameId = feedbackSnap,
                        filter = filterSnap
                    )
                    builtProfile to scored
                }
                val previousRefreshError = lastRefreshError
                lastRefreshError = null
                _uiState.update {
                    val nextError = if (
                        previousRefreshError != null && it.errorMessage == previousRefreshError
                    ) {
                        null
                    } else {
                        it.errorMessage
                    }
                    it.copy(
                        recommendations = ranked,
                        tasteProfile = profile,
                        filter = filterSnap,
                        feedbackByGameId = feedbackSnap,
                        isLoading = false,
                        errorMessage = nextError
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastRefreshError = e.message
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        errorMessage = e.message
                    )
                }
            }
        }
    }

    private fun restoreFilter(handle: SavedStateHandle): RecommendationFilter {
        val defaults = RecommendationFilter()
        val preferredPlatform = handle.get<String>(KEY_PREFERRED_PLATFORM)
        val excludedGenres = handle.get<ArrayList<String>>(KEY_EXCLUDED_GENRES)?.toSet()
            ?: defaults.excludedGenres
        val excludeAlreadyRated = handle.get<Boolean>(KEY_EXCLUDE_ALREADY_RATED)
            ?: defaults.excludeAlreadyRated
        val maxResults = handle.get<Int>(KEY_MAX_RESULTS) ?: defaults.maxResults
        return RecommendationFilter(
            preferredPlatform = preferredPlatform,
            excludedGenres = excludedGenres,
            excludeAlreadyRated = excludeAlreadyRated,
            maxResults = maxResults
        )
    }

    private fun persistFilter(nextFilter: RecommendationFilter) {
        savedStateHandle[KEY_PREFERRED_PLATFORM] = nextFilter.preferredPlatform
        savedStateHandle[KEY_EXCLUDED_GENRES] = ArrayList(nextFilter.excludedGenres)
        savedStateHandle[KEY_EXCLUDE_ALREADY_RATED] = nextFilter.excludeAlreadyRated
        savedStateHandle[KEY_MAX_RESULTS] = nextFilter.maxResults
    }

    private data class Snapshot(
        val catalog: List<Game>,
        val favorites: List<Game>,
        val feedbackByGameId: Map<Int, GameFeedbackEntry>,
        val filter: RecommendationFilter
    )

    companion object {
        private const val KEY_PREFERRED_PLATFORM = "rec_filter_preferred_platform"
        private const val KEY_EXCLUDED_GENRES = "rec_filter_excluded_genres"
        private const val KEY_EXCLUDE_ALREADY_RATED = "rec_filter_exclude_already_rated"
        private const val KEY_MAX_RESULTS = "rec_filter_max_results"
    }
}
