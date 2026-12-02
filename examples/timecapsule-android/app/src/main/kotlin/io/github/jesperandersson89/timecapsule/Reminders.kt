package io.github.jesperandersson89.timecapsule

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import io.github.jesperandersson89.timecapsule.data.CapsuleView
import io.github.jesperandersson89.timecapsule.data.Reminders
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * No push service is needed: the opening date is known the moment a capsule arrives, so the phone schedules its own
 * notification for it. Opening the app on or after that date releases this phone's share.
 */
class WorkManagerReminders(private val context: Context) : Reminders {
    override fun schedule(capsule: CapsuleView) {
        val delayMs: Long = Duration.between(Instant.now(), capsule.openAt).toMillis().coerceAtLeast(0)
        val request: OneTimeWorkRequest = OneTimeWorkRequestBuilder<OpenReminderWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setInputData(workDataOf(KEY_TITLE to capsule.title, KEY_AUTHOR to (if (capsule.authorKnown) capsule.author.name else "someone"), KEY_ID to capsule.id))
            .addTag(TAG)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("open-${capsule.id}", ExistingWorkPolicy.KEEP, request)
    }

    override fun cancelAll() {
        WorkManager.getInstance(context).cancelAllWorkByTag(TAG)
    }

    companion object {
        const val TAG: String = "capsule-reminder"
        const val KEY_TITLE: String = "title"
        const val KEY_AUTHOR: String = "author"
        const val KEY_ID: String = "id"
        const val CHANNEL: String = "capsule-opens"
    }
}

class OpenReminderWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val context: Context = applicationContext
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return Result.success()
        }
        val manager: NotificationManager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(WorkManagerReminders.CHANNEL, "Capsules opening", NotificationManager.IMPORTANCE_DEFAULT))
        val open: PendingIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val title: String = inputData.getString(WorkManagerReminders.KEY_TITLE) ?: "A time capsule"
        val author: String = inputData.getString(WorkManagerReminders.KEY_AUTHOR) ?: "a friend"
        val notification = NotificationCompat.Builder(context, WorkManagerReminders.CHANNEL)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle("A capsule from $author opens today")
            .setContentText("\"$title\": open the app to add your share.")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(context).notify((inputData.getString(WorkManagerReminders.KEY_ID) ?: title).hashCode(), notification)
        } catch (_: SecurityException) {
            // Permission revoked between the check and the call.
        }
        return Result.success()
    }
}
