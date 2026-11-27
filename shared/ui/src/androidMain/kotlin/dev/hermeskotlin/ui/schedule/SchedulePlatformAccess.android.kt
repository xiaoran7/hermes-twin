package dev.hermeskotlin.ui.schedule

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
actual fun rememberSchedulePlatformAccess(): SchedulePlatformAccess {
    val context = LocalContext.current
    val appContext = context.applicationContext
    var version by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { version++ }
    var apps by remember { mutableStateOf<List<AppConsentCandidate>>(emptyList()) }
    LaunchedEffect(Unit) {
        apps = withContext(Dispatchers.IO) {
            loadInstalledApps(appContext)
        }
    }
    return remember(context, version, apps) {
        val granted = context.packageName in NotificationManagerCompat.getEnabledListenerPackages(context)
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val exactGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            (alarmManager?.canScheduleExactAlarms() == true)
        val postGranted = NotificationManagerCompat.from(context).areNotificationsEnabled() &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
        object : SchedulePlatformAccess {
            override val notificationAccessGranted: Boolean = granted
            override val exactAlarmGranted: Boolean = exactGranted
            override val postNotificationsGranted: Boolean = postGranted
            override val installedApps: List<AppConsentCandidate> = apps
            override fun openNotificationAccessSettings() {
                launchSettings(context, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }
            override fun openExactAlarmSettings() {
                val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                        data = Uri.fromParts("package", context.packageName, null)
                    }
                } else {
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", context.packageName, null)
                    }
                }
                launchSettings(context, intent)
            }
            override fun openAppNotificationSettings() {
                val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                }
                if (!launchSettings(context, intent)) {
                    val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", context.packageName, null)
                    }
                    launchSettings(context, fallback)
                }
            }
        }
    }
}

private fun launchSettings(context: Context, intent: Intent): Boolean {
    if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return runCatching { context.startActivity(intent) }.isSuccess
}

private fun loadInstalledApps(context: Context): List<AppConsentCandidate> {
    val pm = context.packageManager
    val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val resolved = runCatching { pm.queryIntentActivities(launcher, 0) }.getOrDefault(emptyList())
    val seen = LinkedHashMap<String, AppConsentCandidate>()
    for (info in resolved) {
        val pkg = info.activityInfo?.packageName?.trim().orEmpty()
        if (pkg.isEmpty() || pkg == context.packageName || pkg in seen) continue
        val label = runCatching { info.loadLabel(pm)?.toString()?.trim().orEmpty() }.getOrDefault("")
        seen[pkg] = AppConsentCandidate(packageName = pkg, label = label.ifBlank { pkg })
    }
    return seen.values.sortedBy { it.label.lowercase() }
}
