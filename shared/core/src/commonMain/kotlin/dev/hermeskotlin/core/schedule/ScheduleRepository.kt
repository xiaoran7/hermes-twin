package dev.hermeskotlin.core.schedule

import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.storage.KeyValueStore
import io.ktor.util.date.getTimeMillis
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlin.math.abs

/** Platform alarm-sync bridge invoked whenever the local [ScheduleEvent] set changes. */
fun interface ScheduleAlarmSync {
    fun syncAlarms(events: List<ScheduleEvent>)
}

/** No-op alarm sync for tests and non-Android targets. */
object NoOpScheduleAlarmSync : ScheduleAlarmSync {
    override fun syncAlarms(events: List<ScheduleEvent>) = Unit
}

@Serializable
private data class AutoEventAuditEntry(
    val packageName: String,
    val eventId: String,
    val createdAtMs: Long,
)

@Serializable
private data class PersistedScheduleSnapshot(
    val policy: NotifPolicyConfig = NotifPolicyConfig(),
    val events: List<ScheduleEvent> = emptyList(),
    val proposals: List<ScheduleProposal> = emptyList(),
    val captures: List<NotificationCapture> = emptyList(),
    val lossReport: IntakeLossReport = IntakeLossReport(),
    val autoAudit: List<AutoEventAuditEntry> = emptyList(),
    val lastCloudSyncMs: Long? = null,
)

/**
 * Thread-safe persistent repository for Solum-style notification triage, split per-app consent,
 * local schedule events, cloud proposals, and 7-day auto-creation audit counts.
 */
