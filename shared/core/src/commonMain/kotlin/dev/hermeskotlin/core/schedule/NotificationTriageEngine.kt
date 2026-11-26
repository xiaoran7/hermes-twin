package dev.hermeskotlin.core.schedule

import dev.hermeskotlin.core.network.HermesJson
import io.ktor.util.date.getTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Result returned by cloud `schedule intake`. */
data class CloudIntakeResult(
    val added: Int,
    val rejected: Int,
    val ok: Boolean = true,
    val error: String? = null,
)

/** Summary of a local offline queue processing pass. */
data class LocalTriageReport(
    val processed: Int,
    val eventsCreated: Int,
    val needsReview: Int,
    val cloudCandidates: List<NotificationCapture>,
)

/** Summary of a cloud synchronization pass with Hermes `phone_schedule`. */
data class CloudSyncReport(
    val uploaded: Int,
    val rejectedByCloud: Int,
    val snapshotSynced: Int,
    val proposalsFetched: Int,
    val skippedBecauseDisabled: Boolean = false,
)

/**
 * Cloud transport contract matching `cloud/hermes-phone-twin/phone_twin/schedule_tools.py`
 * (`/herald-push schedule intake|snapshot|proposals|decide <json>`).
 */
interface ScheduleCloudTransport {
    suspend fun sendIntake(captures: List<NotificationCapture>): CloudIntakeResult
    suspend fun syncUpcomingSnapshot(events: List<ScheduleEvent>, tzOffsetMinutes: Int = 480): Int
    suspend fun fetchProposals(status: String = "pending_confirmation"): List<ScheduleProposal>
    suspend fun sendDecision(proposalId: String, accepted: Boolean): Boolean
}

/** Safe default offline transport when no gateway bridge is wired. */
object NoOpScheduleCloudTransport : ScheduleCloudTransport {
    override suspend fun sendIntake(captures: List<NotificationCapture>) =
        CloudIntakeResult(0, 0, ok = false, error = "no cloud transport")
    override suspend fun syncUpcomingSnapshot(events: List<ScheduleEvent>, tzOffsetMinutes: Int) = -1
    override suspend fun fetchProposals(status: String): List<ScheduleProposal> = emptyList()
    override suspend fun sendDecision(proposalId: String, accepted: Boolean): Boolean = false
}

/**
 * Concrete `/herald-push schedule <op> <json>` wire codec & transport implementing
 * [ScheduleCloudTransport] with 100% fidelity to `schedule_tools.py`.
 *
 * [dispatchScheduleCommand] receives the sub-argument after `schedule ` (e.g. `"intake {...}"`)
 * and returns the raw JSON output printed by the plugin, or `null` if unavailable.
 */
