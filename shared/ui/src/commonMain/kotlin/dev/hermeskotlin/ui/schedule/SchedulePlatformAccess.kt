package dev.hermeskotlin.ui.schedule

import androidx.compose.runtime.Composable

/**
 * Platform bridge supplying Notification Listener / Exact Alarm / Post Notifications access state,
 * system settings launches, and installed launcher apps for [ScheduleScreen]'s consent sheet.
 */
interface SchedulePlatformAccess {
    val notificationAccessGranted: Boolean
    val exactAlarmGranted: Boolean
    val postNotificationsGranted: Boolean
    val installedApps: List<AppConsentCandidate>
    fun openNotificationAccessSettings()
    fun openExactAlarmSettings()
    fun openAppNotificationSettings()
}

/** Refreshes notification access status whenever the user returns from Android system settings. */
@Composable
expect fun rememberSchedulePlatformAccess(): SchedulePlatformAccess
