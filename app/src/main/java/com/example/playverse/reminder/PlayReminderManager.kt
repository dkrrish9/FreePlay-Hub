package com.example.playverse.reminder

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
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
class PlayReminderManager(context: Context) {
    private val appContext = context.applicationContext
    private val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val cacheFile = File(appContext.filesDir, CACHE_FILE_NAME)
    private val storageLock = Any()

    /**
     * Schedules an alarm-backed broadcast reminder and writes the latest reminder snapshot
     * to local storage.
     */
    fun schedule(reminder: PlayReminder): Boolean {
        val receiverIntent = buildReminderIntent(
            gameId = reminder.gameId,
            gameTitle = reminder.gameTitle,
            note = reminder.note
        )

        val pendingIntent = PendingIntent.getBroadcast(
            appContext,
            reminder.gameId,
            receiverIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        synchronized(storageLock) {
            alarmManager.set(
                AlarmManager.RTC_WAKEUP,
                reminder.triggerAtMs,
                pendingIntent
            )

            val updated = loadAllLocked().filterNot { it.gameId == reminder.gameId } + reminder
            persistReminders(updated)
        }
        return true
    }

    /**
     * Cancels an existing reminder for [gameId] and updates local storage.
     */
    fun cancel(gameId: Int) {
        synchronized(storageLock) {
            val pendingIntent = PendingIntent.getBroadcast(
                appContext,
                gameId,
                buildReminderIntent(gameId),
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            if (pendingIntent != null) {
                alarmManager.cancel(pendingIntent)
                pendingIntent.cancel()
            }

            val remaining = loadAllLocked().filterNot { it.gameId == gameId }
            persistReminders(remaining)
        }
    }

    /**
     * Loads all saved reminders from the local cache file, sorted by trigger time.
     */
    fun loadAll(): List<PlayReminder> {
        synchronized(storageLock) {
            return loadAllLocked()
        }
    }

    /**
     * Finds reminders that share the same game ID in a given snapshot.
     */
    fun findDuplicateGameReminders(reminders: List<PlayReminder>): List<PlayReminder> {
        val counts = reminders.groupingBy { it.gameId }.eachCount()
        return reminders.filter { counts.getValue(it.gameId) > 1 }
    }

    private fun buildReminderIntent(
        gameId: Int,
        gameTitle: String? = null,
        note: String? = null
    ): Intent {
        return Intent(appContext, PlayReminderReceiver::class.java).apply {
            action = ACTION_PLAY_REMINDER
            putExtra(EXTRA_GAME_ID, gameId)
            gameTitle?.let { putExtra(EXTRA_GAME_TITLE, it) }
            note?.let { putExtra(EXTRA_REMINDER_NOTE, it) }
        }
    }

    private fun loadAllLocked(): List<PlayReminder> {
        if (!cacheFile.exists()) return emptyList()
        return cacheFile.readLines()
            .filter { it.isNotBlank() }
            .mapNotNull(::decodeLine)
            .sortedBy { it.triggerAtMs }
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
            .apply()
    }

    private fun sanitizeField(value: String): String {
        return value
            .replace("|", " ")
            .replace("\r", " ")
            .replace("\n", " ")
    }

    private fun encodeLine(reminder: PlayReminder): String {
        val safeTitle = sanitizeField(reminder.gameTitle)
        val safeNote = sanitizeField(reminder.note)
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

        const val ACTION_PLAY_REMINDER = "com.example.playverse.action.PLAY_REMINDER"
        const val EXTRA_GAME_ID = "extra_reminder_game_id"
        const val EXTRA_GAME_TITLE = "extra_reminder_game_title"
        const val EXTRA_REMINDER_NOTE = "extra_reminder_note"
    }
}
