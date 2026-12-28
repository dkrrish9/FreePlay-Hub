package com.example.playverse.reminder

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.playverse.MainActivity
import com.example.playverse.R

/**
 * Receives scheduled play-later alarms and posts a local notification that opens [MainActivity].
 */
class PlayReminderReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != PlayReminderManager.ACTION_PLAY_REMINDER) return

        val gameId = intent.getIntExtra(PlayReminderManager.EXTRA_GAME_ID, -1)
        if (gameId == -1) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val notificationManager = NotificationManagerCompat.from(context)
        if (!notificationManager.areNotificationsEnabled()) return

        ensureNotificationChannel(context)

        val gameTitle = intent.getStringExtra(PlayReminderManager.EXTRA_GAME_TITLE).orEmpty()
        val note = intent.getStringExtra(PlayReminderManager.EXTRA_REMINDER_NOTE).orEmpty()

        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(PlayReminderManager.EXTRA_GAME_ID, gameId)
            putExtra(PlayReminderManager.EXTRA_GAME_TITLE, gameTitle)
            putExtra(PlayReminderManager.EXTRA_REMINDER_NOTE, note)
        }

        val contentIntent = PendingIntent.getActivity(
            context,
            gameId,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (gameTitle.isNotBlank()) "Time to play $gameTitle" else "Play reminder"
        val body = if (note.isNotBlank()) note else "Open FreePlay Hub to jump back in."

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_app_logo)
            .setContentTitle(title)
            .setContentText(body)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .build()

        notificationManager.notify(gameId, notification)
    }

    private fun ensureNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            CHANNEL_NAME,
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = CHANNEL_DESCRIPTION
        }
        manager.createNotificationChannel(channel)
    }

    companion object {
        const val CHANNEL_ID = "play_reminders"
        private const val CHANNEL_NAME = "Play reminders"
        private const val CHANNEL_DESCRIPTION = "Notifications for scheduled play-later game reminders"
    }
}
