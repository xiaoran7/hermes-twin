package dev.hermeskotlin.android.solum

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * Faithful Android port of Solum's `BootReceiver`.
 *
 * OS alarms do not survive device reboot or package replacement, and exact-alarm grants can arrive
 * after alarms were armed inexact: re-arm every future entry persisted in `alarm-schedule.json`.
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
            TwinAlarmScheduler.applyAll(context)
        }
    }
}
