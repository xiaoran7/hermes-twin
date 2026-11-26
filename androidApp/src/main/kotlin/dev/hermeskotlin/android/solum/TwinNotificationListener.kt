package dev.hermeskotlin.android.solum

import android.app.Notification
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Faithful Android [NotificationListenerService] port of Solum's `SolumNotificationListener`.
 *
 * Keeps the native listener edge crash-safe, non-blocking on Main Thread, and fail-closed:
 * - Self-package, ongoing, and group-summary notifications are dropped immediately.
 * - All policy reads, `PackageManager` IPC, and atomic `fd.sync()` disk writes execute on a
 *   dedicated single-thread background [ExecutorService] shut down in [onDestroy].
 * - `notif-policy.json` is enforced fail-closed; `cloud_triage_enabled` defaults to `false` so
 *   `"local_only": !cloudTriageEnabled` is stamped immutably into every spool file at capture time.
 * - Each captured notification is written atomically (`notif-spool/<ts>-<uuid>.tmp` -> `fd.sync()`
 *   -> `.json`), bounded at [MAX_SPOOL_FILES]; over-quota drops write immutable marker files
 *   (`notif-overflow/<ts>-<uuid>.mark`), bounded at [MAX_OVERFLOW_MARKERS].
 */
class TwinNotificationListener : NotificationListenerService() {

    private data class PolicyDecision(
        val allowed: Boolean,
        val cloudTriageEnabled: Boolean,
    )

