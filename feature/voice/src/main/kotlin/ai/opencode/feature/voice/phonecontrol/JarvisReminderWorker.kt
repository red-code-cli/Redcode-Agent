package ai.opencode.feature.voice.phonecontrol

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlin.random.Random

/**
 * Background J.A.R.V.I.S. scheduled reminder worker powered by AndroidX WorkManager.
 * Fires even if the live voice session is minimized or ended.
 */
class JarvisReminderWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val title = inputData.getString(KEY_TITLE)?.takeIf { it.isNotBlank() } ?: "J.A.R.V.I.S. Reminder"
        val message = inputData.getString(KEY_MESSAGE)?.takeIf { it.isNotBlank() } ?: return Result.success()

        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        if (nm != null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "J.A.R.V.I.S. Reminders",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "Scheduled voice reminders and autonomous task alerts."
            }
            nm.createNotificationChannel(channel)
        }

        if (ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_popup_reminder)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .build()
            NotificationManagerCompat.from(applicationContext).notify(Random.nextInt(1000, 999999), notification)
        }
        return Result.success()
    }

    companion object {
        const val CHANNEL_ID = "redcode_jarvis_reminders"
        const val KEY_TITLE = "jarvis_reminder_title"
        const val KEY_MESSAGE = "jarvis_reminder_message"
    }
}
