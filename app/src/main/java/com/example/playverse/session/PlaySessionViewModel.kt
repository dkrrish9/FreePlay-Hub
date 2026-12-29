package com.example.playverse.session

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.playverse.data.model.Game
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

data class GenrePlaytimeShare(
    val genre: String,
    val totalSeconds: Long,
    val sharePercent: Int
)

data class SessionUiState(
    val activeGameTitle: String? = null,
    val isPaused: Boolean = false,
    val elapsedSeconds: Long = 0L,
    val streakDays: Int = 0,
    val recentSessions: List<PlaySessionRecord> = emptyList(),
    val genreShares: List<GenrePlaytimeShare> = emptyList(),
    val errorMessage: String? = null
)

class PlaySessionViewModel(
    private val tracker: PlaySessionTracker
) : ViewModel() {

    private val _uiState = MutableStateFlow(SessionUiState())
    val uiState: StateFlow<SessionUiState> = _uiState.asStateFlow()

    private val sessionMutex = Mutex()
    private var tickerJob: Job? = null
    private var refreshJob: Job? = null

    init {
        viewModelScope.launch {
            try {
                sessionMutex.withLock {
                    val snapshot = tracker.activeSessionSnapshot()
                    if (snapshot != null) {
                        _uiState.update {
                            it.copy(
                                activeGameTitle = snapshot.gameTitle,
                                isPaused = snapshot.isPaused,
                                elapsedSeconds = snapshot.elapsedSeconds
                            )
                        }
                        if (!snapshot.isPaused) {
                            startTicker()
                        }
                    }
                }
                refreshSummary()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(errorMessage = e.message) }
            }
        }
    }

    fun onGameLaunched(game: Game) {
        tickerJob?.cancel()
        viewModelScope.launch {
            val launched = try {
                sessionMutex.withLock {
                    tickerJob?.cancel()
                    try {
                        withContext(Dispatchers.IO) {
                            tracker.startSession(game)
                        }
                        _uiState.update {
                            it.copy(
                                activeGameTitle = game.title,
                                isPaused = false,
                                elapsedSeconds = tracker.currentElapsedSeconds(),
                                errorMessage = null
                            )
                        }
                        startTicker()
                        true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val snapshot = tracker.activeSessionSnapshot()
                        _uiState.update {
                            it.copy(
                                activeGameTitle = snapshot?.gameTitle,
                                isPaused = snapshot?.isPaused ?: false,
                                elapsedSeconds = snapshot?.elapsedSeconds ?: 0L,
                                errorMessage = e.message
                            )
                        }
                        if (snapshot != null && !snapshot.isPaused) {
                            startTicker()
                        }
                        false
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(errorMessage = e.message) }
                false
            }
            if (launched) {
                refreshSummary()
            }
        }
    }

    fun onPauseClicked() {
        tickerJob?.cancel()
        viewModelScope.launch {
            sessionMutex.withLock {
                tickerJob?.cancel()
                val snapshot = tracker.activeSessionSnapshot()
                if (snapshot == null) {
                    _uiState.update {
                        it.copy(
                            activeGameTitle = null,
                            isPaused = false,
                            elapsedSeconds = 0L
                        )
                    }
                    return@withLock
                }
                tracker.pauseSession()
                _uiState.update {
                    it.copy(
                        activeGameTitle = snapshot.gameTitle,
                        isPaused = true,
                        elapsedSeconds = tracker.currentElapsedSeconds()
                    )
                }
            }
        }
    }

    fun onResumeClicked() {
        viewModelScope.launch {
            sessionMutex.withLock {
                val snapshot = tracker.activeSessionSnapshot()
                if (snapshot == null) {
                    _uiState.update {
                        it.copy(
                            activeGameTitle = null,
                            isPaused = false,
                            elapsedSeconds = 0L
                        )
                    }
                    return@withLock
                }
                tracker.resumeSession()
                _uiState.update {
                    it.copy(
                        activeGameTitle = snapshot.gameTitle,
                        isPaused = false,
                        elapsedSeconds = tracker.currentElapsedSeconds()
                    )
                }
                startTicker()
            }
        }
    }

    fun onEndSessionClicked() {
        tickerJob?.cancel()
        viewModelScope.launch {
            val stopped = try {
                sessionMutex.withLock {
                    tickerJob?.cancel()
                    try {
                        withContext(Dispatchers.IO) {
                            tracker.stopSession()
                        }
                        val snapshot = tracker.activeSessionSnapshot()
                        _uiState.update {
                            it.copy(
                                activeGameTitle = snapshot?.gameTitle,
                                isPaused = snapshot?.isPaused ?: false,
                                elapsedSeconds = snapshot?.elapsedSeconds ?: 0L,
                                errorMessage = null
                            )
                        }
                        true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val snapshot = tracker.activeSessionSnapshot()
                        _uiState.update {
                            it.copy(
                                activeGameTitle = snapshot?.gameTitle,
                                isPaused = snapshot?.isPaused ?: false,
                                elapsedSeconds = snapshot?.elapsedSeconds ?: 0L,
                                errorMessage = e.message
                            )
                        }
                        if (snapshot != null && !snapshot.isPaused) {
                            startTicker()
                        }
                        false
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(errorMessage = e.message) }
                false
            }
            if (stopped) {
                refreshSummary()
            }
        }
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = viewModelScope.launch {
            while (isActive) {
                try {
                    delay(1_000L)
                    val snapshot = tracker.activeSessionSnapshot()
                    if (snapshot == null) {
                        _uiState.update {
                            it.copy(
                                activeGameTitle = null,
                                isPaused = false,
                                elapsedSeconds = 0L
                            )
                        }
                        break
                    }
                    _uiState.update { state ->
                        state.copy(
                            activeGameTitle = snapshot.gameTitle,
                            isPaused = snapshot.isPaused,
                            elapsedSeconds = snapshot.elapsedSeconds
                        )
                    }
                    if (snapshot.isPaused) {
                        break
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _uiState.update { it.copy(errorMessage = e.message) }
                }
            }
        }
    }

    fun refreshSummary() {
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            try {
                refreshSummaryInternal()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(errorMessage = e.message) }
            }
        }
    }

    private suspend fun refreshSummaryInternal() {
        val (history, streak, shares) = withContext(Dispatchers.IO) {
            val loadedHistory = tracker.loadHistory()
            val currentStreak = tracker.computeCurrentStreakDays()
            Triple(loadedHistory, currentStreak, computeGenreShares(loadedHistory))
        }

        _uiState.update {
            it.copy(
                streakDays = streak,
                recentSessions = history.take(10),
                genreShares = shares
            )
        }
    }

    private fun computeGenreShares(history: List<PlaySessionRecord>): List<GenrePlaytimeShare> {
        val totalSeconds = history.sumOf { it.durationSeconds }
        if (totalSeconds <= 0L) return emptyList()
        return history.groupBy { it.genre }.map { (genre, items) ->
            val genreSeconds = items.sumOf { it.durationSeconds }
            val percent = ((genreSeconds.toDouble() / totalSeconds.toDouble()) * 100.0)
                .roundToInt()
            GenrePlaytimeShare(
                genre = genre,
                totalSeconds = genreSeconds,
                sharePercent = percent
            )
        }.sortedByDescending { it.totalSeconds }
    }
}
