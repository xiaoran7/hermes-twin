package dev.hermeskotlin.android.solum

import android.content.Context
import android.util.Log
import dev.hermeskotlin.core.schedule.CaptureLane
import dev.hermeskotlin.core.schedule.CaptureState
import dev.hermeskotlin.core.schedule.NotifPolicyConfig
import dev.hermeskotlin.core.schedule.NotificationTriageEngine
import dev.hermeskotlin.core.schedule.ScheduleDrainSummary
import dev.hermeskotlin.core.schedule.ScheduleRepository
import dev.hermeskotlin.core.schedule.ScheduleSpoolDrainer
import dev.hermeskotlin.core.schedule.ScheduleState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.TimeZone

/** Outcome of one spool drain + triage cycle. */
data class SpoolDrainResult(
    val drainedFiles: Int,
    val quarantinedFiles: Int,
    val overflowMarkers: Int,
    val atLeastOverflow: Boolean,
    val urgentSeen: Boolean,
    val eventsCreated: Int,
    val cloudSyncAttempted: Boolean = false,
    val cloudSyncSucceeded: Boolean = true,
    val cloudSyncError: String? = null,
)

/**
 * Drains `notif-spool/<ts>.json` and `notif-overflow/<ts>.mark` written by [TwinNotificationListener]
 * into [ScheduleRepository] & [NotificationTriageEngine] in bounded `<= 200`-file chunks, quarantines
 * malformed payloads into `notif-spool/failed/` (never silently deleting raw data), projects
 * [NotifPolicyConfig] atomically into `notif-policy.json`, and drives coalesced urgent + periodic drains.
 */
