package com.atomoutput.kollatz

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.atomoutput.kollatz.engine.PlaybackEngine

/**
 * Foreground service that keeps the app alive for MIDI playback
 * when the screen is locked or the app is in the background.
 *
 * Uses foregroundServiceType="mediaPlayback" which keeps the process alive
 * and the CPU awake without a manual PARTIAL_WAKE_LOCK. This avoids
 * Google Play's battery quality enforcement for excessive wake locks
 * (March 2026 policy).
 */
class MidiPlaybackService : Service() {

    companion object {
        // Keeps the old product name on purpose: Android stores the channel on the device,
        // with whatever the user set for it, and a new ID would leave that one orphaned.
        const val CHANNEL_ID = "volkann_midi_playback"
        const val NOTIFICATION_ID = 1
        const val ACTION_STOP = "com.atomoutput.kollatz.STOP_PLAYBACK"
    }

    /**
     * Nothing binds to this service — it is started, and its only inbound command is
     * the notification's Stop intent. It used to expose a binder and an
     * `onStopPlayback` callback, but no one ever bound and so the callback was never
     * assigned: notification Stop fell through to cancelling two coroutine jobs and
     * left the transport half-stopped. Stop now goes through
     * [PlaybackEngine.requestStop], the same protocol the in-app button uses.
     */
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            // The full stop protocol when an owner is registered; job cancellation as a
            // fallback when playback work outlived it. Either way this is the same
            // command the in-app transport runs, so both produce one state transition.
            PlaybackEngine.requestStop()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = buildNotification()
        startForeground(NOTIFICATION_ID, notification)
        return START_STICKY
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "MIDI Playback",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps MIDI sequencer running in background"
            setShowBadge(false)
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingOpen = PendingIntent.getActivity(
            this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, MidiPlaybackService::class.java).apply {
            action = ACTION_STOP
        }
        val pendingStop = PendingIntent.getService(
            this, 1, stopIntent, PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("MIDI sequencer active")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(pendingOpen)
            .addAction(R.drawable.ic_notification_stop, "Stop", pendingStop)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    override fun onDestroy() {
        super.onDestroy()
    }
}
