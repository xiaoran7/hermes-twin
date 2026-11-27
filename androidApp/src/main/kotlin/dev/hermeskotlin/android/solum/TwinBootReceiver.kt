package dev.hermeskotlin.android.solum

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Faithful Android port of Solum's `BootReceiver`.
 *
 * OS alarms do not survive device reboot or package replacement, and exact-alarm grants can arrive
 * after alarms were armed inexact: re-arms every future and missed pre-start entry persisted in
 * `alarm-schedule.json` off the Main Thread via [goAsync].
 */
class TwinBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val exactChanged = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            action == AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            exactChanged
        ) {
            val appContext = context.applicationContext
            val pendingResult = goAsync()
            bgExecutor.execute {
                try {
                    TwinAlarmScheduler.applyAll(appContext)
                } finally {
                    pendingResult?.finish()
                }
            }
        }
    }

    private companion object {
        val bgExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "hermes-boot-alarms").apply { isDaemon = true }
        }
    }
}