class NotifSpoolDrainer(
    private val context: Context,
    private val repository: ScheduleRepository,
    private val triageEngine: NotificationTriageEngine,
    private val scope: CoroutineScope,
    private val baseDirProvider: () -> File = { context.dataDir },
) : ScheduleSpoolDrainer {
    private val drainMutex = Mutex()
    private val urgentWakeChannel = Channel<Unit>(Channel.CONFLATED)
    private var policyJob: Job? = null
    private var urgentJob: Job? = null
    private var periodicJob: Job? = null

    /**
     * Starts observing [NotifPolicyConfig] for atomic `notif-policy.json` projection, registers
     * the coalesced urgent-lane wake callback on [TwinNotificationListener], and runs periodic batch drains.
     */
    fun start() {
        stop()
        policyJob = scope.launch {
            repository.load()
            repository.state
                .map { it.policy }
                .distinctUntilChanged()
                .collect { policy ->
                    withContext(Dispatchers.IO) {
                        writePolicyProjection(policy)
                    }
                }
        }

        urgentJob = scope.launch {
            for (wake in urgentWakeChannel) {
                runCatchingNonFatal {
                    val cloudEnabled = repository.load().policy.cloudTriageEnabled
                    drainSpool(
                        triggerCloudSync = cloudEnabled,
                        skipCloudIfIdle = true,
                    )
                }
            }
        }

        TwinNotificationListener.onNotificationSpooled = { _, title, text ->
            scope.launch {
                try {
                    val loaded = repository.load()
                    val lane = NotificationTriageEngine.classifyLane("$title\n$text", loaded.policy.urgentKeywords)
                    if (lane == CaptureLane.Urgent) {
                        urgentWakeChannel.trySend(Unit)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Urgent notification classification failed", e)
                }
            }
        }

        periodicJob = scope.launch {
            repository.load()
            // Drain any notifications spooled while the app process was asleep on startup.
            runCatchingNonFatal {
                drainSpool(triggerCloudSync = null)
            }
            repository.state
                .map { it.policy.batchIntervalMinutes.coerceIn(1, 120) }
                .distinctUntilChanged()
                .collectLatest { intervalMinutes ->
                    while (isActive) {
                        delay(intervalMinutes * 60_000L)
                        runCatchingNonFatal {
                            drainSpool(triggerCloudSync = null)
                        }
                    }
                }
        }
    }

    /** Stops periodic, urgent, and policy-projection background jobs and detaches the urgent wake hook. */
    fun stop() {
        TwinNotificationListener.onNotificationSpooled = null
        policyJob?.cancel()
        policyJob = null
        urgentJob?.cancel()
        urgentJob = null
        urgentWakeChannel.tryReceive()
        periodicJob?.cancel()
        periodicJob = null
    }

    /**
     * Atomically writes `notif-policy.json` (`<file>.tmp` -> `fd.sync()` -> rename) so
     * [TwinNotificationListener] enforces the current capture mode, allowlist, and
     * `cloud_triage_enabled` flag without ever seeing a half-written policy file.
     */
    fun writePolicyProjection(policy: NotifPolicyConfig): Boolean = synchronized(TwinNotificationListener.spoolLock) {
        val baseDir = baseDirProvider()
        if (!baseDir.isDirectory) baseDir.mkdirs()
        val payload = JSONObject()
            .put("capture_mode", policy.captureMode.wire)
            .put("allowed_packages", JSONArray(policy.allowedPackages.sorted()))
            .put("cloud_triage_enabled", policy.cloudTriageEnabled)
            .toString()

        val target = File(baseDir, TwinNotificationListener.POLICY_FILE)
        val tmp = File(baseDir, "${TwinNotificationListener.POLICY_FILE}${TwinNotificationListener.TMP_EXT}")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(payload.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            if (!tmp.renameTo(target)) {
                tmp.delete()
                return@synchronized false
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write atomic notif-policy.json projection", e)
            runCatching { tmp.delete() }
            false
        }
    }

    override suspend fun drainNow(triggerCloudSync: Boolean?, tzOffsetMinutes: Int): Int =
        drainSpool(triggerCloudSync = triggerCloudSync, tzOffsetMinutes = tzOffsetMinutes).drainedFiles

    override suspend fun drainAndSyncNow(
        triggerCloudSync: Boolean?,
        tzOffsetMinutes: Int,
    ): ScheduleDrainSummary {
        val res = drainSpool(triggerCloudSync = triggerCloudSync, tzOffsetMinutes = tzOffsetMinutes)
        return ScheduleDrainSummary(
            drainedFiles = res.drainedFiles,
            cloudSyncAttempted = res.cloudSyncAttempted,
            cloudSyncSucceeded = res.cloudSyncSucceeded,
            cloudSyncError = res.cloudSyncError,
        )
    }

    /**
     * Drains complete `.json` spool files in bounded chunks (`<= 200`) and `.mark` overflow markers
     * from disk into [ScheduleRepository], executing [NotificationTriageEngine.processLocalQueue]
     * and optional [NotificationTriageEngine.syncWithCloud] after each chunk so a >500 spool backlog
     * never evicts unprocessed `Queued` captures.
     */
    suspend fun drainSpool(
        triggerCloudSync: Boolean? = null,
        tzOffsetMinutes: Int = currentTzOffsetMinutes(),
        skipCloudIfIdle: Boolean = false,
    ): SpoolDrainResult = drainMutex.withLock {
        repository.load()
        val baseDir = baseDirProvider()
        val nowMs = System.currentTimeMillis()

        // Snapshot overflow markers without deleting yet: persist loss accounting BEFORE unlinking.
        val overflowMarkerFiles = withContext(Dispatchers.IO) {
            listOverflowMarkers(baseDir)
        }
        val overflowCount = overflowMarkerFiles.size
        val atLeastOverflow = overflowCount >= TwinNotificationListener.MAX_OVERFLOW_MARKERS
        if (overflowCount > 0) {
            repository.recordIntakeLoss(
                overflowDelta = overflowCount,
                undeliverableDelta = 0,
                atLeastOverflow = atLeastOverflow,
                nowEpochMs = nowMs,
            )
            withContext(Dispatchers.IO) {
                for (marker in overflowMarkerFiles) {
                    marker.delete()
                }
            }
        }

        val spoolFiles = withContext(Dispatchers.IO) {
            listSpoolJsonFiles(baseDir)
        }

        var drained = 0
        var totalQuarantined = 0
        var urgentSeen = false
        var totalEventsCreated = 0
        var cloudAttempted = false
        var cloudSucceeded = true
        var cloudError: String? = null

        suspend fun runCloudSyncIfNeeded(forceEvenWhenIdle: Boolean) {
            val loadedState = repository.load()
            val currentPolicy = loadedState.policy
            val effectiveCloudSync = triggerCloudSync ?: currentPolicy.cloudTriageEnabled
            if (!effectiveCloudSync || !currentPolicy.cloudTriageEnabled) return
            if (!forceEvenWhenIdle && skipCloudIfIdle && !hasUnsubmittedCloudWork(loadedState)) {
                return
            }
            cloudAttempted = true
            try {
                val report = triageEngine.syncWithCloud(
                    nowEpochMs = System.currentTimeMillis(),
                    tzOffsetMinutes = tzOffsetMinutes,
                )
                if (!report.skippedBecauseDisabled && !report.ok) {
                    cloudSucceeded = false
                    if (cloudError == null) cloudError = report.error
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                cloudSucceeded = false
                if (cloudError == null) cloudError = e.message
                Log.w(TAG, "Best-effort cloud schedule sync failed; local state preserved", e)
            }
        }

        if (spoolFiles.isEmpty()) {
            val localReport = triageEngine.processLocalQueue(
                nowEpochMs = System.currentTimeMillis(),
                tzOffsetMinutes = tzOffsetMinutes,
            )
            totalEventsCreated += localReport.eventsCreated
            runCloudSyncIfNeeded(forceEvenWhenIdle = false)
        } else {
            for (chunk in spoolFiles.chunked(MAX_DRAIN_CHUNK_FILES)) {
                var chunkQuarantined = 0
                for (file in chunk) {
                    val parsed = withContext(Dispatchers.IO) { parseSpoolFile(file) }
                    if (parsed == null) {
                        val moved = withContext(Dispatchers.IO) { quarantineFailedFile(baseDir, file) }
                        chunkQuarantined++
                        if (!moved) {
                            Log.e(TAG, "Unable to quarantine malformed spool file ${file.name}")
                        }
                        continue
                    }

                    val capture = triageEngine.captureNotification(
                        packageName = parsed.packageName,
                        title = parsed.title,
                        body = parsed.text,
                        postedAtMs = parsed.ts,
                        nowEpochMs = System.currentTimeMillis(),
                        appLabel = parsed.appLabel,
                        captureId = file.nameWithoutExtension,
                        spooledLocalOnly = parsed.localOnly,
                    )
                    if (capture.lane == CaptureLane.Urgent) {
                        urgentSeen = true
                    }
                    drained++
                    withContext(Dispatchers.IO) {
                        if (!file.delete() && file.exists()) {
                            Log.w(TAG, "Spool file ${file.name} remained on disk after ingestion")
                        }
                    }
                }
                if (chunkQuarantined > 0) {
                    totalQuarantined += chunkQuarantined
                    repository.recordIntakeLoss(
                        overflowDelta = 0,
                        undeliverableDelta = chunkQuarantined,
                        atLeastOverflow = false,
                        nowEpochMs = System.currentTimeMillis(),
                    )
                }
                val chunkLocal = triageEngine.processLocalQueue(
                    nowEpochMs = System.currentTimeMillis(),
                    tzOffsetMinutes = tzOffsetMinutes,
                )
                totalEventsCreated += chunkLocal.eventsCreated
                runCloudSyncIfNeeded(forceEvenWhenIdle = true)
            }
        }

        SpoolDrainResult(
            drainedFiles = drained,
            quarantinedFiles = totalQuarantined,
            overflowMarkers = overflowCount,
            atLeastOverflow = atLeastOverflow,
            urgentSeen = urgentSeen,
            eventsCreated = totalEventsCreated,
            cloudSyncAttempted = cloudAttempted,
            cloudSyncSucceeded = cloudSucceeded,
            cloudSyncError = cloudError,
        )
    }

    private fun hasUnsubmittedCloudWork(state: ScheduleState): Boolean =
        state.captures.any { cap ->
            !cap.localOnly &&
                !cap.cloudSubmitted &&
                (cap.state == CaptureState.Queued || cap.state == CaptureState.NeedsReview)
        }

    private data class SpooledPayload(
        val ts: Long,
        val packageName: String,
        val appLabel: String,
        val title: String,
        val text: String,
        val localOnly: Boolean,
    )

    private fun listSpoolJsonFiles(baseDir: File): List<File> {
        val spoolDir = File(baseDir, TwinNotificationListener.SPOOL_DIR)
        if (!spoolDir.isDirectory) return emptyList()
        return spoolDir.listFiles { file -> file.isFile && file.name.endsWith(TwinNotificationListener.JSON_EXT) }
            ?.sortedBy { it.name }
            .orEmpty()
    }

    private fun parseSpoolFile(file: File): SpooledPayload? = try {
        val raw = file.readText(Charsets.UTF_8).trim()
        if (raw.isEmpty()) {
            null
        } else {
            val obj = JSONObject(raw)
            val pkg = obj.optString("pkg").trim()
            val title = obj.optString("title")
            val text = obj.optString("text")
            if (pkg.isEmpty() || (title.isBlank() && text.isBlank())) {
                null
            } else {
                SpooledPayload(
                    ts = obj.optLong("ts", file.lastModified()),
                    packageName = pkg,
                    appLabel = obj.optString("app").trim(),
                    title = title,
                    text = text,
                    // Fail-closed: legacy or missing local_only always stays local_only = true.
                    localOnly = obj.optBoolean("local_only", true),
                )
            }
        }
    } catch (_: Exception) {
        // Malformed/corrupt JSON is quarantined into notif-spool/failed/ rather than dropped silently.
        null
    }

    /**
     * Moves an unparseable spool file into `notif-spool/failed/` without ever deleting raw data silently.
     */
    private fun quarantineFailedFile(baseDir: File, file: File): Boolean {
        val failedDir = File(File(baseDir, TwinNotificationListener.SPOOL_DIR), TwinNotificationListener.FAILED_DIR)
        if (!failedDir.isDirectory && !failedDir.mkdirs()) return false
        var dest = File(failedDir, file.name)
        if (dest.exists()) {
            dest = File(failedDir, "${System.currentTimeMillis()}-${file.name}")
        }
        if (file.renameTo(dest)) return true
        return try {
            file.copyTo(dest, overwrite = true)
            file.delete()
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to copy malformed spool file ${file.name} to failed/", e)
            false
        }
    }

    /**
     * Snapshots all `.mark` files currently present so markers written mid-drain remain untouched.
     */
    private fun listOverflowMarkers(baseDir: File): List<File> {
        val overflowDir = File(baseDir, TwinNotificationListener.OVERFLOW_DIR)
        if (!overflowDir.isDirectory) return emptyList()
        return overflowDir.listFiles { file ->
            file.isFile && file.name.endsWith(TwinNotificationListener.MARK_EXT)
        }?.sortedBy { it.name }.orEmpty()
    }

    private suspend fun runCatchingNonFatal(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Periodic spool drain failed", e)
        }
    }

    companion object {
        private const val TAG = "NotifSpoolDrainer"
        const val MAX_DRAIN_CHUNK_FILES = 200

        fun currentTzOffsetMinutes(nowMs: Long = System.currentTimeMillis()): Int =
            TimeZone.getDefault().getOffset(nowMs) / 60_000
    }
}
