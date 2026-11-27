package dev.hermeskotlin.ui.permissions

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect

private const val PREFS_NAME = "hermes_twin_permissions"
private const val KEY_ONBOARDING_DISMISSED = "onboarding_dismissed_v1"
private const val KEY_ASKED_PERMS = "asked_runtime_permissions"

@Composable
actual fun rememberAppPermissions(): AppPermissions {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var dismissed by remember(prefs) { mutableStateOf(prefs.getBoolean(KEY_ONBOARDING_DISMISSED, false)) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refreshTick++ }

    val runtimeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        if (result.isNotEmpty()) {
            recordAsked(prefs, result.keys)
        }
        refreshTick++
    }

    return remember(context, prefs, refreshTick, dismissed, runtimeLauncher) {
        val snap = readSnapshot(context)
        object : AppPermissions {
            override val snapshot: AppPermissionsSnapshot = snap
            override val onboardingDismissed: Boolean = dismissed

            override fun dismissOnboarding() {
                dismissed = true
                prefs.edit { putBoolean(KEY_ONBOARDING_DISMISSED, true) }
            }

            override fun requestEssentialRuntimePermissions() {
                val missing = buildList {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        !isGranted(context, Manifest.permission.POST_NOTIFICATIONS)
                    ) {
                        add(Manifest.permission.POST_NOTIFICATIONS)
                    }
                    if (!snap.storageMedia) {
                        addAll(missingStoragePermissions(context))
                    }
                }
                if (missing.isEmpty()) {
                    if (!snap.postNotifications) openAppNotificationSettings(context)
                    return
                }
                val askable = missing.filter { canShowRuntimePrompt(context, prefs, it) }
                if (askable.isNotEmpty()) {
                    runtimeLauncher.launch(askable.toTypedArray())
                } else if (!snap.postNotifications) {
                    openAppNotificationSettings(context)
                } else {
                    openAppDetailsSettings(context)
                }
            }

            override fun requestNotifications() {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val perm = Manifest.permission.POST_NOTIFICATIONS
                    if (!isGranted(context, perm) && canShowRuntimePrompt(context, prefs, perm)) {
                        runtimeLauncher.launch(arrayOf(perm))
                        return
                    }
                }
                openAppNotificationSettings(context)
            }

            override fun requestStorageMedia() {
                val missing = missingStoragePermissions(context)
                val askable = missing.filter { canShowRuntimePrompt(context, prefs, it) }
                if (askable.isNotEmpty()) {
                    runtimeLauncher.launch(askable.toTypedArray())
                } else {
                    openAppDetailsSettings(context)
                }
            }

            override fun openNotificationListenerSettings() {
                launchIntent(context, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }

            override fun openExactAlarmSettings() {
                val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                        data = Uri.fromParts("package", context.packageName, null)
                    }
                } else {
                    appDetailsIntent(context)
                }
                if (!launchIntent(context, intent)) openAppDetailsSettings(context)
            }

            @SuppressLint("BatteryLife")
            override fun requestIgnoreBatteryOptimizations() {
                val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.fromParts("package", context.packageName, null)
                }
                if (!launchIntent(context, direct)) {
                    val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    if (!launchIntent(context, fallback)) openAppDetailsSettings(context)
                }
            }
        }
    }
}

private fun readSnapshot(context: Context): AppPermissionsSnapshot {
    val postGranted = NotificationManagerCompat.from(context).areNotificationsEnabled() &&
        (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            isGranted(context, Manifest.permission.POST_NOTIFICATIONS))

    val listenerGranted = context.packageName in NotificationManagerCompat.getEnabledListenerPackages(context)

    val storageGranted = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
            isGranted(context, Manifest.permission.READ_MEDIA_IMAGES) ||
                isGranted(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
            isGranted(context, Manifest.permission.READ_MEDIA_IMAGES)
        else ->
            isGranted(context, Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
    val exactAlarmGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        (alarmManager?.canScheduleExactAlarms() == true)

    val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    val batteryGranted = powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true

    return AppPermissionsSnapshot(
        postNotifications = postGranted,
        notificationListener = listenerGranted,
        storageMedia = storageGranted,
        exactAlarm = exactAlarmGranted,
        batteryUnrestricted = batteryGranted,
    )
}

private fun missingStoragePermissions(context: Context): List<String> = when {
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> buildList {
        val hasVisual = isGranted(context, Manifest.permission.READ_MEDIA_IMAGES) ||
            isGranted(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        if (!hasVisual) {
            add(Manifest.permission.READ_MEDIA_IMAGES)
            add(Manifest.permission.READ_MEDIA_VIDEO)
            add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        }
        if (!isGranted(context, Manifest.permission.READ_MEDIA_AUDIO)) {
            add(Manifest.permission.READ_MEDIA_AUDIO)
        }
    }
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> listOf(
        Manifest.permission.READ_MEDIA_IMAGES,
        Manifest.permission.READ_MEDIA_VIDEO,
        Manifest.permission.READ_MEDIA_AUDIO,
    ).filterNot { isGranted(context, it) }
    else -> listOf(Manifest.permission.READ_EXTERNAL_STORAGE).filterNot { isGranted(context, it) }
}

private fun isGranted(context: Context, permission: String): Boolean =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

private fun canShowRuntimePrompt(
    context: Context,
    prefs: android.content.SharedPreferences,
    permission: String,
): Boolean {
    val activity = context as? Activity ?: return true
    val asked = prefs.getStringSet(KEY_ASKED_PERMS, emptySet()).orEmpty()
    return permission !in asked || ActivityCompat.shouldShowRequestPermissionRationale(activity, permission)
}

private fun recordAsked(prefs: android.content.SharedPreferences, permissions: Collection<String>) {
    val current = prefs.getStringSet(KEY_ASKED_PERMS, emptySet()).orEmpty()
    prefs.edit { putStringSet(KEY_ASKED_PERMS, current + permissions) }
}

private fun openAppNotificationSettings(context: Context) {
    val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
        putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    }
    if (!launchIntent(context, intent)) openAppDetailsSettings(context)
}

private fun openAppDetailsSettings(context: Context) {
    launchIntent(context, appDetailsIntent(context))
}

private fun appDetailsIntent(context: Context): Intent =
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
        data = Uri.fromParts("package", context.packageName, null)
    }

private fun launchIntent(context: Context, intent: Intent): Boolean {
    if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return runCatching { context.startActivity(intent) }.isSuccess
}
