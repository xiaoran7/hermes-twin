package dev.hermeskotlin.core.schedule

import dev.hermeskotlin.core.network.HermesJson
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

/** Result returned by cloud `schedule proposals`. */
data class CloudProposalsResult(
    val proposals: List<ScheduleProposal>,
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
    val ok: Boolean = true,
    val error: String? = null,
)

/**
 * Cloud transport contract matching `cloud/hermes-phone-twin/phone_twin/schedule_tools.py`
 * (`/herald-push schedule intake|snapshot|proposals|decide <json>`).
 */
interface ScheduleCloudTransport {
    suspend fun sendIntake(captures: List<NotificationCapture>): CloudIntakeResult
    suspend fun syncUpcomingSnapshot(events: List<ScheduleEvent>, tzOffsetMinutes: Int = 480): Int
    suspend fun fetchProposals(status: String = "pending_confirmation"): List<ScheduleProposal>
    suspend fun fetchProposalsResult(status: String = "pending_confirmation"): CloudProposalsResult =
        CloudProposalsResult(proposals = fetchProposals(status), ok = true)
    suspend fun sendDecision(proposalId: String, accepted: Boolean): Boolean
}

/** Safe default offline transport when no gateway bridge is wired. */
object NoOpScheduleCloudTransport : ScheduleCloudTransport {
    override suspend fun sendIntake(captures: List<NotificationCapture>) =
        CloudIntakeResult(0, 0, ok = false, error = "no cloud transport")
    override suspend fun syncUpcomingSnapshot(events: List<ScheduleEvent>, tzOffsetMinutes: Int) = -1
    override suspend fun fetchProposals(status: String): List<ScheduleProposal> = emptyList()
    override suspend fun fetchProposalsResult(status: String): CloudProposalsResult =
        CloudProposalsResult(emptyList(), ok = false, error = "no cloud transport")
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
        val error: String? = null,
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
        // Hard privacy gate: localOnly events MUST NEVER be serialized onto the wire.
        val shareable = events.filter { !it.cancelled && !it.localOnly }
        val payload = buildJsonObject {
            put("device_id", deviceIdProvider())
            put("key", deviceKeyProvider())
            put(
                "events",
                JsonArray(
                    shareable.map { ev ->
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

    override suspend fun fetchProposals(status: String): List<ScheduleProposal> =
        fetchProposalsResult(status).proposals

    override suspend fun fetchProposalsResult(status: String): CloudProposalsResult {
        val payload = buildJsonObject {
            put("device_id", deviceIdProvider())
            put("key", deviceKeyProvider())
            put("status", status)
        }
        val raw = dispatchScheduleCommand("proposals $payload")
            ?: return CloudProposalsResult(emptyList(), ok = false, error = "schedule transport unavailable")
        val reply = runCatching { HermesJson.decodeFromString(ProposalsReply.serializer(), raw) }.getOrNull()
            ?: return CloudProposalsResult(emptyList(), ok = false, error = "invalid proposals response JSON")
        if (!reply.ok) {
            return CloudProposalsResult(emptyList(), ok = false, error = reply.error ?: "cloud proposals failed")
        }
        val parsed = reply.proposals.mapNotNull { wire ->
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
        return CloudProposalsResult(proposals = parsed, ok = true)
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
