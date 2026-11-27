package dev.hermeskotlin.android.solum

import android.Manifest
import android.annotation.SuppressLint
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
import dev.hermeskotlin.android.R
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Faithful Android port of Solum's `AlarmReceiver`.
 *
 * Fires at a scheduled reminder's trigger timestamp even when the app process has been killed:
 * posts a high-importance notification on [CHANNEL_ID] using strings baked into the alarm intent,
 * then removes the one-shot item from `alarm-schedule.json` off the Main Thread via [goAsync] so
 * `fd.sync()` never blocks the UI thread and subsequent reboots never re-arm fired alarms.
 */
class TwinAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TwinAlarmScheduler.ACTION_FIRE) return

        val id = intent.getLongExtra(TwinAlarmScheduler.EXTRA_ID, -1L)
        val eventStartMs = intent.getLongExtra(TwinAlarmScheduler.EXTRA_EVENT_START_MS, 0L)
        val title = intent.getStringExtra(TwinAlarmScheduler.EXTRA_TITLE)
            ?.takeIf { it.isNotBlank() } ?: DEFAULT_TITLE
        val body = intent.getStringExtra(TwinAlarmScheduler.EXTRA_BODY).orEmpty()

        val appContext = context.applicationContext
        val pendingResult = goAsync()
        bgExecutor.execute {
            try {
                deliverAndMarkFired(appContext, id, eventStartMs, title, body)
            } finally {
                pendingResult?.finish()
            }
        }
    }

    private fun deliverAndMarkFired(
        context: Context,
        id: Long,
        eventStartMs: Long,
        title: String,
        body: String,
    ) {
        ensureChannel(context)

        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
        val contentPi = launch?.let {
            PendingIntent.getActivity(
                context,
                (id and 0x7fff_ffffL).toInt(),
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(body)
            .apply {
                if (body.isNotBlank()) setStyle(NotificationCompat.BigTextStyle().bigText(body))
                contentPi?.let(::setContentIntent)
            }
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()

        postIfPermitted(context, (id and 0x7fff_ffffL).toInt(), notification)

        // One-shot cleanup: record fired eventStartMs and remove alarm so neither reboot nor syncAlarms re-arms it.
        if (id >= 0L) {
            TwinAlarmScheduler.markFiredAndRemove(context, id, eventStartMs)
        }
    }

    @SuppressLint("MissingPermission") // Checked explicitly on API 33+ and caught on SecurityException.
    private fun postIfPermitted(context: Context, notificationId: Int, notification: android.app.Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        try {
            NotificationManagerCompat.from(context).notify(notificationId, notification)
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS denied or revoked mid-flight; in-app schedule surface still shows the event.
        }
    }

    companion object {
        const val CHANNEL_ID = "hermes_twin_schedule_alarms"
        private const val CHANNEL_NAME = "日程闹钟提醒"
        private const val CHANNEL_DESCRIPTION = "本地离线日程与用户确认日程的准时提醒"
        private const val DEFAULT_TITLE = "日程提醒"

        private val bgExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "hermes-alarm-fire").apply { isDaemon = true }
        }

        /** Creates or updates the high-importance reminder channel; safe to call at app startup. */
        fun ensureChannel(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_HIGH).apply {
                    description = CHANNEL_DESCRIPTION
                    enableVibration(true)
                },
            )
        }

        /** Posts a high-priority local alert (used by urgent cloud schedule proposals & VScreen wake notices). */
        @SuppressLint("MissingPermission")
        fun postAlert(context: Context, id: Int, title: String, body: String) {
            ensureChannel(context)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
            val contentPi = launch?.let {
                PendingIntent.getActivity(
                    context,
                    id,
                    it,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title.ifBlank { DEFAULT_TITLE })
                .setContentText(body)
                .apply {
                    if (body.isNotBlank()) setStyle(NotificationCompat.BigTextStyle().bigText(body))
                    contentPi?.let(::setContentIntent)
                }
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .build()
            runCatching { NotificationManagerCompat.from(context).notify(id, notification) }
        }
    }
}
