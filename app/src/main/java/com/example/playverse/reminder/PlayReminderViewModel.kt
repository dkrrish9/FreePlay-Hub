package com.example.playverse.reminder

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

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
    private val reminderManager: PlayReminderManager
) : ViewModel() {

    private val _uiState = MutableStateFlow(ReminderUiState())
    val uiState: StateFlow<ReminderUiState> = _uiState.asStateFlow()

    private var activeGameId: Int? = null
    private var activeGameTitle: String = ""
    private var draftNote: String = ""

    /**
     * Initializes the reminder sheet for the selected game and loads upcoming reminders.
     */
    fun openForGame(gameId: Int, gameTitle: String) {
        activeGameId = gameId
        activeGameTitle = gameTitle
        val existing = reminderManager.loadAll()
        val duplicates = reminderManager.findDuplicateGameReminders(existing)
        _uiState.value = _uiState.value.copy(
            selectedGameId = gameId,
            selectedGameTitle = gameTitle,
            draftNote = draftNote,
            upcomingReminders = existing,
            duplicateCount = duplicates.size,
            confirmationMessage = null,
            errorMessage = null
        )
    }

    /**
     * Updates the selected preset delay for the upcoming reminder.
     */
    fun selectPreset(preset: ReminderPreset) {
        _uiState.value = _uiState.value.copy(
            selectedPreset = preset,
            errorMessage = null
        )
    }

    /**
     * Updates the user's draft reminder note.
     */
    fun updateDraftNote(note: String) {
        draftNote = note.take(MAX_NOTE_LENGTH)
        _uiState.value = _uiState.value.copy(draftNote = draftNote)
    }

    /**
     * Schedules a reminder for the active game using the selected preset and draft note.
     */
    fun scheduleReminder() {
        val gameId = activeGameId ?: return
        val gameTitle = activeGameTitle
        val preset = _uiState.value.selectedPreset
        val noteToSave = draftNote.trim()

        _uiState.value = _uiState.value.copy(
            isSaving = true,
            confirmationMessage = null,
            errorMessage = null
        )

        viewModelScope.launch {
            try {
                // Brief debounce before committing rapid preset/note taps
                delay(SAVE_DEBOUNCE_MS)
                val reminder = PlayReminder(
                    gameId = gameId,
                    gameTitle = gameTitle,
                    triggerAtMs = System.currentTimeMillis() + preset.offsetMs,
                    note = noteToSave
                )
                reminderManager.schedule(reminder)
                val refreshed = reminderManager.loadAll()
                val duplicates = reminderManager.findDuplicateGameReminders(refreshed)
                draftNote = ""
                _uiState.value = _uiState.value.copy(
                    draftNote = "",
                    upcomingReminders = refreshed,
                    duplicateCount = duplicates.size,
                    isSaving = false,
                    confirmationMessage = "Reminder set for $gameTitle (${preset.label})"
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isSaving = false,
                    errorMessage = e.message ?: "Could not schedule reminder"
                )
            }
        }
    }

    /**
     * Cancels a scheduled reminder and refreshes the list.
     */
    fun cancelReminder(gameId: Int) {
        viewModelScope.launch {
            try {
                reminderManager.cancel(gameId)
                val refreshed = reminderManager.loadAll()
                val duplicates = reminderManager.findDuplicateGameReminders(refreshed)
                _uiState.value = _uiState.value.copy(
                    upcomingReminders = refreshed,
                    duplicateCount = duplicates.size,
                    confirmationMessage = "Reminder cancelled"
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    errorMessage = e.message ?: "Could not cancel reminder"
                )
            }
        }
    }

    /**
     * Clears transient status banners.
     */
    fun clearMessages() {
        _uiState.value = _uiState.value.copy(
            confirmationMessage = null,
            errorMessage = null
        )
    }

    companion object {
        private const val SAVE_DEBOUNCE_MS = 200L
        private const val MAX_NOTE_LENGTH = 160
    }
}
