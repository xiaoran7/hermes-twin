package dev.hermeskotlin.ui.permissions

import androidx.compose.runtime.Composable

/**
 * Snapshot of Android permissions that power Hermes Twin's core features:
 * - [postNotifications]: system permission to display replies, approvals, alarms, and ntfy pushes.
 * - [notificationListener]: Notification Access to capture selected app notifications for Schedule triage.
 * - [storageMedia]: media / external storage read permission for attachments and local files.
 * - [exactAlarm]: exact alarm scheduling for on-time Schedule reminders.
 * - [batteryUnrestricted]: ignoring battery optimizations so ntfy push and notification capture stay alive.
 */
data class AppPermissionsSnapshot(
    val postNotifications: Boolean = true,
    val notificationListener: Boolean = true,
    val storageMedia: Boolean = true,
    val exactAlarm: Boolean = true,
    val batteryUnrestricted: Boolean = true,
) {
    /** Essential permissions required for notifications, capture, and storage workflows. */
    val allEssentialGranted: Boolean
        get() = postNotifications && notificationListener && storageMedia

    /** True when at least one standard Android runtime permission dialog can still be requested. */
    val missingRuntimeAny: Boolean
        get() = !postNotifications || !storageMedia

    /** Count of ungranted permissions across all five tracked items. */
    val missingCount: Int
        get() = listOf(
            postNotifications,
            notificationListener,
            storageMedia,
            exactAlarm,
            batteryUnrestricted,
        ).count { !it }

    /** Show the proactive setup sheet once when any key capability is still ungranted. */
    val shouldPromptOnboarding: Boolean
        get() = !allEssentialGranted || !batteryUnrestricted
}

/** Platform bridge for inspecting and proactively requesting permissions. */
interface AppPermissions {
    val snapshot: AppPermissionsSnapshot
    val onboardingDismissed: Boolean
    fun dismissOnboarding()
    fun requestEssentialRuntimePermissions()
    fun requestNotifications()
    fun requestStorageMedia()
    fun openNotificationListenerSettings()
    fun openExactAlarmSettings()
    fun requestIgnoreBatteryOptimizations()
}

/** Observes current permissions and refreshes automatically when returning from Android settings. */
@Composable
expect fun rememberAppPermissions(): AppPermissions
