package com.example.playverse.reminder

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Immutable UI state rendered by the play-later reminder sheet.
 */
data class ReminderUiState(
    val selectedGameId: Int? = null,
    val selectedGameTitle: String = "",
    val selectedPreset: ReminderPreset = ReminderPreset.TONIGHT,
    val draftNote: String = "",
    val upcomingReminders: List<PlayReminder> = emptyList(),
    val duplicateCount: Int = 0,
    val isSaving: Boolean = false,
    val confirmationMessage: String? = null,
    val errorMessage: String? = null
)

/**
 * Coordinates UI state, draft note editing, scheduling, and cancellation for game reminders.
 */
class PlayReminderViewModel(
    private val reminderManager: PlayReminderManager,
    private val savedStateHandle: SavedStateHandle = SavedStateHandle()
) : ViewModel() {

    private var activeGameId: Int?
        get() = savedStateHandle[KEY_GAME_ID]
        set(value) {
            savedStateHandle[KEY_GAME_ID] = value
        }

    private var activeGameTitle: String
        get() = savedStateHandle[KEY_GAME_TITLE] ?: ""
        set(value) {
            savedStateHandle[KEY_GAME_TITLE] = value
        }

    private var draftNote: String
        get() = savedStateHandle[KEY_DRAFT_NOTE] ?: ""
        set(value) {
            savedStateHandle[KEY_DRAFT_NOTE] = value
        }

    private val initialPreset: ReminderPreset = savedStateHandle.get<String>(KEY_SELECTED_PRESET)
        ?.let { name -> ReminderPreset.entries.firstOrNull { it.name == name } }
        ?: ReminderPreset.TONIGHT

    private val _uiState = MutableStateFlow(
        ReminderUiState(
            selectedGameId = activeGameId,
            selectedGameTitle = activeGameTitle,
            selectedPreset = initialPreset,
            draftNote = draftNote
        )
    )
    val uiState: StateFlow<ReminderUiState> = _uiState.asStateFlow()

    private var loadJob: Job? = null
    private var saveJob: Job? = null

    /**
     * Initializes the reminder sheet for the selected game and loads upcoming reminders.
     */
    fun openForGame(gameId: Int, gameTitle: String) {
        if (activeGameId != gameId) {
            draftNote = ""
        }
        activeGameId = gameId
        activeGameTitle = gameTitle

        _uiState.update {
            it.copy(
                selectedGameId = gameId,
                selectedGameTitle = gameTitle,
                draftNote = draftNote,
                confirmationMessage = null,
                errorMessage = null
            )
        }

        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            try {
                val (existing, duplicates) = withContext(Dispatchers.IO) {
                    val all = reminderManager.loadAll()
                    all to reminderManager.findDuplicateGameReminders(all)
                }
                _uiState.update {
                    it.copy(
                        upcomingReminders = existing,
                        duplicateCount = duplicates.size
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        errorMessage = e.message ?: "Could not load reminders"
                    )
                }
            }
        }
    }

    /**
     * Updates the selected preset delay for the upcoming reminder.
     */
    fun selectPreset(preset: ReminderPreset) {
        savedStateHandle[KEY_SELECTED_PRESET] = preset.name
        _uiState.update {
            it.copy(
                selectedPreset = preset,
                errorMessage = null
            )
        }
    }

    /**
     * Updates the user's draft reminder note.
     */
    fun updateDraftNote(note: String) {
        draftNote = note.take(MAX_NOTE_LENGTH)
        _uiState.update { it.copy(draftNote = draftNote) }
    }

    /**
     * Schedules a reminder for the active game using the selected preset and draft note.
     */
    fun scheduleReminder() {
        val gameId = activeGameId ?: return
        val gameTitle = activeGameTitle
        val preset = _uiState.value.selectedPreset
        val noteToSave = draftNote.trim()

        saveJob?.cancel()
        _uiState.update {
            it.copy(
                isSaving = true,
                confirmationMessage = null,
                errorMessage = null
            )
        }

        saveJob = viewModelScope.launch {
            try {
                // Brief debounce before committing rapid preset/note taps
                delay(SAVE_DEBOUNCE_MS)
                val reminder = PlayReminder(
                    gameId = gameId,
                    gameTitle = gameTitle,
                    triggerAtMs = System.currentTimeMillis() + preset.offsetMs,
                    note = noteToSave
                )
                val (refreshed, duplicates) = withContext(Dispatchers.IO) {
                    reminderManager.schedule(reminder)
                    val all = reminderManager.loadAll()
                    all to reminderManager.findDuplicateGameReminders(all)
                }
                val shouldClearDraft = activeGameId == gameId && draftNote.trim() == noteToSave
                if (shouldClearDraft) {
                    draftNote = ""
                }
                _uiState.update {
                    it.copy(
                        draftNote = if (shouldClearDraft) "" else it.draftNote,
                        upcomingReminders = refreshed,
                        duplicateCount = duplicates.size,
                        isSaving = false,
                        confirmationMessage = "Reminder set for $gameTitle (${preset.label})"
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isSaving = false,
                        errorMessage = e.message ?: "Could not schedule reminder"
                    )
                }
            }
        }
    }

    /**
     * Cancels a scheduled reminder and refreshes the list.
     */
    fun cancelReminder(gameId: Int) {
        viewModelScope.launch {
            try {
                val (refreshed, duplicates) = withContext(Dispatchers.IO) {
                    reminderManager.cancel(gameId)
                    val all = reminderManager.loadAll()
                    all to reminderManager.findDuplicateGameReminders(all)
                }
                _uiState.update {
                    it.copy(
                        upcomingReminders = refreshed,
                        duplicateCount = duplicates.size,
                        confirmationMessage = "Reminder cancelled",
                        errorMessage = null
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        errorMessage = e.message ?: "Could not cancel reminder"
                    )
                }
            }
        }
    }

    /**
     * Clears transient status banners.
     */
    fun clearMessages() {
        _uiState.update {
            it.copy(
                confirmationMessage = null,
                errorMessage = null
            )
        }
    }

    companion object {
        private const val SAVE_DEBOUNCE_MS = 200L
        private const val MAX_NOTE_LENGTH = 160

        private const val KEY_GAME_ID = "reminder_active_game_id"
        private const val KEY_GAME_TITLE = "reminder_active_game_title"
        private const val KEY_DRAFT_NOTE = "reminder_draft_note"
        private const val KEY_SELECTED_PRESET = "reminder_selected_preset"
    }
}
