package com.fitcompanion.poc.data

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.fitcompanion.poc.LiveHeartService
import com.fitcompanion.poc.MainActivity
import com.fitcompanion.poc.R

/** The "Finished your workout?" prompt and the "workout saved" note. */
object AutoStop {
    private const val CHANNEL = "auto_stop"
    private const val PROMPT_ID = 4721
    private const val ENDED_ID = 4722
    const val ACTION_KEEP = "com.fitcompanion.poc.AUTO_KEEP"
    const val ACTION_END = "com.fitcompanion.poc.AUTO_END"

    private fun channel(c: Context) = c.getSystemService(NotificationManager::class.java).createNotificationChannel(
        NotificationChannel(CHANNEL, "Workout auto-stop", NotificationManager.IMPORTANCE_HIGH).apply { description = "Asks if you've finished when you stop moving" })

    private fun action(c: Context, a: String, code: Int) = PendingIntent.getBroadcast(c, code, Intent(c, AutoStopReceiver::class.java).setAction(a),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    fun prompt(c: Context) {
        channel(c)
        val open = PendingIntent.getActivity(c, 51, Intent(c, MainActivity::class.java).putExtra("open_live", true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(c, CHANNEL).setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Finished your workout?")
            .setContentText("You haven't moved for 3 minutes. It ends and saves by itself in 2 minutes.")
            .setStyle(NotificationCompat.BigTextStyle().bigText("You haven't moved for 3 minutes. It ends and saves by itself in 2 minutes unless you start moving again."))
            .setPriority(NotificationCompat.PRIORITY_HIGH).setContentIntent(open).setAutoCancel(true)
            .addAction(0, "KEEP GOING", action(c, ACTION_KEEP, 52))
            .addAction(0, "END NOW", action(c, ACTION_END, 53))
            .build()
        runCatching { c.getSystemService(NotificationManager::class.java).notify(PROMPT_ID, n) }
    }

    fun cancelPrompt(c: Context) = runCatching { c.getSystemService(NotificationManager::class.java).cancel(PROMPT_ID) }

    fun notifyEnded(c: Context, text: String) {
        channel(c); cancelPrompt(c)
        val n = NotificationCompat.Builder(c, CHANNEL).setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Workout saved").setContentText(text).setAutoCancel(true).build()
        runCatching { c.getSystemService(NotificationManager::class.java).notify(ENDED_ID, n) }
    }
}

class AutoStopReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, intent: Intent) {
        when (intent.action) {
            AutoStop.ACTION_KEEP -> { LiveHeart.keepGoing(); AutoStop.cancelPrompt(c) }
            AutoStop.ACTION_END -> if (LiveHeart.recording) {
                // End at the moment you stopped moving, not now.
                val s = LiveHeart.stopSession(endAt = LiveHeart.lastMoveAt.takeIf { it > 0 })
                LiveHeartService.stop(c)
                AutoStop.notifyEnded(c, "Saved" + (s?.let { " (%d min%s)".format(it.durationSec / 60, it.distanceMeters?.let { d -> ", %.2f km".format(d / 1000) } ?: "") } ?: ""))
            }
        }
    }
}
