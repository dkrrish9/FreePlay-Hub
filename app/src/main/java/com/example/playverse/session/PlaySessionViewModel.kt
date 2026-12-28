package com.example.playverse.session

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.playverse.data.model.Game
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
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

    private var tickerJob: Job? = null

    init {
        refreshSummary()
    }

    fun onGameLaunched(game: Game) {
        tracker.startSession(game)
        _uiState.update {
            it.copy(
                activeGameTitle = game.title,
                isPaused = false,
                elapsedSeconds = 0L,
                errorMessage = null
            )
        }
        startTicker()
    }

    fun onPauseClicked() {
        tracker.pauseSession()
        tickerJob?.cancel()
        _uiState.update {
            it.copy(
                isPaused = true,
                elapsedSeconds = tracker.currentElapsedSeconds()
            )
        }
    }

    fun onResumeClicked() {
        tracker.resumeSession()
        _uiState.update { it.copy(isPaused = false) }
        startTicker()
    }

    fun onEndSessionClicked() {
        tickerJob?.cancel()
        tracker.stopSession()
        _uiState.update {
            it.copy(
                activeGameTitle = null,
                isPaused = false,
                elapsedSeconds = 0L
            )
        }
        refreshSummary()
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = viewModelScope.launch {
            while (true) {
                try {
                    delay(1_000L)
                    _uiState.update { state ->
                        state.copy(elapsedSeconds = tracker.currentElapsedSeconds())
                    }
                } catch (e: Exception) {
                    _uiState.update { it.copy(errorMessage = e.message) }
                }
            }
        }
    }

    fun refreshSummary() {
        val history = tracker.loadHistory()
        val streak = tracker.computeCurrentStreakDays()
        val shares = if (history.isEmpty()) {
            emptyList()
        } else {
            val totalSeconds = history.sumOf { it.durationSeconds }
            history.groupBy { it.genre }.map { (genre, items) ->
                val genreSeconds = items.sumOf { it.durationSeconds }
                val percent = ((genreSeconds.toDouble() / totalSeconds.toDouble()) * 100.0).roundToInt()
                GenrePlaytimeShare(
                    genre = genre,
                    totalSeconds = genreSeconds,
                    sharePercent = percent
                )
            }.sortedByDescending { it.totalSeconds }
        }

        _uiState.update {
            it.copy(
                streakDays = streak,
                recentSessions = history.take(10),
                genreShares = shares
            )
        }
    }
}
