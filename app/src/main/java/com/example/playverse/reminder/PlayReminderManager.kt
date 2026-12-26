package com.example.playverse.reminder

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.example.playverse.MainActivity
import java.io.File

/**
 * Represents a locally scheduled "Play later" reminder for a game in the user's library.
 */
data class PlayReminder(
    val gameId: Int,
    val gameTitle: String,
    val triggerAtMs: Long,
    val note: String = "",
    val createdAtMs: Long = System.currentTimeMillis()
)

/**
 * Preset time offsets offered in the reminder picker sheet.
 */
enum class ReminderPreset(val label: String, val offsetMs: Long) {
    IN_ONE_HOUR("In 1 hour", 60L * 60L * 1000L),
    TONIGHT("Tonight (6h)", 6L * 60L * 60L * 1000L),
    TOMORROW("Tomorrow", 24L * 60L * 60L * 1000L),
    NEXT_WEEKEND("Next weekend", 3L * 24L * 60L * 60L * 1000L)
}

/**
 * Manages scheduling, cancelling, and persisting local play-later game reminders.
 */
class PlayReminderManager(
    private val context: Context
) {
    private val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val cacheFile = File(context.filesDir, CACHE_FILE_NAME)

    /**
     * Schedules an alarm-backed notification reminder and writes the latest reminder snapshot
     * to local storage.
     */
    fun schedule(reminder: PlayReminder): Boolean {
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_GAME_ID, reminder.gameId)
            putExtra(EXTRA_GAME_TITLE, reminder.gameTitle)
            putExtra(EXTRA_REMINDER_NOTE, reminder.note)
        }

        val pendingIntent = PendingIntent.getActivity(
            context,
            reminder.gameId,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT
        )

        alarmManager.set(
            AlarmManager.RTC_WAKEUP,
            reminder.triggerAtMs,
            pendingIntent
        )

        val updated = loadAll().filterNot { it.gameId == reminder.gameId } + reminder
        persistReminders(updated)
        return true
    }

    /**
     * Cancels an existing reminder for [gameId] and updates local storage.
     */
    fun cancel(gameId: Int) {
        val launchIntent = Intent(context, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            context,
            gameId,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT
        )
        alarmManager.cancel(pendingIntent)
        pendingIntent.cancel()

        val remaining = loadAll().filterNot { it.gameId == gameId }
        persistReminders(remaining)
    }

    /**
     * Loads all saved reminders from the local cache file, sorted by trigger time.
     */
    fun loadAll(): List<PlayReminder> {
        if (!cacheFile.exists()) return emptyList()
        return cacheFile.readLines()
            .filter { it.isNotBlank() }
            .mapNotNull(::decodeLine)
            .sortedBy { it.triggerAtMs }
    }

    /**
     * Finds reminders that share the same game ID in a given snapshot.
     */
    fun findDuplicateGameReminders(reminders: List<PlayReminder>): List<PlayReminder> {
        return reminders.filter { candidate ->
            reminders.count { other -> other.gameId == candidate.gameId } > 1
        }
    }

    /**
     * Writes the reminder list to both the cache file and SharedPreferences.
     */
    private fun persistReminders(reminders: List<PlayReminder>) {
        val encoded = reminders.joinToString("\n", transform = ::encodeLine)
        cacheFile.writeText(encoded)
        prefs.edit()
            .putString(KEY_LAST_UPDATED_SNAPSHOT, encoded)
            .putInt(KEY_REMINDER_COUNT, reminders.size)
            .commit()
    }

    private fun encodeLine(reminder: PlayReminder): String {
        val safeTitle = reminder.gameTitle.replace("|", " ").replace("\n", " ")
        val safeNote = reminder.note.replace("|", " ").replace("\n", " ")
        return listOf(
            reminder.gameId.toString(),
            safeTitle,
            reminder.triggerAtMs.toString(),
            safeNote,
            reminder.createdAtMs.toString()
        ).joinToString("|")
    }

    private fun decodeLine(line: String): PlayReminder? {
        val parts = line.split("|")
        if (parts.size < 5) return null
        val gameId = parts[0].toIntOrNull() ?: return null
        val triggerAt = parts[2].toLongOrNull() ?: return null
        val createdAt = parts[4].toLongOrNull() ?: return null
        return PlayReminder(
            gameId = gameId,
            gameTitle = parts[1],
            triggerAtMs = triggerAt,
            note = parts[3],
            createdAtMs = createdAt
        )
    }

    companion object {
        private const val PREFS_NAME = "play_reminders_prefs"
        private const val CACHE_FILE_NAME = "play_reminders_cache.txt"
        private const val KEY_LAST_UPDATED_SNAPSHOT = "last_updated_snapshot"
        private const val KEY_REMINDER_COUNT = "reminder_count"

        const val EXTRA_GAME_ID = "extra_reminder_game_id"
        const val EXTRA_GAME_TITLE = "extra_reminder_game_title"
        const val EXTRA_REMINDER_NOTE = "extra_reminder_note"
    }
}