class CommandScheduleCloudTransport(
    private val deviceIdProvider: suspend () -> String,
    private val deviceKeyProvider: suspend () -> String,
    private val dispatchScheduleCommand: suspend (String) -> String?,
) : ScheduleCloudTransport {

    @Serializable
    private data class IntakeReply(
        val ok: Boolean = false,
        val added: Int = 0,
        val rejected: Int = 0,
        val error: String? = null,
    )

    @Serializable
    private data class SnapshotReply(
        val ok: Boolean = false,
        val count: Int = 0,
    )

    @Serializable
    private data class WireProposal(
        @SerialName("proposal_id") val proposalId: String = "",
        val kind: String = "",
        val title: String = "",
        @SerialName("start_iso") val startIso: String = "",
        @SerialName("end_iso") val endIso: String? = null,
        @SerialName("original_event_id") val originalEventId: String? = null,
        val confidence: Double = 0.0,
        val reason: String = "",
        @SerialName("source_capture_id") val sourceCaptureId: String? = null,
        val status: String = "pending_confirmation",
        @SerialName("created_at") val createdAt: Long = 0L,
    )

    @Serializable
    private data class ProposalsReply(
        val ok: Boolean = false,
        val proposals: List<WireProposal> = emptyList(),
    )

    @Serializable
    private data class DecideReply(
        val ok: Boolean = false,
    )

    override suspend fun sendIntake(captures: List<NotificationCapture>): CloudIntakeResult {
        // Hard privacy gate: localOnly captures MUST NEVER be serialized onto the wire.
        val permitted = captures.filter { !it.localOnly }
        if (permitted.isEmpty()) return CloudIntakeResult(0, 0, ok = true)
        val payload = buildJsonObject {
            put("device_id", deviceIdProvider())
            put("key", deviceKeyProvider())
            put(
                "captures",
                JsonArray(
                    permitted.map { cap ->
                        buildJsonObject {
                            put("capture_id", cap.id)
                            put("app", cap.packageName)
                            put("sender", cap.appLabel.ifBlank { cap.packageName })
                            put("title", cap.title.take(NotificationTriageEngine.MAX_FIELD_CHARS))
                            put("body", cap.body.take(NotificationTriageEngine.MAX_FIELD_CHARS))
                            put("urgent", cap.lane == CaptureLane.Urgent)
                            put("posted_at", cap.postedAtMs / 1000L)
                            put("user_permitted", true)
                            put("local_only", false)
                        }
                    },
                ),
            )
        }
        val raw = dispatchScheduleCommand("intake $payload")
            ?: return CloudIntakeResult(0, 0, ok = false, error = "schedule transport unavailable")
        val reply = runCatching { HermesJson.decodeFromString(IntakeReply.serializer(), raw) }.getOrNull()
            ?: return CloudIntakeResult(0, 0, ok = false, error = "invalid intake response JSON")
        return if (reply.ok) {
            CloudIntakeResult(reply.added, reply.rejected, ok = true)
        } else {
            CloudIntakeResult(reply.added, reply.rejected, ok = false, error = reply.error ?: "cloud intake failed")
        }
    }

    override suspend fun syncUpcomingSnapshot(events: List<ScheduleEvent>, tzOffsetMinutes: Int): Int {
        val payload = buildJsonObject {
            put("device_id", deviceIdProvider())
            put("key", deviceKeyProvider())
            put(
                "events",
                JsonArray(
                    events.filter { !it.cancelled }.map { ev ->
                        buildJsonObject {
                            put("event_id", ev.id)
                            put("title", ev.title.take(200))
                            put("start_iso", ScheduleCalendarMath.formatIso(ev.startEpochMs, tzOffsetMinutes))
                            if (ev.endEpochMs != null) {
                                put("end_iso", ScheduleCalendarMath.formatIso(ev.endEpochMs, tzOffsetMinutes))
                            }
                            if (ev.notes.isNotBlank()) {
                                put("location", ev.notes.take(200))
                            }
                        }
                    },
                ),
            )
        }
        val raw = dispatchScheduleCommand("snapshot $payload") ?: return -1
        val reply = runCatching { HermesJson.decodeFromString(SnapshotReply.serializer(), raw) }.getOrNull()
        return if (reply?.ok == true) reply.count.coerceAtLeast(0) else -1
    }

    override suspend fun fetchProposals(status: String): List<ScheduleProposal> {
        val payload = buildJsonObject {
            put("device_id", deviceIdProvider())
            put("key", deviceKeyProvider())
            put("status", status)
        }
        val raw = dispatchScheduleCommand("proposals $payload") ?: return emptyList()
        val reply = runCatching { HermesJson.decodeFromString(ProposalsReply.serializer(), raw) }.getOrNull()
            ?: return emptyList()
        if (!reply.ok) return emptyList()
        return reply.proposals.mapNotNull { wire ->
            val kind = ProposalKind.fromWire(wire.kind) ?: return@mapNotNull null
            if (wire.proposalId.isBlank() || wire.title.isBlank() || wire.startIso.isBlank()) return@mapNotNull null
            val createdMs = if (wire.createdAt in 1L..9_999_999_999L) wire.createdAt * 1000L else wire.createdAt
            ScheduleProposal(
                id = wire.proposalId,
                kind = kind,
                title = wire.title,
                startIso = wire.startIso,
                endIso = wire.endIso?.takeIf { it.isNotBlank() },
                originalEventId = wire.originalEventId?.takeIf { it.isNotBlank() },
                confidence = wire.confidence.coerceIn(0.0, 1.0),
                reason = wire.reason,
                sourceCaptureId = wire.sourceCaptureId?.takeIf { it.isNotBlank() },
                state = ProposalState.fromWire(wire.status),
                createdAtMs = createdMs,
            )
        }
    }

    override suspend fun sendDecision(proposalId: String, accepted: Boolean): Boolean {
        val payload = buildJsonObject {
            put("device_id", deviceIdProvider())
            put("key", deviceKeyProvider())
            put("proposal_id", proposalId)
            put("decision", if (accepted) "approved" else "dismissed")
        }
        val raw = dispatchScheduleCommand("decide $payload") ?: return false
        return runCatching { HermesJson.decodeFromString(DecideReply.serializer(), raw) }.getOrNull()?.ok == true
    }
}

