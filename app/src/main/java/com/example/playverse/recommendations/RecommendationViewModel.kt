package com.example.playverse.recommendations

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
    private val engine: RecommendationEngine = RecommendationEngine()
) : ViewModel() {

    private val _uiState = MutableStateFlow(RecommendationUiState())
    val uiState: StateFlow<RecommendationUiState> = _uiState.asStateFlow()

    private val stateMutex = Mutex()
    private var catalog: List<Game> = emptyList()
    private var favorites: List<Game> = emptyList()
    private var feedbackByGameId: Map<Int, GameFeedbackEntry> = emptyMap()
    private var filter: RecommendationFilter = RecommendationFilter()
    private var refreshJob: Job? = null

    init {
        viewModelScope.launch {
            val loaded = try {
                val entries = withContext(Dispatchers.IO) {
                    store.loadAll()
                }
                val map = entries.associateBy { it.gameId }
                stateMutex.withLock {
                    feedbackByGameId = map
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
                _uiState.update { it.copy(errorMessage = e.message) }
                false
            }
            if (loaded) {
                refreshRecommendations()
            }
        }
    }

    fun setCatalog(games: List<Game>, favorites: List<Game> = emptyList()) {
        viewModelScope.launch {
            try {
                stateMutex.withLock {
                    catalog = games
                    this@RecommendationViewModel.favorites = favorites
                }
                refreshRecommendations()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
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
                    _uiState.update { it.copy(filter = nextFilter) }
                }
                refreshRecommendations()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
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
                _uiState.update {
                    it.copy(
                        recommendations = ranked,
                        tasteProfile = profile,
                        filter = filterSnap,
                        feedbackByGameId = feedbackSnap,
                        isLoading = false,
                        errorMessage = null
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        errorMessage = e.message
                    )
                }
            }
        }
    }

    private data class Snapshot(
        val catalog: List<Game>,
        val favorites: List<Game>,
        val feedbackByGameId: Map<Int, GameFeedbackEntry>,
        val filter: RecommendationFilter
    )
}
