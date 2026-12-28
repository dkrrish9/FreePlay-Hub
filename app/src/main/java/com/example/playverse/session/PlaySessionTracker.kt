package com.example.playverse.session

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import com.example.playverse.data.model.Game
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class PlaySessionRecord(
    val sessionId: String,
    val gameId: Int,
    val gameTitle: String,
    val genre: String,
    val startedAtEpochMs: Long,
    val durationSeconds: Long
)

class PlaySessionTracker private constructor(
    private val context: Context
) {
    private val gson = Gson()
    private val dayFormatter = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val historyFile = File(context.filesDir, HISTORY_FILE_NAME)

    private var activeGame: Game? = null
    private var activeStartedAtMs: Long = 0L
    private var accumulatedMs: Long = 0L
    private var isPaused: Boolean = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                pauseSession()
            }
        }
    }

    fun startSession(game: Game) {
        val nowMs = System.currentTimeMillis()
        activeGame = game
        activeStartedAtMs = nowMs
        accumulatedMs = 0L
        isPaused = false

        context.registerReceiver(screenReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))

        val todayKey = dayFormatter.format(Date(nowMs))
        val playedDays = prefs.getStringSet(KEY_PLAYED_DAYS, mutableSetOf()) ?: mutableSetOf()
        playedDays.add(todayKey)
        prefs.edit().putStringSet(KEY_PLAYED_DAYS, playedDays).apply()
    }

    fun pauseSession() {
        if (activeGame == null || isPaused) return
        accumulatedMs += System.currentTimeMillis() - activeStartedAtMs
        isPaused = true
    }

    fun resumeSession() {
        if (activeGame == null || !isPaused) return
        activeStartedAtMs = System.currentTimeMillis()
        isPaused = false
    }

    fun currentElapsedSeconds(): Long {
        if (activeGame == null) return 0L
        val totalMs = accumulatedMs + (System.currentTimeMillis() - activeStartedAtMs)
        return totalMs / 1_000L
    }

    fun stopSession(): PlaySessionRecord? {
        val game = activeGame ?: return null
        context.unregisterReceiver(screenReceiver)

        val record = PlaySessionRecord(
            sessionId = UUID.randomUUID().toString(),
            gameId = game.id,
            gameTitle = game.title,
            genre = game.genre,
            startedAtEpochMs = activeStartedAtMs,
            durationSeconds = currentElapsedSeconds()
        )

        activeGame = null
        activeStartedAtMs = 0L
        accumulatedMs = 0L
        isPaused = false

        appendRecord(record)
        return record
    }

    fun loadHistory(): List<PlaySessionRecord> {
        if (!historyFile.exists()) return emptyList()
        val json = historyFile.readText()
        if (json.isBlank()) return emptyList()
        val listType = object : TypeToken<List<PlaySessionRecord>>() {}.type
        return gson.fromJson(json, listType) ?: emptyList()
    }

    private fun appendRecord(record: PlaySessionRecord) {
        val updated = loadHistory().toMutableList().apply {
            add(0, record)
        }
        historyFile.writeText(gson.toJson(updated))
    }

    fun computeCurrentStreakDays(nowMs: Long = System.currentTimeMillis()): Int {
        val days = prefs.getStringSet(KEY_PLAYED_DAYS, emptySet()).orEmpty()
        val sorted = days.mapNotNull { dayFormatter.parse(it)?.time }.sortedDescending()
        if (sorted.isEmpty()) return 0
        if (nowMs - sorted.first() > MILLIS_PER_DAY) return 0

        var streak = 1
        for (i in 1 until sorted.size) {
            if (sorted[i - 1] - sorted[i] == MILLIS_PER_DAY) {
                streak++
            } else {
                break
            }
        }
        return streak
    }

    companion object {
        private const val PREFS_NAME = "play_session_prefs"
        private const val KEY_PLAYED_DAYS = "played_days"
        private const val HISTORY_FILE_NAME = "play_sessions.json"
        private const val MILLIS_PER_DAY = 86_400_000L

        @Volatile
        private var instance: PlaySessionTracker? = null

        fun getInstance(context: Context): PlaySessionTracker {
            return instance ?: synchronized(this) {
                instance ?: PlaySessionTracker(context).also { instance = it }
            }
        }
    }
}