/**
 * Dual-lane local + optional cloud notification triage engine.
 *
 * Enforces all Solum privacy & safety invariants:
 * 1. Immutable [NotificationCapture.localOnly] provenance stamped at intake time.
 * 2. Offline [DeterministicScheduleExtractor] runs before any cloud upload.
 * 3. Split consent (`allowedPackages` vs `autoEventPackages`) + daily per-app auto-create cap.
 * 4. Cloud proposals NEVER mutate local [ScheduleEvent]s or alarms until explicit user confirm.
 */
class NotificationTriageEngine(
    private val repository: ScheduleRepository,
    private val cloudTransport: ScheduleCloudTransport = NoOpScheduleCloudTransport,
    private val clock: () -> Long = { getTimeMillis() },
) {
    private val idMutex = Mutex()
    private val triageMutex = Mutex()
    private var idSeq = 0L

    /**
     * Ingests one notification into the local ledger with dual-lane routing, filtering,
     * 10-minute content-hash deduplication, and immutable [NotificationCapture.localOnly] stamping.
     */
    suspend fun captureNotification(
        packageName: String,
        title: String,
        body: String,
        postedAtMs: Long,
        nowEpochMs: Long = clock(),
        appLabel: String = "",
        captureId: String? = null,
        spooledLocalOnly: Boolean? = null,
    ): NotificationCapture {
        val state = repository.load()
        val policy = state.policy
        val cleanPkg = packageName.trim()
        val cleanTitle = clampField(title)
        val cleanBody = clampField(body)
        val combined = "$cleanTitle\n$cleanBody"
        val lane = classifyLane(combined, policy.urgentKeywords)
        val hash = ScheduleRepository.contentHash(cleanPkg, cleanTitle, cleanBody)
        val id = captureId?.takeIf { it.isNotBlank() } ?: nextId("cap", nowEpochMs)

        // Idempotent replay protection when a spool file is re-read after a mid-drain crash.
        if (!captureId.isNullOrBlank()) {
            state.captures.firstOrNull { it.id == id }?.let { return it }
        }

        // Stamp privacy provenance AT CAPTURE TIME so future cloud opt-in never backfills old captures.
        val stampedLocalOnly = (spooledLocalOnly == true) || !policy.cloudTriageEnabled
        val effectivePostedAtMs = if (postedAtMs > 0L) postedAtMs else nowEpochMs

        val (initialState, reason) = when {
            !policy.isCaptureAllowed(cleanPkg) ->
                CaptureState.Filtered to "该应用未开启通知读取授权"
            matchesFilterPattern(combined, policy.filterPatterns) ->
                CaptureState.Filtered to "命中噪声过滤规则（验证码/营销等）"
            repository.isDuplicateContent(hash, effectivePostedAtMs) ->
                CaptureState.Deduplicated to "10 分钟内相同内容已去重"
            else ->
                CaptureState.Queued to ""
        }

        val capture = NotificationCapture(
            id = id,
            packageName = cleanPkg,
            appLabel = appLabel.trim(),
            title = cleanTitle,
            body = cleanBody,
            postedAtMs = effectivePostedAtMs,
            capturedAtMs = nowEpochMs,
            lane = lane,
            state = initialState,
            localOnly = stampedLocalOnly,
            contentHash = hash,
            statusReason = reason,
        )
        return repository.recordCapture(capture)
    }

    /**
     * Runs [DeterministicScheduleExtractor] over every `Queued` capture in chronological order.
     * Auto-creates local [ScheduleEvent]s (and syncs OS alarms) ONLY when split consent AND the
     * daily per-app rate cap allow it, and never auto-creates events strictly in the past.
     */
    suspend fun processLocalQueue(
        nowEpochMs: Long = clock(),
        tzOffsetMinutes: Int = 480,
    ): LocalTriageReport = triageMutex.withLock {
        val snapshot = repository.load()
        val policy = snapshot.policy
        val queued = snapshot.captures
            .filter { it.state == CaptureState.Queued }
            .sortedBy { it.capturedAtMs }

        var processed = 0
        var eventsCreated = 0
        var needsReview = 0
        val cloudCandidates = mutableListOf<NotificationCapture>()

        for (capture in queued) {
            processed++
            val refMs = capture.postedAtMs.takeIf { it > 0L } ?: nowEpochMs
            val extracted = DeterministicScheduleExtractor.extract(
                title = capture.title,
                body = capture.body,
                nowEpochMs = refMs,
                tzOffsetMinutes = tzOffsetMinutes,
            )

            if (extracted != null) {
                when {
                    extracted.startEpochMs < nowEpochMs -> {
                        repository.updateCapture(capture.id, nowEpochMs) {
                            it.copy(
                                state = CaptureState.NeedsReview,
                                statusReason = "时间已过去，请确认是否仍需记录",
                            )
                        }
                        needsReview++
                    }
                    !policy.isAutoEventAllowed(capture.packageName) -> {
                        repository.updateCapture(capture.id, nowEpochMs) {
                            it.copy(
                                state = CaptureState.NeedsReview,
                                statusReason = "已离线识别「${extracted.title}」，该应用未开启自动建日程权限，请手动确认",
                            )
                        }
                        needsReview++
                    }
                    !repository.canAutoCreateEvent(capture.packageName, nowEpochMs, tzOffsetMinutes) -> {
                        repository.updateCapture(capture.id, nowEpochMs) {
                            it.copy(
                                state = CaptureState.NeedsReview,
                                statusReason = "已达该应用今日自动建日程上限（${policy.dailyAutoCapPerApp} 条/日），请手动确认",
                            )
                        }
                        needsReview++
                    }
                    else -> {
                        val eventId = nextId("evt", nowEpochMs)
                        val notes = buildString {
                            if (capture.appLabel.isNotBlank()) append("来源：${capture.appLabel}")
                            else append("来源：${capture.packageName}")
                            if (capture.body.isNotBlank()) {
                                append("\n")
                                append(capture.body.take(240))
                            }
                        }
                        val event = ScheduleEvent(
                            id = eventId,
                            title = extracted.title,
                            startEpochMs = extracted.startEpochMs,
                            endEpochMs = extracted.endEpochMs,
                            leadMinutes = extracted.leadMinutes,
                            sourcePackage = capture.packageName,
                            sourceCaptureId = capture.id,
                            notes = notes,
                            cancelled = false,
                        )
                        repository.upsertEvent(event, autoCreatedByPackage = capture.packageName, nowEpochMs = nowEpochMs)
                        repository.updateCapture(capture.id, nowEpochMs) {
                            it.copy(
                                state = CaptureState.EventCreated,
                                createdEventId = eventId,
                                statusReason = "离线解析已自动创建日程并同步闹钟",
                            )
                        }
                        eventsCreated++
                    }
                }
            } else {
                val eligibleForCloud = !capture.localOnly && policy.cloudTriageEnabled
                val reason = if (eligibleForCloud) {
                    "时间表达不够明确，等待云端 Hermes 语义分诊"
                } else if (capture.localOnly) {
                    "时间表达不够明确（仅本地隐私标记，不会上传云端）"
                } else {
                    "时间表达不够明确，请手动转为日程或忽略"
                }
                val updated = repository.updateCapture(capture.id, nowEpochMs) {
                    it.copy(state = CaptureState.NeedsReview, statusReason = reason)
                }
                if (eligibleForCloud && updated != null) {
                    cloudCandidates += updated
                }
                needsReview++
            }
        }

        LocalTriageReport(
            processed = processed,
            eventsCreated = eventsCreated,
            needsReview = needsReview,
            cloudCandidates = cloudCandidates,
        )
    }

    /**
     * Synchronizes ONLY `!capture.localOnly` pending captures and upcoming event snapshots with
     * Cloud Hermes (chunked under cloud payload caps), retries unsynced human decisions, then
     * pulls `ScheduleProposal`s into local confirmation state (NEVER auto-applying).
     */
    suspend fun syncWithCloud(
        nowEpochMs: Long = clock(),
        tzOffsetMinutes: Int = 480,
    ): CloudSyncReport = triageMutex.withLock {
        val state = repository.load()
        if (!state.policy.cloudTriageEnabled) {
            return@withLock CloudSyncReport(
                uploaded = 0,
                rejectedByCloud = 0,
                snapshotSynced = 0,
                proposalsFetched = 0,
                skippedBecauseDisabled = true,
            )
        }

        var anySuccess = false

        // Retry offline human decisions before fetching pending proposals so cloud converges.
        val unsyncedDecisions = state.proposals.filter {
            it.state != ProposalState.Pending && !it.decisionSyncedToCloud
        }
        for (prop in unsyncedDecisions) {
            val accepted = prop.state == ProposalState.Accepted
            if (notifyCloudDecisionBestEffort(enabled = true, proposalId = prop.id, accepted = accepted)) {
                anySuccess = true
                repository.markProposalDecisionSynced(prop.id, synced = true, nowEpochMs = nowEpochMs)
            }
        }

        val uploadable = state.captures
            .filter { cap ->
                !cap.localOnly &&
                    !cap.cloudSubmitted &&
                    (cap.state == CaptureState.Queued || cap.state == CaptureState.NeedsReview)
            }
            .sortedBy { it.capturedAtMs }

        var uploaded = 0
        var rejected = 0
        for (chunk in chunkCapturesForWire(uploadable)) {
            val chunkResult = cloudTransport.sendIntake(chunk)
            if (!chunkResult.ok) break
            anySuccess = true
            uploaded += chunkResult.added
            rejected += chunkResult.rejected
            for (cap in chunk) {
                repository.updateCapture(cap.id, nowEpochMs) {
                    it.copy(
                        cloudSubmitted = true,
                        statusReason = if (it.statusReason.isBlank()) "已提交云端 Hermes 语义分诊" else it.statusReason,
                    )
                }
            }
        }

        val upcoming = state.events
            .filter { ev ->
                !ev.cancelled && (ev.endEpochMs ?: ev.startEpochMs) >= nowEpochMs - ScheduleCalendarMath.MILLIS_PER_HOUR
            }
            .sortedBy { it.startEpochMs }
        val boundedUpcoming = capUpcomingEventsForWire(upcoming)
        val rawSnapshot = cloudTransport.syncUpcomingSnapshot(boundedUpcoming, tzOffsetMinutes)
        if (rawSnapshot >= 0) anySuccess = true
        val snapshotSynced = rawSnapshot.coerceAtLeast(0)

        val proposals = cloudTransport.fetchProposals("pending_confirmation")
        if (proposals.isNotEmpty()) {
            anySuccess = true
            repository.upsertProposals(proposals, nowEpochMs)
        }
        if (anySuccess) {
            repository.recordCloudSync(nowEpochMs)
        }

        CloudSyncReport(
            uploaded = uploaded,
            rejectedByCloud = rejected,
            snapshotSynced = snapshotSynced,
            proposalsFetched = proposals.size,
        )
    }

    /**
     * Applies an explicit human Confirm or Dismiss decision to a [ScheduleProposal].
     * Local [ScheduleEvent]s and OS alarms are mutated ONLY when [accept] is `true`.
     */
    suspend fun decideProposal(
        proposalId: String,
        accept: Boolean,
        nowEpochMs: Long = clock(),
        tzOffsetMinutes: Int = 480,
    ): ScheduleProposal? {
        val state = repository.load()
        val proposal = state.proposals.firstOrNull { it.id == proposalId } ?: return null
        if (proposal.state != ProposalState.Pending) return proposal

        if (!accept) {
            val dismissed = repository.updateProposalState(
                proposalId = proposalId,
                newState = ProposalState.Dismissed,
                nowEpochMs = nowEpochMs,
                decisionSyncedToCloud = false,
            )
            proposal.sourceCaptureId?.let { srcId ->
                repository.updateCapture(srcId, nowEpochMs) {
                    it.copy(state = CaptureState.Resolved, statusReason = "云端提议已忽略")
                }
            }
            val synced = notifyCloudDecisionBestEffort(state.policy.cloudTriageEnabled, proposalId, accepted = false)
            return if (synced) {
                repository.markProposalDecisionSynced(proposalId, synced = true, nowEpochMs = nowEpochMs)
            } else {
                dismissed
            }
        }

        val startMs = ScheduleCalendarMath.parseIsoToEpochMs(proposal.startIso, tzOffsetMinutes)
        val endMs = proposal.endIso?.let { ScheduleCalendarMath.parseIsoToEpochMs(it, tzOffsetMinutes) }
        var appliedEventId: String? = null

        when (proposal.kind) {
            ProposalKind.Create, ProposalKind.Todo -> {
                val resolvedStart = startMs ?: nextDefaultStartMs(nowEpochMs)
                val eventId = nextId("evt", nowEpochMs)
                val event = ScheduleEvent(
                    id = eventId,
                    title = proposal.title,
                    startEpochMs = resolvedStart,
                    endEpochMs = endMs?.takeIf { it > resolvedStart },
                    leadMinutes = 15,
                    sourcePackage = state.captures.firstOrNull { it.id == proposal.sourceCaptureId }?.packageName,
                    sourceCaptureId = proposal.sourceCaptureId,
                    notes = proposal.reason,
                    cancelled = false,
                )
                repository.upsertEvent(event, nowEpochMs = nowEpochMs)
                appliedEventId = eventId
            }
            ProposalKind.Reschedule -> {
                val targetId = proposal.originalEventId ?: nextId("evt", nowEpochMs)
                val existing = state.events.firstOrNull { it.id == targetId }
                val resolvedStart = startMs ?: existing?.startEpochMs ?: nextDefaultStartMs(nowEpochMs)
                val updated = ScheduleEvent(
                    id = targetId,
                    title = proposal.title.ifBlank { existing?.title ?: "改期日程" },
                    startEpochMs = resolvedStart,
                    endEpochMs = endMs?.takeIf { it > resolvedStart },
                    leadMinutes = existing?.leadMinutes ?: 15,
                    sourcePackage = existing?.sourcePackage,
                    sourceCaptureId = proposal.sourceCaptureId ?: existing?.sourceCaptureId,
                    notes = proposal.reason.ifBlank { existing?.notes.orEmpty() },
                    cancelled = false,
                )
                repository.upsertEvent(updated, nowEpochMs = nowEpochMs)
                appliedEventId = targetId
            }
            ProposalKind.Cancel -> {
                val targetId = proposal.originalEventId
                if (!targetId.isNullOrBlank()) {
                    repository.cancelEvent(targetId, nowEpochMs)
                    appliedEventId = targetId
                }
            }
        }

        val accepted = repository.updateProposalState(
            proposalId = proposalId,
            newState = ProposalState.Accepted,
            nowEpochMs = nowEpochMs,
            decisionSyncedToCloud = false,
        )
        proposal.sourceCaptureId?.let { srcId ->
            repository.updateCapture(srcId, nowEpochMs) {
                it.copy(
                    state = CaptureState.Resolved,
                    createdEventId = appliedEventId ?: it.createdEventId,
                    statusReason = "已确认云端提议并同步至本地日程",
                )
            }
        }
        val synced = notifyCloudDecisionBestEffort(state.policy.cloudTriageEnabled, proposalId, accepted = true)
        return if (synced) {
            repository.markProposalDecisionSynced(proposalId, synced = true, nowEpochMs = nowEpochMs)
        } else {
            accepted
        }
    }

    /** Manually promotes a ledger capture into a local [ScheduleEvent] with OS alarm sync. */
    suspend fun promoteCaptureToEvent(
        captureId: String,
        nowEpochMs: Long = clock(),
        tzOffsetMinutes: Int = 480,
    ): ScheduleEvent? {
        val state = repository.load()
        val capture = state.captures.firstOrNull { it.id == captureId } ?: return null
        val extracted = DeterministicScheduleExtractor.extract(
            title = capture.title,
            body = capture.body,
            nowEpochMs = capture.postedAtMs.takeIf { it > 0L } ?: nowEpochMs,
            tzOffsetMinutes = tzOffsetMinutes,
        )
        val eventId = nextId("evt", nowEpochMs)
        val event = ScheduleEvent(
            id = eventId,
            title = extracted?.title ?: capture.title.ifBlank { capture.body.take(40) }.ifBlank { "通知日程" },
            startEpochMs = extracted?.startEpochMs ?: nextDefaultStartMs(nowEpochMs),
            endEpochMs = extracted?.endEpochMs,
            leadMinutes = extracted?.leadMinutes ?: 15,
            sourcePackage = capture.packageName,
            sourceCaptureId = capture.id,
            notes = capture.body.take(240),
            cancelled = false,
        )
        repository.upsertEvent(event, nowEpochMs = nowEpochMs)
        repository.updateCapture(capture.id, nowEpochMs) {
            it.copy(
                state = CaptureState.EventCreated,
                createdEventId = eventId,
                statusReason = "已由用户手动转为日程",
            )
        }
        return event
    }

    private suspend fun notifyCloudDecisionBestEffort(enabled: Boolean, proposalId: String, accepted: Boolean): Boolean {
        if (!enabled) return false
        return try {
            cloudTransport.sendDecision(proposalId, accepted)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Local confirmation is authoritative; cloud notification failure must not undo local state.
            false
        }
    }

    private suspend fun nextId(prefix: String, nowEpochMs: Long): String = idMutex.withLock {
        idSeq += 1L
        "$prefix-$nowEpochMs-$idSeq"
    }

    private fun nextDefaultStartMs(nowEpochMs: Long): Long {
        val base = nowEpochMs + 30 * ScheduleCalendarMath.MILLIS_PER_MINUTE
        val hourMs = ScheduleCalendarMath.MILLIS_PER_HOUR
        return ((base + hourMs - 1L) / hourMs) * hourMs
    }

    companion object {
        const val MAX_FIELD_CHARS = 2_000
        const val MAX_INTAKE_CHUNK_ITEMS = 50
        const val MAX_SNAPSHOT_ITEMS = 250
        const val MAX_WIRE_PAYLOAD_CHARS = 45_000
        private const val WIRE_ENVELOPE_OVERHEAD_CHARS = 512

        internal fun chunkCapturesForWire(captures: List<NotificationCapture>): List<List<NotificationCapture>> {
            if (captures.isEmpty()) return emptyList()
            val chunks = mutableListOf<List<NotificationCapture>>()
            var current = mutableListOf<NotificationCapture>()
            var currentChars = WIRE_ENVELOPE_OVERHEAD_CHARS
            for (cap in captures) {
                val itemChars = estimateCaptureWireChars(cap)
                if (current.isNotEmpty() &&
                    (current.size >= MAX_INTAKE_CHUNK_ITEMS || currentChars + itemChars > MAX_WIRE_PAYLOAD_CHARS)
                ) {
                    chunks += current
                    current = mutableListOf()
                    currentChars = WIRE_ENVELOPE_OVERHEAD_CHARS
                }
                current += cap
                currentChars += itemChars
            }
            if (current.isNotEmpty()) chunks += current
            return chunks
        }

        internal fun capUpcomingEventsForWire(events: List<ScheduleEvent>): List<ScheduleEvent> {
            if (events.isEmpty()) return emptyList()
            val bounded = mutableListOf<ScheduleEvent>()
            var totalChars = WIRE_ENVELOPE_OVERHEAD_CHARS
            for (ev in events) {
                if (bounded.size >= MAX_SNAPSHOT_ITEMS) break
                val itemChars = estimateEventWireChars(ev)
                if (bounded.isNotEmpty() && totalChars + itemChars > MAX_WIRE_PAYLOAD_CHARS) break
                bounded += ev
                totalChars += itemChars
            }
            return bounded
        }

        private fun estimateCaptureWireChars(cap: NotificationCapture): Int {
            val sender = cap.appLabel.ifBlank { cap.packageName }
            return 220 +
                escapedJsonChars(cap.id) +
                escapedJsonChars(cap.packageName) +
                escapedJsonChars(sender) +
                escapedJsonChars(cap.title.take(MAX_FIELD_CHARS)) +
                escapedJsonChars(cap.body.take(MAX_FIELD_CHARS))
        }

        private fun estimateEventWireChars(ev: ScheduleEvent): Int =
            200 +
                escapedJsonChars(ev.id) +
                escapedJsonChars(ev.title.take(200)) +
                escapedJsonChars(ev.notes.take(200))

        private fun escapedJsonChars(s: String): Int {
            var count = 0
            for (ch in s) {
                count += when {
                    ch == '"' || ch == '\\' || ch == '\n' || ch == '\r' || ch == '\t' -> 2
                    ch.code < 0x20 -> 6
                    else -> 1
                }
            }
            return count
        }

        fun clampField(value: String): String {
            val trimmed = value.trim()
            return if (trimmed.length <= MAX_FIELD_CHARS) {
                trimmed
            } else {
                trimmed.substring(0, MAX_FIELD_CHARS) + "…（已截断）"
            }
        }

        fun classifyLane(text: String, urgentKeywords: List<String>): CaptureLane {
            if (text.isBlank() || urgentKeywords.isEmpty()) return CaptureLane.Batch
            val lower = text.lowercase()
            return if (urgentKeywords.any { kw -> kw.isNotBlank() && kw.lowercase() in lower }) {
                CaptureLane.Urgent
            } else {
                CaptureLane.Batch
            }
        }

        fun matchesFilterPattern(text: String, filterPatterns: List<String>): Boolean {
            if (text.isBlank() || filterPatterns.isEmpty()) return false
            val lower = text.lowercase()
            return filterPatterns.any { pat -> pat.isNotBlank() && pat.lowercase() in lower }
        }
    }
}
