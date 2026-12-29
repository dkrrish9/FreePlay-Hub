package com.example.playverse.recommendations

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.google.gson.reflect.TypeToken
import java.io.File
import java.io.IOException

class RecommendationStore private constructor(
    context: Context
) {
    private val appContext: Context = context.applicationContext
    private val gson = Gson()
    private val feedbackFile = File(appContext.filesDir, FEEDBACK_FILE_NAME)
    private val fileLock = Any()

    fun loadAll(): List<GameFeedbackEntry> = synchronized(fileLock) {
        try {
            readEntriesLocked()
        } catch (_: JsonParseException) {
            emptyList()
        } catch (_: IOException) {
            emptyList()
        }
    }

    fun upsertFeedback(entry: GameFeedbackEntry): List<GameFeedbackEntry> = synchronized(fileLock) {
        val updated = readEntriesOrEmptyLocked()
            .filterNot { it.gameId == entry.gameId }
            .toMutableList()
            .apply {
                add(0, entry)
            }
        writeEntriesAtomicallyLocked(updated)
        updated.toList()
    }

    fun removeFeedback(gameId: Int): List<GameFeedbackEntry> = synchronized(fileLock) {
        val updated = readEntriesOrEmptyLocked().filterNot { it.gameId == gameId }
        writeEntriesAtomicallyLocked(updated)
        updated
    }

    fun clearAll() {
        synchronized(fileLock) {
            writeEntriesAtomicallyLocked(emptyList())
        }
    }

    private fun readEntriesOrEmptyLocked(): List<GameFeedbackEntry> {
        return try {
            readEntriesLocked()
        } catch (_: JsonParseException) {
            backupCorruptFileLocked()
            emptyList()
        }
    }

    private fun backupCorruptFileLocked() {
        if (!feedbackFile.exists()) return
        val parent = feedbackFile.parentFile ?: appContext.filesDir
        val backupFile = File(parent, "$FEEDBACK_FILE_NAME.corrupt")
        if (backupFile.exists()) {
            backupFile.delete()
        }
        feedbackFile.renameTo(backupFile)
    }

    private fun readEntriesLocked(): List<GameFeedbackEntry> {
        if (!feedbackFile.exists()) return emptyList()
        val json = feedbackFile.readText()
        if (json.isBlank()) return emptyList()
        val listType = object : TypeToken<List<GameFeedbackEntry>>() {}.type
        return gson.fromJson<List<GameFeedbackEntry>>(json, listType) ?: emptyList()
    }

    private fun writeEntriesAtomicallyLocked(entries: List<GameFeedbackEntry>) {
        val parent = feedbackFile.parentFile ?: appContext.filesDir
        if (!parent.exists()) {
            parent.mkdirs()
        }
        val tempFile = File(parent, "$FEEDBACK_FILE_NAME.tmp")
        try {
            tempFile.writeText(gson.toJson(entries))
            if (!tempFile.renameTo(feedbackFile)) {
                throw IOException("Failed to atomically replace $FEEDBACK_FILE_NAME")
            }
        } catch (e: IOException) {
            tempFile.delete()
            throw e
        }
    }

    companion object {
        private const val FEEDBACK_FILE_NAME = "game_feedback.json"

        @Volatile
        private var instance: RecommendationStore? = null

        fun getInstance(context: Context): RecommendationStore {
            return instance ?: synchronized(this) {
                instance ?: RecommendationStore(context.applicationContext).also { instance = it }
            }
        }
    }
}
