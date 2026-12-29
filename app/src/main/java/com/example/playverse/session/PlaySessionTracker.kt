package com.example.playverse.session

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.example.playverse.data.model.Game
import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.google.gson.reflect.TypeToken
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

data class PlaySessionRecord(
    val sessionId: String,
    val gameId: Int,
    val gameTitle: String,
    val genre: String,
    val startedAtEpochMs: Long,
    val durationSeconds: Long
)

data class ActiveSessionSnapshot(
    val gameTitle: String,
    val isPaused: Boolean,
    val elapsedSeconds: Long
)

private data class ActiveSession(
    val gameId: Int,
    val gameTitle: String,
    val genre: String
)

class PlaySessionTracker private constructor(
    context: Context
) {
    private val appContext: Context = context.applicationContext
    private val gson = Gson()
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val historyFile = File(appContext.filesDir, HISTORY_FILE_NAME)

    private val lifecycleLock = Any()
    private val stateLock = Any()
    private val historyLock = Any()
    private val prefsLock = Any()

    private var activeSession: ActiveSession? = null
    private var sessionStartedAtEpochMs: Long = 0L
    private var activeSpanStartRealtimeMs: Long = 0L
    private var accumulatedMs: Long = 0L
    private var isPaused: Boolean = false
    private var isReceiverRegistered: Boolean = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                pauseSession()
            }
        }
    }

    init {
        synchronized(stateLock) {
            restoreActiveSessionLocked()
        }
    }

    fun startSession(game: Game): PlaySessionRecord? = synchronized(lifecycleLock) {
        val nowMs = System.currentTimeMillis()
        val nowRealtimeMs = SystemClock.elapsedRealtime()
        val previousRecord = synchronized(stateLock) {
            snapshotActiveSessionRecordLocked(nowRealtimeMs)
        }
        if (previousRecord != null) {
            appendRecord(previousRecord)
        }

        synchronized(stateLock) {
            activeSession = ActiveSession(
                gameId = game.id,
                gameTitle = game.title,
                genre = game.genre
            )
            sessionStartedAtEpochMs = nowMs
            activeSpanStartRealtimeMs = nowRealtimeMs
            accumulatedMs = 0L
            isPaused = false
            registerScreenReceiverLocked()
            persistActiveSessionLocked()
        }

        recordPlayedDay(nowMs)
        previousRecord
    }

    fun pauseSession() {
        synchronized(stateLock) {
            if (activeSession == null || isPaused) return
            accumulatedMs += (SystemClock.elapsedRealtime() - activeSpanStartRealtimeMs)
                .coerceAtLeast(0L)
            activeSpanStartRealtimeMs = 0L
            isPaused = true
            persistActiveSessionLocked()
        }
    }

    fun resumeSession() {
        synchronized(stateLock) {
            if (activeSession == null || !isPaused) return
            activeSpanStartRealtimeMs = SystemClock.elapsedRealtime()
            isPaused = false
            persistActiveSessionLocked()
        }
    }

    fun currentElapsedSeconds(): Long = synchronized(stateLock) {
        currentElapsedMsLocked() / 1_000L
    }

    fun activeSessionSnapshot(): ActiveSessionSnapshot? = synchronized(stateLock) {
        val session = activeSession ?: return@synchronized null
        ActiveSessionSnapshot(
            gameTitle = session.gameTitle,
            isPaused = isPaused,
            elapsedSeconds = currentElapsedMsLocked() / 1_000L
        )
    }

    fun stopSession(): PlaySessionRecord? = synchronized(lifecycleLock) {
        val nowRealtimeMs = SystemClock.elapsedRealtime()
        val record = synchronized(stateLock) {
            snapshotActiveSessionRecordLocked(nowRealtimeMs)
        } ?: return null

        appendRecord(record)

        synchronized(stateLock) {
            finishActiveSessionLocked()
        }
        record
    }

    fun loadHistory(): List<PlaySessionRecord> = synchronized(historyLock) {
        try {
            readHistoryLocked()
        } catch (_: JsonParseException) {
            emptyList()
        } catch (_: IOException) {
            emptyList()
        }
    }

    private fun readHistoryLocked(): List<PlaySessionRecord> {
        if (!historyFile.exists()) return emptyList()
        val json = historyFile.readText()
        if (json.isBlank()) return emptyList()
        val listType = object : TypeToken<List<PlaySessionRecord>>() {}.type
        return gson.fromJson<List<PlaySessionRecord>>(json, listType) ?: emptyList()
    }

    private fun appendRecord(record: PlaySessionRecord) {
        synchronized(historyLock) {
            val updated = readHistoryLocked().toMutableList().apply {
                add(0, record)
            }
            writeHistoryAtomicallyLocked(updated)
        }
    }

    private fun writeHistoryAtomicallyLocked(records: List<PlaySessionRecord>) {
        val parent = historyFile.parentFile ?: appContext.filesDir
        if (!parent.exists()) {
            parent.mkdirs()
        }
        val tempFile = File(parent, "$HISTORY_FILE_NAME.tmp")
        try {
            tempFile.writeText(gson.toJson(records))
            if (!tempFile.renameTo(historyFile)) {
                throw IOException("Failed to atomically replace $HISTORY_FILE_NAME")
            }
        } catch (e: IOException) {
            tempFile.delete()
            throw e
        }
    }

    fun computeCurrentStreakDays(nowMs: Long = System.currentTimeMillis()): Int {
        val days = synchronized(prefsLock) {
            prefs.getStringSet(KEY_PLAYED_DAYS, emptySet()).orEmpty().toSet()
        }
        if (days.isEmpty()) return 0

        val todayKey = formatDayKey(nowMs)
        val utcParser = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
            isLenient = false
        }
        val todayDay = utcParser.parse(todayKey)?.time?.div(MILLIS_PER_DAY) ?: return 0
        val sortedDays = days.mapNotNull { key ->
            try {
                utcParser.parse(key)?.time?.div(MILLIS_PER_DAY)
            } catch (_: Exception) {
                null
            }
        }.filter { it <= todayDay }.distinct().sortedDescending()
        if (sortedDays.isEmpty() || todayDay - sortedDays.first() > 1L) return 0

        var streak = 1
        for (i in 1 until sortedDays.size) {
            if (sortedDays[i - 1] - sortedDays[i] == 1L) {
                streak++
            } else {
                break
            }
        }
        return streak
    }

    private fun currentElapsedMsLocked(
        nowRealtimeMs: Long = SystemClock.elapsedRealtime()
    ): Long {
        if (activeSession == null) return 0L
        val currentSpanMs = if (isPaused) {
            0L
        } else {
            (nowRealtimeMs - activeSpanStartRealtimeMs).coerceAtLeast(0L)
        }
        return (accumulatedMs + currentSpanMs).coerceAtLeast(0L)
    }

    private fun snapshotActiveSessionRecordLocked(nowRealtimeMs: Long): PlaySessionRecord? {
        val session = activeSession ?: return null
        return PlaySessionRecord(
            sessionId = UUID.randomUUID().toString(),
            gameId = session.gameId,
            gameTitle = session.gameTitle,
            genre = session.genre,
            startedAtEpochMs = sessionStartedAtEpochMs,
            durationSeconds = currentElapsedMsLocked(nowRealtimeMs) / 1_000L
        )
    }

    private fun finishActiveSessionLocked() {
        unregisterScreenReceiverLocked()
        activeSession = null
        sessionStartedAtEpochMs = 0L
        activeSpanStartRealtimeMs = 0L
        accumulatedMs = 0L
        isPaused = false
        clearActiveSessionLocked()
    }

    private fun registerScreenReceiverLocked() {
        if (isReceiverRegistered) return
        ContextCompat.registerReceiver(
            appContext,
            screenReceiver,
            IntentFilter(Intent.ACTION_SCREEN_OFF),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        isReceiverRegistered = true
    }

    private fun unregisterScreenReceiverLocked() {
        if (!isReceiverRegistered) return
        try {
            appContext.unregisterReceiver(screenReceiver)
        } catch (_: IllegalArgumentException) {
            // Receiver was already unregistered.
        } finally {
            isReceiverRegistered = false
        }
    }

    private fun recordPlayedDay(nowMs: Long) {
        val todayKey = formatDayKey(nowMs)
        synchronized(prefsLock) {
            val playedDays = prefs.getStringSet(KEY_PLAYED_DAYS, emptySet())
                .orEmpty()
                .toMutableSet()
            if (playedDays.add(todayKey)) {
                prefs.edit().putStringSet(KEY_PLAYED_DAYS, playedDays).apply()
            }
        }
    }

    private fun formatDayKey(epochMs: Long): String {
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(epochMs))
    }

    private fun persistActiveSessionLocked() {
        val session = activeSession ?: return
        val bootCount = currentBootCount() ?: BOOT_COUNT_UNAVAILABLE
        synchronized(prefsLock) {
            prefs.edit()
                .putInt(KEY_ACTIVE_GAME_ID, session.gameId)
                .putString(KEY_ACTIVE_GAME_TITLE, session.gameTitle)
                .putString(KEY_ACTIVE_GAME_GENRE, session.genre)
                .putLong(KEY_SESSION_STARTED_AT_MS, sessionStartedAtEpochMs)
                .putLong(KEY_SPAN_START_REALTIME_MS, activeSpanStartRealtimeMs)
                .putLong(KEY_ACCUMULATED_MS, accumulatedMs)
                .putBoolean(KEY_IS_PAUSED, isPaused)
                .putInt(KEY_BOOT_COUNT, bootCount)
                .apply()
        }
    }

    private fun clearActiveSessionLocked() {
        synchronized(prefsLock) {
            prefs.edit()
                .remove(KEY_ACTIVE_GAME_ID)
                .remove(KEY_ACTIVE_GAME_TITLE)
                .remove(KEY_ACTIVE_GAME_GENRE)
                .remove(KEY_SESSION_STARTED_AT_MS)
                .remove(KEY_SPAN_START_REALTIME_MS)
                .remove(KEY_ACCUMULATED_MS)
                .remove(KEY_IS_PAUSED)
                .remove(KEY_BOOT_COUNT)
                .apply()
        }
    }

    private fun currentBootCount(): Int? {
        return try {
            Settings.Global.getInt(appContext.contentResolver, Settings.Global.BOOT_COUNT)
        } catch (_: Settings.SettingNotFoundException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    private fun restoreActiveSessionLocked() {
        synchronized(prefsLock) {
            if (!prefs.contains(KEY_ACTIVE_GAME_ID)) return
            val gameId = prefs.getInt(KEY_ACTIVE_GAME_ID, -1)
            val gameTitle = prefs.getString(KEY_ACTIVE_GAME_TITLE, null)
            val genre = prefs.getString(KEY_ACTIVE_GAME_GENRE, null)
            if (gameTitle == null || genre == null) {
                clearActiveSessionLocked()
                return
            }

            activeSession = ActiveSession(
                gameId = gameId,
                gameTitle = gameTitle,
                genre = genre
            )
            sessionStartedAtEpochMs = prefs.getLong(
                KEY_SESSION_STARTED_AT_MS,
                System.currentTimeMillis()
            )
            accumulatedMs = prefs.getLong(KEY_ACCUMULATED_MS, 0L).coerceAtLeast(0L)
            val savedIsPaused = prefs.getBoolean(KEY_IS_PAUSED, false)
            val savedSpanStartRealtimeMs = prefs.getLong(KEY_SPAN_START_REALTIME_MS, -1L)
            val savedBootCount = prefs.getInt(KEY_BOOT_COUNT, BOOT_COUNT_UNAVAILABLE)
            val nowBootCount = currentBootCount()
            val nowRealtimeMs = SystemClock.elapsedRealtime()
            val isSameBoot = if (savedBootCount != BOOT_COUNT_UNAVAILABLE && nowBootCount != null) {
                savedBootCount == nowBootCount && savedSpanStartRealtimeMs in 0..nowRealtimeMs
            } else {
                savedSpanStartRealtimeMs in 0..nowRealtimeMs
            }

            if (savedIsPaused) {
                activeSpanStartRealtimeMs = 0L
                isPaused = true
            } else if (isSameBoot) {
                activeSpanStartRealtimeMs = savedSpanStartRealtimeMs
                isPaused = false
                registerScreenReceiverLocked()
            } else {
                // Device rebooted since the session started; preserve accumulated time and pause.
                activeSpanStartRealtimeMs = 0L
                isPaused = true
                persistActiveSessionLocked()
            }
        }
    }

    companion object {
        private const val PREFS_NAME = "play_session_prefs"
        private const val KEY_PLAYED_DAYS = "played_days"
        private const val KEY_ACTIVE_GAME_ID = "active_game_id"
        private const val KEY_ACTIVE_GAME_TITLE = "active_game_title"
        private const val KEY_ACTIVE_GAME_GENRE = "active_game_genre"
        private const val KEY_SESSION_STARTED_AT_MS = "active_session_started_at_ms"
        private const val KEY_SPAN_START_REALTIME_MS = "active_span_start_realtime_ms"
        private const val KEY_ACCUMULATED_MS = "active_accumulated_ms"
        private const val KEY_IS_PAUSED = "active_is_paused"
        private const val KEY_BOOT_COUNT = "active_boot_count"
        private const val BOOT_COUNT_UNAVAILABLE = -1
        private const val HISTORY_FILE_NAME = "play_sessions.json"
        private const val MILLIS_PER_DAY = 86_400_000L

        @Volatile
        private var instance: PlaySessionTracker? = null

        fun getInstance(context: Context): PlaySessionTracker {
            return instance ?: synchronized(this) {
                instance ?: PlaySessionTracker(context.applicationContext).also { instance = it }
            }
        }
    }
}