class ScheduleRepository(
    private val store: KeyValueStore,
    private val alarmSync: ScheduleAlarmSync = NoOpScheduleAlarmSync,
    private val clock: () -> Long = { getTimeMillis() },
) {
    private val mutex = Mutex()
    private var loaded = false
    private var snapshot = PersistedScheduleSnapshot()

    private val _state = MutableStateFlow(ScheduleState())
    val state: StateFlow<ScheduleState> = _state.asStateFlow()

    /** Loads the persisted snapshot from [KeyValueStore] once and publishes it to [state]. */
    suspend fun load(): ScheduleState = mutex.withLock {
        ensureLoadedLocked(clock())
        _state.value
    }

    /** Updates [NotifPolicyConfig] while preserving the split-consent invariant. */
    suspend fun updatePolicy(transform: (NotifPolicyConfig) -> NotifPolicyConfig): NotifPolicyConfig = mutex.withLock {
        val now = clock()
        ensureLoadedLocked(now)
        val rawNext = transform(snapshot.policy)
        val sanitized = sanitizePolicy(rawNext)
        snapshot = snapshot.copy(policy = sanitized)
        persistAndPublishLocked(now)
        sanitized
    }

    /**
     * Grants or revokes notification-read permission for [packageName].
     *
     * Security invariant: enabling read permission NEVER enables auto-event creation;
     * revoking read permission ALWAYS revokes auto-event creation too.
     */
    suspend fun setAppCaptureAllowed(packageName: String, allowed: Boolean): NotifPolicyConfig = mutex.withLock {
        val now = clock()
        ensureLoadedLocked(now)
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return@withLock snapshot.policy
        val current = snapshot.policy
        val nextAllowed = if (allowed) current.allowedPackages + pkg else current.allowedPackages - pkg
        val nextAuto = if (allowed) current.autoEventPackages else current.autoEventPackages - pkg
        val nextPolicy = sanitizePolicy(current.copy(allowedPackages = nextAllowed, autoEventPackages = nextAuto))
        snapshot = snapshot.copy(policy = nextPolicy)
        persistAndPublishLocked(now)
        nextPolicy
    }

    /**
     * Grants or revokes automatic local calendar creation for [packageName].
     *
     * Security invariant: rejects (`returns false`) enabling auto-event if capture/read permission
     * is not currently granted for [packageName].
     */
    suspend fun setAppAutoEventAllowed(packageName: String, allowed: Boolean): Boolean = mutex.withLock {
        val now = clock()
        ensureLoadedLocked(now)
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return@withLock false
        val current = snapshot.policy
        if (allowed && !current.isCaptureAllowed(pkg)) {
            return@withLock false
        }
        val nextAuto = if (allowed) current.autoEventPackages + pkg else current.autoEventPackages - pkg
        val nextPolicy = sanitizePolicy(current.copy(autoEventPackages = nextAuto))
        snapshot = snapshot.copy(policy = nextPolicy)
        persistAndPublishLocked(now)
        true
    }

    /**
     * Returns true if an identical non-filtered, non-deduplicated notification content hash
     * was posted within 10 minutes of [nowEpochMs].
     */
    suspend fun isDuplicateContent(contentHash: String, nowEpochMs: Long = clock()): Boolean = mutex.withLock {
        ensureLoadedLocked(nowEpochMs)
        snapshot.captures.any { existing ->
            existing.state != CaptureState.Deduplicated &&
                existing.state != CaptureState.Filtered &&
                existing.contentHash == contentHash &&
                abs(nowEpochMs - (existing.postedAtMs.takeIf { it > 0L } ?: existing.capturedAtMs)) <= DEDUP_WINDOW_MS
        }
    }

    /** Number of events auto-created by [packageName] on the same local civil day as [nowEpochMs]. */
    suspend fun dailyAutoEventCount(
        packageName: String,
        nowEpochMs: Long = clock(),
        tzOffsetMinutes: Int = 480,
    ): Int = mutex.withLock {
        ensureLoadedLocked(nowEpochMs)
        dailyAutoCountLocked(packageName, nowEpochMs, tzOffsetMinutes)
    }

    /** Whether [packageName] has auto-event consent AND remains below [NotifPolicyConfig.dailyAutoCapPerApp]. */
    suspend fun canAutoCreateEvent(
        packageName: String,
        nowEpochMs: Long = clock(),
        tzOffsetMinutes: Int = 480,
    ): Boolean = mutex.withLock {
        ensureLoadedLocked(nowEpochMs)
        val policy = snapshot.policy
        if (!policy.isAutoEventAllowed(packageName)) return@withLock false
        dailyAutoCountLocked(packageName, nowEpochMs, tzOffsetMinutes) < policy.dailyAutoCapPerApp.coerceAtLeast(0)
    }

    /** Appends a newly captured notification to the bounded local ledger. */
    suspend fun recordCapture(capture: NotificationCapture): NotificationCapture = mutex.withLock {
        val now = capture.capturedAtMs.takeIf { it > 0 } ?: clock()
        ensureLoadedLocked(now)
        val updated = (listOf(capture) + snapshot.captures.filterNot { it.id == capture.id })
            .sortedByDescending { it.capturedAtMs }
            .take(MAX_CAPTURES)
        snapshot = snapshot.copy(captures = updated)
        persistAndPublishLocked(now)
        capture
    }

    /** Updates one capture in place while strictly preserving its immutable [NotificationCapture.localOnly] stamp. */
    suspend fun updateCapture(
        captureId: String,
        nowEpochMs: Long = clock(),
        transform: (NotificationCapture) -> NotificationCapture,
    ): NotificationCapture? = mutex.withLock {
        ensureLoadedLocked(nowEpochMs)
        var changed: NotificationCapture? = null
        val updated = snapshot.captures.map { existing ->
            if (existing.id == captureId) {
                val next = transform(existing).copy(localOnly = existing.localOnly)
                changed = next
                next
            } else {
                existing
            }
        }
        if (changed != null) {
            snapshot = snapshot.copy(captures = updated)
            persistAndPublishLocked(nowEpochMs)
        }
        changed
    }

    /**
     * Inserts or updates a [ScheduleEvent], optionally records an auto-creation audit entry for
     * [autoCreatedByPackage], persists state, and immediately invokes [ScheduleAlarmSync.syncAlarms].
     */
    suspend fun upsertEvent(
        event: ScheduleEvent,
        autoCreatedByPackage: String? = null,
        nowEpochMs: Long = clock(),
    ): ScheduleEvent {
        var savedEvent = event
        val eventsToSync = mutex.withLock {
            ensureLoadedLocked(nowEpochMs)
            val existing = snapshot.events.firstOrNull { it.id == event.id }
            val sourceIsLocalOnly = !event.sourceCaptureId.isNullOrBlank() &&
                snapshot.captures.any { it.id == event.sourceCaptureId && it.localOnly }
            val effectiveEvent = if ((existing?.localOnly == true || sourceIsLocalOnly) && !event.localOnly) {
                event.copy(localOnly = true)
            } else {
                event
            }
            savedEvent = effectiveEvent
            val nextEvents = retainEvents(
                events = snapshot.events.filterNot { it.id == effectiveEvent.id } + effectiveEvent,
                nowEpochMs = nowEpochMs,
            )
            val nextAudit = if (!autoCreatedByPackage.isNullOrBlank()) {
                pruneAudit(
                    snapshot.autoAudit + AutoEventAuditEntry(autoCreatedByPackage, effectiveEvent.id, nowEpochMs),
                    nowEpochMs,
                )
            } else {
                pruneAudit(snapshot.autoAudit, nowEpochMs)
            }
            snapshot = snapshot.copy(events = nextEvents, autoAudit = nextAudit)
            persistAndPublishLocked(nowEpochMs)
            nextEvents
        }
        alarmSync.syncAlarms(eventsToSync)
        return savedEvent
    }

    /** Marks [eventId] cancelled and re-syncs OS alarms so cancelled reminders never fire. */
    suspend fun cancelEvent(eventId: String, nowEpochMs: Long = clock()): ScheduleEvent? {
        val (cancelled, eventsToSync) = mutex.withLock {
            ensureLoadedLocked(nowEpochMs)
            var found: ScheduleEvent? = null
            val nextEvents = snapshot.events.map { ev ->
                if (ev.id == eventId) {
                    ev.copy(cancelled = true).also { found = it }
                } else {
                    ev
                }
            }
            if (found != null) {
                snapshot = snapshot.copy(events = nextEvents)
                persistAndPublishLocked(nowEpochMs)
            }
            found to nextEvents
        }
        if (cancelled != null) {
            alarmSync.syncAlarms(eventsToSync)
        }
        return cancelled
    }

    /** Deletes [eventId] permanently and re-syncs OS alarms. */
    suspend fun deleteEvent(eventId: String, nowEpochMs: Long = clock()): Boolean {
        val (removed, eventsToSync) = mutex.withLock {
            ensureLoadedLocked(nowEpochMs)
            val nextEvents = snapshot.events.filterNot { it.id == eventId }
            val didRemove = nextEvents.size != snapshot.events.size
            if (didRemove) {
                snapshot = snapshot.copy(events = nextEvents)
                persistAndPublishLocked(nowEpochMs)
            }
            didRemove to nextEvents
        }
        if (removed) {
            alarmSync.syncAlarms(eventsToSync)
        }
        return removed
    }

    /**
     * Merges cloud-fetched [incoming] proposals into local state without overwriting proposals
     * the user has already explicitly Accepted or Dismissed on the phone.
     */
    suspend fun upsertProposals(incoming: List<ScheduleProposal>, nowEpochMs: Long = clock()): List<ScheduleProposal> =
        mutex.withLock {
            ensureLoadedLocked(nowEpochMs)
            if (incoming.isEmpty()) return@withLock snapshot.proposals
            val existingById = snapshot.proposals.associateBy { it.id }.toMutableMap()
            for (proposal in incoming) {
                val prev = existingById[proposal.id]
                if (prev == null || prev.state == ProposalState.Pending) {
                    existingById[proposal.id] = proposal
                }
            }
            val merged = existingById.values
                .sortedByDescending { it.createdAtMs }
                .take(MAX_PROPOSALS)
            snapshot = snapshot.copy(proposals = merged)
            persistAndPublishLocked(nowEpochMs)
            merged
        }

    /** Updates one proposal's decision state (`Accepted` / `Dismissed`) and optional cloud-sync flag. */
    suspend fun updateProposalState(
        proposalId: String,
        newState: ProposalState,
        nowEpochMs: Long = clock(),
        decisionSyncedToCloud: Boolean? = null,
    ): ScheduleProposal? = mutex.withLock {
        ensureLoadedLocked(nowEpochMs)
        var updatedItem: ScheduleProposal? = null
        val next = snapshot.proposals.map { p ->
            if (p.id == proposalId) {
                p.copy(
                    state = newState,
                    decisionSyncedToCloud = decisionSyncedToCloud ?: p.decisionSyncedToCloud,
                ).also { updatedItem = it }
            } else {
                p
            }
        }
        if (updatedItem != null) {
            snapshot = snapshot.copy(proposals = next)
            persistAndPublishLocked(nowEpochMs)
        }
        updatedItem
    }

    /** Updates [ScheduleProposal.decisionSyncedToCloud] once Cloud Hermes acknowledges a decision. */
    suspend fun markProposalDecisionSynced(
        proposalId: String,
        synced: Boolean,
        nowEpochMs: Long = clock(),
    ): ScheduleProposal? = mutex.withLock {
        ensureLoadedLocked(nowEpochMs)
        var updatedItem: ScheduleProposal? = null
        val next = snapshot.proposals.map { p ->
            if (p.id == proposalId) {
                p.copy(decisionSyncedToCloud = synced).also { updatedItem = it }
            } else {
                p
            }
        }
        if (updatedItem != null) {
            snapshot = snapshot.copy(proposals = next)
            persistAndPublishLocked(nowEpochMs)
        }
        updatedItem
    }

    /** Records honest notification intake loss (spool overflow markers and quarantined malformed files). */
    suspend fun recordIntakeLoss(
        overflowDelta: Int,
        undeliverableDelta: Int,
        atLeastOverflow: Boolean,
        nowEpochMs: Long = clock(),
    ): IntakeLossReport = mutex.withLock {
        ensureLoadedLocked(nowEpochMs)
        val cur = snapshot.lossReport
        val next = IntakeLossReport(
            overflowCount = (cur.overflowCount + overflowDelta.coerceAtLeast(0)),
            undeliverableCount = (cur.undeliverableCount + undeliverableDelta.coerceAtLeast(0)),
            atLeastOverflow = cur.atLeastOverflow || atLeastOverflow,
        )
        snapshot = snapshot.copy(lossReport = next)
        persistAndPublishLocked(nowEpochMs)
        next
    }

    /** Clears the Loss Honesty Banner after the user explicitly acknowledges it. */
    suspend fun acknowledgeIntakeLoss(nowEpochMs: Long = clock()) = mutex.withLock {
        ensureLoadedLocked(nowEpochMs)
        if (!snapshot.lossReport.hasLoss) return@withLock
        snapshot = snapshot.copy(lossReport = IntakeLossReport())
        persistAndPublishLocked(nowEpochMs)
    }

    /** Stamps the last successful cloud sync time. */
    suspend fun recordCloudSync(nowEpochMs: Long = clock()) = mutex.withLock {
        ensureLoadedLocked(nowEpochMs)
        snapshot = snapshot.copy(lastCloudSyncMs = nowEpochMs)
        persistAndPublishLocked(nowEpochMs)
    }

    private suspend fun ensureLoadedLocked(nowEpochMs: Long) {
        if (loaded) return
        val raw = store.get(STORE_KEY)
        snapshot = if (raw != null) {
            runCatching { HermesJson.decodeFromString(PersistedScheduleSnapshot.serializer(), raw) }
                .getOrElse { PersistedScheduleSnapshot() }
        } else {
            PersistedScheduleSnapshot()
        }
        val localOnlyCaptureIds = snapshot.captures.asSequence().filter { it.localOnly }.map { it.id }.toSet()
        val migratedEvents = snapshot.events.map { ev ->
            if (!ev.localOnly && ev.sourceCaptureId != null && ev.sourceCaptureId in localOnlyCaptureIds) {
                ev.copy(localOnly = true)
            } else {
                ev
            }
        }
        snapshot = snapshot.copy(
            policy = sanitizePolicy(snapshot.policy),
            events = migratedEvents,
            autoAudit = pruneAudit(snapshot.autoAudit, nowEpochMs),
        )
        loaded = true
        _state.value = toPublicState(snapshot, nowEpochMs)
    }

    private suspend fun persistAndPublishLocked(nowEpochMs: Long) {
        val pruned = snapshot.copy(autoAudit = pruneAudit(snapshot.autoAudit, nowEpochMs))
        snapshot = pruned
        val encoded = HermesJson.encodeToString(PersistedScheduleSnapshot.serializer(), pruned)
        store.put(STORE_KEY, encoded)
        _state.value = toPublicState(pruned, nowEpochMs)
    }

    private fun dailyAutoCountLocked(packageName: String, nowEpochMs: Long, tzOffsetMinutes: Int): Int =
        snapshot.autoAudit.count { entry ->
            entry.packageName == packageName &&
                ScheduleCalendarMath.isSameLocalDay(entry.createdAtMs, nowEpochMs, tzOffsetMinutes)
        }

    private fun toPublicState(snap: PersistedScheduleSnapshot, nowEpochMs: Long): ScheduleState {
        val cutoff = nowEpochMs - SEVEN_DAYS_MS
        val counts = linkedMapOf<String, Int>()
        for (entry in snap.autoAudit) {
            if (entry.createdAtMs >= cutoff) {
                counts[entry.packageName] = (counts[entry.packageName] ?: 0) + 1
            }
        }
        return ScheduleState(
            policy = snap.policy,
            events = snap.events,
            proposals = snap.proposals,
            captures = snap.captures,
            lossReport = snap.lossReport,
            sevenDayAutoCounts = counts,
            lastCloudSyncMs = snap.lastCloudSyncMs,
        )
    }

    private fun sanitizePolicy(policy: NotifPolicyConfig): NotifPolicyConfig {
        val cleanAllowed = policy.allowedPackages.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val cleanAuto = policy.autoEventPackages
            .map { it.trim() }
            .filter { pkg ->
                pkg.isNotEmpty() && (policy.captureMode == CaptureMode.All || pkg in cleanAllowed)
            }
            .toSet()
        return policy.copy(
            allowedPackages = cleanAllowed,
            autoEventPackages = cleanAuto,
            batchIntervalMinutes = policy.batchIntervalMinutes.coerceIn(1, 120),
            dailyAutoCapPerApp = policy.dailyAutoCapPerApp.coerceIn(0, 200),
        )
    }

    private fun retainEvents(events: List<ScheduleEvent>, nowEpochMs: Long): List<ScheduleEvent> {
        val pastCutoff = nowEpochMs - EVENT_RETENTION_PAST_MS
        val fresh = events.filter { ev ->
            val endMs = ev.endEpochMs ?: ev.startEpochMs
            val expiredOld = (ev.cancelled || endMs < nowEpochMs) && endMs < pastCutoff
            !expiredOld
        }
        val (activeUpcoming, historicalOrCancelled) = fresh.partition { ev ->
            !ev.cancelled && (ev.endEpochMs ?: ev.startEpochMs) >= nowEpochMs
        }
        val keptUpcoming = activeUpcoming.sortedBy { it.startEpochMs }.take(MAX_EVENTS)
        val remainingSlots = (MAX_EVENTS - keptUpcoming.size).coerceAtLeast(0)
        val keptHistory = if (remainingSlots > 0) {
            historicalOrCancelled.sortedByDescending { it.startEpochMs }.take(remainingSlots)
        } else {
            emptyList()
        }
        return (keptUpcoming + keptHistory).sortedBy { it.startEpochMs }
    }

    private fun pruneAudit(entries: List<AutoEventAuditEntry>, nowEpochMs: Long): List<AutoEventAuditEntry> {
        val cutoff = nowEpochMs - SEVEN_DAYS_MS
        return entries.filter { it.createdAtMs >= cutoff }.takeLast(MAX_AUDIT_ENTRIES)
    }

    companion object {
        const val STORE_KEY = "hermes.twin.schedule.v1"
        const val DEDUP_WINDOW_MS = 10 * 60 * 1000L
        const val SEVEN_DAYS_MS = 7L * 24L * 60L * 60L * 1000L
        const val EVENT_RETENTION_PAST_MS = 30L * 24L * 60L * 60L * 1000L
        const val MAX_CAPTURES = 500
        const val MAX_EVENTS = 500
        const val MAX_PROPOSALS = 200
        private const val MAX_AUDIT_ENTRIES = 2_000

        /** Deterministic 64-bit FNV-1a content hash for 10-minute deduplication across platforms. */
        fun contentHash(packageName: String, title: String, body: String): String {
            val normalized = "${packageName.trim()}\u0000${title.trim()}\u0000${body.trim()}"
            var hash = -3750763034362895579L // 0xcbf29ce484222325UL
            for (ch in normalized) {
                hash = hash xor ch.code.toLong()
                hash *= 1099511628211L // 0x100000001b3UL
            }
            return hash.toULong().toString(16).padStart(16, '0')
        }
    }
}