    private val recent = ArrayDeque<Pair<String, Long>>()
    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "hermes-notif-spool").apply { isDaemon = true }
    }

    override fun onDestroy() {
        try {
            ioExecutor.shutdown()
        } catch (_: Throwable) {
            // Best-effort executor shutdown on service teardown.
        }
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        try {
            if (sbn == null) return
            val pkg = sbn.packageName ?: return
            // Never capture our own notifications/reminders — that would loop them back as input.
            if (pkg == packageName) return
            // Ongoing/foreground-service noise (music players, downloads, persistent badges) is excluded.
            if (sbn.isOngoing) return

            val notification = sbn.notification ?: return
            // Drop synthetic group summary shells to avoid duplicating or truncating child messages.
            if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

            val extras = notification.extras ?: return
            val title = clamp(extractTitle(extras))
            val text = clamp(extractText(notification, extras))
            if (title.isBlank() && text.isBlank()) return

            val baseDir = dataDir
            val sbnKey = sbn.key.orEmpty()
            val postTime = sbn.postTime
            if (ioExecutor.isShutdown) return

            ioExecutor.execute {
                processSpooledNotification(
                    baseDir = baseDir,
                    pkg = pkg,
                    sbnKey = sbnKey,
                    postTime = postTime,
                    title = title,
                    text = text,
                )
            }
        } catch (_: Throwable) {
            // Capture is best-effort by design; never crash the system notification listener.
        }
    }

    private fun processSpooledNotification(
        baseDir: File,
        pkg: String,
        sbnKey: String,
        postTime: Long,
        title: String,
        text: String,
    ) {
        try {
            val policy = evaluatePolicy(baseDir, pkg)
            if (!policy.allowed) return

            val identity = sbnKey + "\u0000" + title + "\u0000" + text
            val now = System.currentTimeMillis()
            synchronized(recent) {
                while (recent.firstOrNull()?.second?.let { now - it > RECENT_TTL_MS } == true) {
                    recent.removeFirst()
                }
                if (recent.any { it.first == identity }) return
            }

            val appLabel = resolveAppLabel(pkg)
            val payload = JSONObject()
                .put("ts", postTime)
                .put("pkg", pkg)
                .put("app", appLabel)
                .put("title", title)
                .put("text", text)
                .put("local_only", !policy.cloudTriageEnabled)
                .toString()

            var spooled = false
            var overflowed = false
            // Quota measurement and atomic file creation MUST be one critical section under spoolLock.
            synchronized(spoolLock) {
                val spool = File(baseDir, SPOOL_DIR)
                if (!spool.isDirectory) spool.mkdirs()

                val sweepAt = System.currentTimeMillis()
                sweepStaleTmpFiles(spool, sweepAt)

                val pending = spool.list { _, name -> name.endsWith(JSON_EXT) }?.size ?: 0
                if (pending >= MAX_SPOOL_FILES) {
                    overflowed = true
                } else {
                    val stem = "$postTime-${UUID.randomUUID().toString().take(8)}"
                    val tmp = File(spool, "$stem$TMP_EXT")
                    FileOutputStream(tmp).use { out ->
                        out.write((payload + "\n").toByteArray(Charsets.UTF_8))
                        out.fd.sync()
                    }
                    if (tmp.renameTo(File(spool, "$stem$JSON_EXT"))) {
                        spooled = true
                    } else {
                        tmp.delete()
                    }
                }
            }
            if (overflowed) {
                noteOverflow(baseDir)
            } else if (spooled) {
                val spooledAt = System.currentTimeMillis()
                synchronized(recent) {
                    while (recent.firstOrNull()?.second?.let { spooledAt - it > RECENT_TTL_MS } == true) {
                        recent.removeFirst()
                    }
                    recent.addLast(identity to spooledAt)
                    while (recent.size > RECENT_MAX) recent.removeFirst()
                }
                onNotificationSpooled?.invoke(pkg, title, text)
            }
        } catch (_: Throwable) {
            // Best-effort background spooling: never kill the dedicated worker thread.
        }
    }

    private fun extractTitle(extras: Bundle): String {
        val convTitle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()?.trim().orEmpty()
        } else {
            extras.getCharSequence("android.conversationTitle")?.toString()?.trim().orEmpty()
        }
        if (convTitle.isNotBlank()) return convTitle
        val bigTitle = extras.getCharSequence(Notification.EXTRA_TITLE_BIG)?.toString()?.trim().orEmpty()
        if (bigTitle.isNotBlank()) return bigTitle
        return extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
    }

    @Suppress("DEPRECATION")
    private fun extractText(notification: Notification, extras: Bundle): String {
        val messagingLatest = runCatching {
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)
                ?.messages
                ?.lastOrNull()
                ?.text
                ?.toString()
                ?.trim()
                .orEmpty()
        }.getOrDefault("").ifBlank {
            runCatching {
                extras.getParcelableArray(Notification.EXTRA_MESSAGES)
                    ?.mapNotNull { item ->
                        (item as? Bundle)?.getCharSequence("text")?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                    }
                    ?.lastOrNull()
                    .orEmpty()
            }.getOrDefault("")
        }
        if (messagingLatest.isNotBlank()) return messagingLatest

        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
        if (bigText.isNotBlank()) return bigText

        val inboxLines = runCatching {
            extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
                ?.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
                ?.joinToString("\n")
                .orEmpty()
        }.getOrDefault("")
        if (inboxLines.isNotBlank()) return inboxLines

        return extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
    }

    private fun noteOverflow(baseDir: File) {
        synchronized(spoolLock) {
            try {
                val dir = File(baseDir, OVERFLOW_DIR)
                if (!dir.isDirectory) dir.mkdirs()

                val sweepAt = System.currentTimeMillis()
                sweepStaleTmpFiles(dir, sweepAt)

                val existing = dir.list { _, name -> name.endsWith(MARK_EXT) }?.size ?: 0
                if (existing >= MAX_OVERFLOW_MARKERS) return

                val stem = "$sweepAt-${UUID.randomUUID().toString().take(8)}"
                val tmp = File(dir, "$stem$TMP_EXT")
                FileOutputStream(tmp).use { out ->
                    out.write(1)
                    out.fd.sync()
                }
                if (!tmp.renameTo(File(dir, "$stem$MARK_EXT"))) {
                    tmp.delete()
                }
            } catch (_: Exception) {
                // Best-effort overflow accounting: never crash the listener over a marker write.
            }
        }
    }

    private fun sweepStaleTmpFiles(dir: File, sweepAt: Long) {
        dir.listFiles()?.forEach { file ->
            if (file.name.endsWith(TMP_EXT) && sweepAt - file.lastModified() > STALE_TMP_MS) {
                file.delete()
            }
        }
    }

    private fun evaluatePolicy(baseDir: File, targetPackage: String): PolicyDecision = try {
        val policy = File(baseDir, POLICY_FILE)
        if (!policy.isFile) {
            PolicyDecision(allowed = false, cloudTriageEnabled = false)
        } else {
            val value = JSONObject(policy.readText(Charsets.UTF_8))
            val allowed = when (value.optString("capture_mode")) {
                "all" -> true
                "allowlist" -> {
                    val packages = value.optJSONArray("allowed_packages")
                    packages != null && (0 until packages.length()).any { idx ->
                        packages.optString(idx) == targetPackage
                    }
                }
                else -> false
            }
            // Fail-closed: missing or malformed cloud_triage_enabled defaults to false (-> local_only = true).
            val cloudTriageEnabled = value.optBoolean("cloud_triage_enabled", false)
            PolicyDecision(allowed = allowed, cloudTriageEnabled = cloudTriageEnabled)
        }
    } catch (_: Throwable) {
        // Fail closed on missing, corrupt, or unreadable policy projection.
        PolicyDecision(allowed = false, cloudTriageEnabled = false)
    }

    private fun resolveAppLabel(targetPackage: String): String = try {
        val appInfo = packageManager.getApplicationInfo(targetPackage, 0)
        packageManager.getApplicationLabel(appInfo)?.toString()?.trim().orEmpty()
    } catch (_: Exception) {
        // Package visibility may hide labels when not queried; fallback to package name downstream.
        ""
    }

    private fun clamp(value: String): String =
        if (value.length <= MAX_FIELD_CHARS) {
            value
        } else {
            value.substring(0, MAX_FIELD_CHARS) + "…（已截断）"
        }

    companion object {
        const val RECENT_TTL_MS = 5 * 60 * 1000L
        const val RECENT_MAX = 64
        const val MAX_FIELD_CHARS = 2_000

        const val SPOOL_DIR = "notif-spool"
        const val FAILED_DIR = "failed"
        const val OVERFLOW_DIR = "notif-overflow"
        const val POLICY_FILE = "notif-policy.json"

        const val JSON_EXT = ".json"
        const val TMP_EXT = ".tmp"
        const val MARK_EXT = ".mark"

        const val MAX_SPOOL_FILES = 5_000
        const val MAX_OVERFLOW_MARKERS = 2_000
        const val STALE_TMP_MS = 5 * 60 * 1000L

        /** Shared lock guarding spool admission, overflow marker creation, and atomic policy projection. */
        internal val spoolLock = Any()

        /** In-process wake callback registered by [NotifSpoolDrainer] for immediate urgent-lane drains. */
        @Volatile
        var onNotificationSpooled: ((packageName: String, title: String, text: String) -> Unit)? = null

        /** Returns true if Android's Notification Access is currently granted to this app. */
        fun isListenerEnabled(context: Context): Boolean =
            context.packageName in NotificationManagerCompat.getEnabledListenerPackages(context)

        /** Intent opening Android's system Notification Access settings screen. */
        fun openSettingsIntent(): Intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
    }
}
