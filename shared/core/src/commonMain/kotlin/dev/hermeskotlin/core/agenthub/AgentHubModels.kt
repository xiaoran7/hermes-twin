package dev.hermeskotlin.core.agenthub

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/** Default interval between single-flight session snapshot polls (seconds). */
const val DEFAULT_AGENTHUB_POLL_INTERVAL_SECONDS = 25

/** Minimum and maximum supported polling interval (seconds). */
const val MIN_AGENTHUB_POLL_INTERVAL_SECONDS = 5
const val MAX_AGENTHUB_POLL_INTERVAL_SECONDS = 300

/** Separator used by AgentHub tool payloads between command/diff text and execution output. */
const val AGENTHUB_TOOL_RESULT_SEPARATOR = "\n\n〔结果〕\n"

/**
 * Persisted AgentHub gateway connection configuration.
 * Secrets ([bearerToken], [sessionCookie], [cfClientSecret]) live in Kyllene's Keystore-encrypted KeyValueStore.
 */
@Serializable
data class AgentHubConfig(
    @SerialName("base_url") val baseUrl: String = "",
    @SerialName("bearer_token") val bearerToken: String = "",
    @SerialName("cf_client_id") val cfClientId: String = "",
    @SerialName("cf_client_secret") val cfClientSecret: String = "",
    @SerialName("poll_interval_seconds") val pollIntervalSeconds: Int = DEFAULT_AGENTHUB_POLL_INTERVAL_SECONDS,
    @SerialName("session_cookie") val sessionCookie: String = "",
    @SerialName("account_email") val accountEmail: String = "",
) {
    val isConfigured: Boolean
        get() = runCatching { validateAgentHubEndpoint(baseUrl) }.isSuccess &&
            (sessionCookie.isNotBlank() || bearerToken.isNotBlank())

    val hasSessionCookie: Boolean
        get() = sessionCookie.isNotBlank()

    val hasCloudflareAccess: Boolean
        get() = cfClientId.isNotBlank() && cfClientSecret.isNotBlank()

    /** Trims whitespace and trailing slashes, and clamps [pollIntervalSeconds] into safe bounds. */
    fun sanitized(): AgentHubConfig = copy(
        baseUrl = baseUrl.trim().trimEnd('/'),
        bearerToken = bearerToken.trim(),
        cfClientId = cfClientId.trim(),
        cfClientSecret = cfClientSecret.trim(),
        pollIntervalSeconds = pollIntervalSeconds.coerceIn(
            MIN_AGENTHUB_POLL_INTERVAL_SECONDS,
            MAX_AGENTHUB_POLL_INTERVAL_SECONDS,
        ),
        sessionCookie = sessionCookie.trim(),
        accountEmail = accountEmail.trim(),
    )
}

/** Provider filter options exposed in the workstations UI. */
enum class AgentHubProviderFilter(val label: String) {
    All("All"),
    Hermes("Hermes"),
    Codex("Codex"),
    Claude("Claude"),
    Antigravity("Antigravity");

    fun matches(provider: String): Boolean {
        if (this == All) return true
        val normalized = provider.trim().lowercase()
        return when (this) {
            All -> true
            Hermes -> normalized.contains("hermes")
            Codex -> normalized.contains("codex") || normalized.contains("openai")
            Claude -> normalized.contains("claude")
            Antigravity -> normalized.contains("antigravity") || normalized.contains("agy")
        }
    }
}

/** Compact pending-approval or pending-question summary attached to a runner hello or session payload. */
@Serializable
data class AgentHubPendingApproval(
    @SerialName("request_id") val requestId: String = "",
    val kind: String = "approval",
    val title: String = "",
    val detail: String = "",
    val command: String? = null,
    val options: List<String> = emptyList(),
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("hub_session_id") val hubSessionId: String? = null,
)

/** A remote workstation/runner registered with AgentHub Gateway. */
@Serializable
data class AgentHubRunner(
    @SerialName("runner_id") val runnerId: String,
    @SerialName("host_name") val hostName: String,
    val online: Boolean = false,
    val platform: String = "",
    val providers: List<String> = emptyList(),
    @SerialName("last_seen_at") val lastSeenAt: String? = null,
    @SerialName("host_generation") val hostGeneration: Long = 0L,
    @SerialName("pending_approvals") val pendingApprovals: List<AgentHubPendingApproval> = emptyList(),
    @SerialName("pending_questions") val pendingQuestions: List<AgentHubPendingApproval> = emptyList(),
) {
    val displayName: String get() = hostName.ifBlank { runnerId }
}

/** A remote agent session running on a connected AgentHub workstation. */
@Serializable
data class AgentHubSession(
    @SerialName("runner_id") val runnerId: String,
    @SerialName("hub_session_id") val hubSessionId: String,
    val provider: String = "",
    val title: String = "",
    @SerialName("workspace_display") val workspaceDisplay: String = "",
    val status: String = "idle",
    @SerialName("control_state") val controlState: String = "",
    val model: String = "",
    @SerialName("updated_at") val updatedAt: String? = null,
    @SerialName("pending_approval") val pendingApproval: AgentHubPendingApproval? = null,
    @SerialName("host_generation") val hostGeneration: Long = 0L,
    @SerialName("control_connected") val controlConnected: Boolean? = null,
) {
    val key: String get() = "$runnerId/$hubSessionId"

    val displayTitle: String
        get() = title.ifBlank { workspaceDisplay.ifBlank { hubSessionId } }

    val hasPendingApproval: Boolean
        get() = pendingApproval != null ||
            status.equals("waiting_approval", ignoreCase = true) ||
            status.equals("needs_approval", ignoreCase = true) ||
            status.equals("awaiting_approval", ignoreCase = true) ||
            status.equals("approval", ignoreCase = true) ||
            controlState.equals("waiting_approval", ignoreCase = true) ||
            controlState.equals("awaiting_input", ignoreCase = true)

    val isRunning: Boolean
        get() = status.lowercase() in RUNNING_STATUSES || controlState.lowercase() in RUNNING_STATUSES

    val isError: Boolean
        get() = status.lowercase() in ERROR_STATUSES

    private companion object {
        val RUNNING_STATUSES = setOf("running", "streaming", "thinking", "working", "active", "busy", "in_progress")
        val ERROR_STATUSES = setOf("error", "failed", "crashed", "disconnected")
    }
}

/** Combined snapshot from `GET /v3/remote/sessions`. */
@Serializable
data class AgentHubSnapshot(
    val runners: List<AgentHubRunner> = emptyList(),
    val sessions: List<AgentHubSession> = emptyList(),
    @SerialName("fetched_at_millis") val fetchedAtMillis: Long = 0L,
) {
    fun runnerFor(runnerId: String): AgentHubRunner? = runners.firstOrNull { it.runnerId == runnerId }
}

/** One raw remote transcript event returned by `GET /v3/remote/events`. */
@Serializable
data class AgentHubEvent(
    val seq: Long = 0L,
    val kind: String = "",
    val role: String? = null,
    val title: String? = null,
    val text: String? = null,
    val status: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("request_id") val requestId: String? = null,
    @SerialName("tool_name") val toolName: String? = null,
    @SerialName("call_id") val callId: String? = null,
    val command: String? = null,
    val diff: String? = null,
    val result: String? = null,
    @SerialName("subagent_id") val subagentId: String? = null,
    val options: List<String> = emptyList(),
    val payload: JsonObject? = null,
)

/** One paginated response from `GET /v3/remote/events`. */
@Serializable
data class AgentHubEventPage(
    val events: List<AgentHubEvent> = emptyList(),
    @SerialName("next_after") val nextAfter: Long = 0L,
    @SerialName("has_more") val hasMore: Boolean = false,
    val truncated: Boolean = false,
)

/** Type of unresolved human intervention blocking a remote session turn. */
enum class InterventionKind { Approval, Question }

/** An unresolved approval or input request tracked across transcript events. */
data class AgentHubIntervention(
    val requestId: String,
    val kind: InterventionKind = InterventionKind.Approval,
    val title: String,
    val detail: String = "",
    val command: String? = null,
    val diff: String? = null,
    val options: List<String> = emptyList(),
    val seq: Long = 0L,
    val createdAt: String? = null,
    val isActionable: Boolean = true,
)

/** Result of dispatching an idempotent command (`send_prompt`, `resolve_approval`, `answer_question`, `interrupt`). */
@Serializable
data class AgentHubCommandResult(
    val ok: Boolean = true,
    @SerialName("client_cmd_id") val clientCmdId: String,
    val status: String = "accepted",
    val message: String? = null,
)

/** Result of probing connectivity against AgentHub Gateway. */
data class AgentHubConnectionTestResult(
    val ok: Boolean,
    val runnerCount: Int = 0,
    val onlineRunnerCount: Int = 0,
    val sessionCount: Int = 0,
    val latencyMillis: Long = 0L,
    val message: String = "",
)

/** Render-ready folded transcript entry produced by [AgentHubTranscriptFold]. */
sealed interface FoldedTranscriptItem {
    val id: String
    val seq: Long
    val createdAt: String?

    data class User(
        override val id: String,
        override val seq: Long,
        val text: String,
        override val createdAt: String? = null,
    ) : FoldedTranscriptItem

    data class Assistant(
        override val id: String,
        override val seq: Long,
        val text: String,
        val isStreaming: Boolean = false,
        override val createdAt: String? = null,
    ) : FoldedTranscriptItem

    data class Thinking(
        override val id: String,
        override val seq: Long,
        val text: String,
        val isStreaming: Boolean = false,
        override val createdAt: String? = null,
    ) : FoldedTranscriptItem

    data class ToolCall(
        override val id: String,
        override val seq: Long,
        val title: String,
        val toolName: String? = null,
        val callId: String? = null,
        val commandOrDiff: String = "",
        val result: String? = null,
        val status: String? = null,
        val isDiff: Boolean = false,
        override val createdAt: String? = null,
    ) : FoldedTranscriptItem

    data class Subagent(
        override val id: String,
        override val seq: Long,
        val title: String,
        val subagentId: String? = null,
        val text: String = "",
        val status: String? = null,
        override val createdAt: String? = null,
    ) : FoldedTranscriptItem

    data class System(
        override val id: String,
        override val seq: Long,
        val title: String? = null,
        val text: String,
        val isError: Boolean = false,
        override val createdAt: String? = null,
    ) : FoldedTranscriptItem
}

/**
 * Tolerant JSON parser for AgentHub Remote v3 payloads (aligned with AgentHub v2.8.9).
 * Supports canonical `hello`, `binding`, and `payload.event.{kind, raw.params}` envelopes
 * while preserving flat-field fallbacks.
 */
internal object AgentHubWireParser {

    fun parseSnapshot(root: JsonElement, fetchedAtMillis: Long): AgentHubSnapshot {
        if (root is JsonArray) {
            return AgentHubSnapshot(
                runners = emptyList(),
                sessions = root.mapNotNull { (it as? JsonObject)?.let { item -> parseSession(item) } },
                fetchedAtMillis = fetchedAtMillis,
            )
        }
        val obj = root as? JsonObject ?: return AgentHubSnapshot(fetchedAtMillis = fetchedAtMillis)
        val runners = obj.arrayOrNull("runners", "machines", "nodes")
            ?.mapNotNull { (it as? JsonObject)?.let(::parseRunner) }
            .orEmpty()
        val rawSessions = obj.arrayOrNull("sessions", "items")
            ?.mapNotNull { (it as? JsonObject)?.let { item -> parseSession(item) } }
            .orEmpty()

        val runnersById = runners.associateBy { it.runnerId }
        val enrichedSessions = rawSessions.map { session ->
            val runner = runnersById[session.runnerId]
            val resolvedGeneration = if (session.hostGeneration > 0L) {
                session.hostGeneration
            } else {
                runner?.hostGeneration ?: 0L
            }
            val runnerPending = findRunnerPendingForSession(runner, runners, session.hubSessionId)
            val resolvedPending = when {
                session.pendingApproval == null -> runnerPending
                session.pendingApproval.requestId.isBlank() && !runnerPending?.requestId.isNullOrBlank() -> runnerPending
                else -> session.pendingApproval
            }
            if (resolvedGeneration != session.hostGeneration || resolvedPending != session.pendingApproval) {
                session.copy(hostGeneration = resolvedGeneration, pendingApproval = resolvedPending)
            } else {
                session
            }
        }
        return AgentHubSnapshot(runners = runners, sessions = enrichedSessions, fetchedAtMillis = fetchedAtMillis)
    }

    fun parseRunner(obj: JsonObject): AgentHubRunner? {
        val hello = obj["hello"] as? JsonObject
        val runnerId = (
            obj.nonBlankStringOrNull("runner_id", "runnerId", "machine_id", "id")
                ?: hello?.nonBlankStringOrNull("runner_id", "runnerId", "machine_id")
            ).orEmpty().trim()
        if (runnerId.isEmpty()) return null

        val hostName = (
            hello?.nonBlankStringOrNull("device_name", "deviceName", "host_name", "hostname", "hostName", "machine_name", "name")
                ?: obj.nonBlankStringOrNull("host_name", "hostname", "hostName", "device_name", "deviceName", "machine_name", "name")
            ).orEmpty().trim()
        val statusText = (obj.nonBlankStringOrNull("status") ?: hello?.nonBlankStringOrNull("status"))?.lowercase()
        val online = obj.boolOrNull("online", "connected", "is_online")
            ?: hello?.boolOrNull("online", "connected", "is_online")
            ?: (statusText == "online" || statusText == "connected" || statusText == "ready")
        val platform = (
            hello?.nonBlankStringOrNull("platform", "os")
                ?: obj.nonBlankStringOrNull("platform", "os")
            ).orEmpty()
        val providers = obj.stringList("providers", "agents")
            .ifEmpty { hello?.stringList("providers", "agents").orEmpty() }
        val lastSeenAt = obj.nonBlankStringOrNull("last_seen_at", "lastSeenAt", "updated_at")
            ?: hello?.nonBlankStringOrNull("last_seen_at", "lastSeenAt", "updated_at")
        val hostGeneration = hello?.longOrNull("host_generation", "hostGeneration")
            ?: obj.longOrNull("host_generation", "hostGeneration")
            ?: 0L
        val pendingApprovals = parsePendingList(
            hello?.arrayOrNull("pending_approvals", "pendingApprovals")
                ?: obj.arrayOrNull("pending_approvals", "pendingApprovals"),
            defaultKind = "approval",
        )
        val pendingQuestions = parsePendingList(
            hello?.arrayOrNull("pending_questions", "pendingQuestions")
                ?: obj.arrayOrNull("pending_questions", "pendingQuestions"),
            defaultKind = "question",
        )
        return AgentHubRunner(
            runnerId = runnerId,
            hostName = hostName.ifEmpty { runnerId },
            online = online,
            platform = platform,
            providers = providers,
            lastSeenAt = lastSeenAt,
            hostGeneration = hostGeneration,
            pendingApprovals = pendingApprovals,
            pendingQuestions = pendingQuestions,
        )
    }

    fun parseSession(obj: JsonObject, fallbackRunnerId: String = ""): AgentHubSession? {
        val inner = (obj["binding"] as? JsonObject)
            ?: (obj["session"] as? JsonObject)
            ?: obj
        val sources = if (inner === obj) listOf(obj) else listOf(inner, obj)

        val hubId = firstNonBlank(sources, "hub_session_id", "hubSessionId", "session_id", "id").orEmpty().trim()
        if (hubId.isEmpty()) return null
        val runnerId = firstNonBlank(sources, "runner_id", "runnerId", "machine_id", "runner")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: fallbackRunnerId.trim()
        val provider = firstNonBlank(sources, "provider", "agent", "backend", "plugin_id").orEmpty().trim()
        val title = firstNonBlank(sources, "title", "name", "summary").orEmpty().trim()
        val workspace = firstNonBlank(
            sources,
            "workspace_display",
            "workspaceDisplay",
            "workspace_path",
            "workspacePath",
            "workspace",
            "cwd",
            "project",
        ).orEmpty().trim()
        val status = firstNonBlank(sources, "execution_state", "executionState", "status", "state")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: "idle"
        val controlConnected = firstBool(sources, "control_connected", "controlConnected")
        val controlState = firstNonBlank(sources, "control_state", "controlState")?.trim()
            ?: when (controlConnected) {
                true -> "connected"
                false -> "disconnected"
                null -> ""
            }
        val model = firstNonBlank(sources, "model", "model_id", "modelId").orEmpty().trim()
        val updatedAt = firstNonBlank(sources, "updated_at", "updatedAt", "last_event_at", "created_at")
        val hostGeneration = firstLong(sources, "host_generation", "hostGeneration") ?: 0L
        val pendingApproval = parsePendingApproval(inner)
            ?: (if (inner !== obj) parsePendingApproval(obj) else null)

        return AgentHubSession(
            runnerId = runnerId,
            hubSessionId = hubId,
            provider = provider,
            title = title,
            workspaceDisplay = workspace,
            status = status,
            controlState = controlState,
            model = model,
            updatedAt = updatedAt,
            pendingApproval = pendingApproval,
            hostGeneration = hostGeneration,
            controlConnected = controlConnected,
        )
    }

    fun parseEventPage(
        root: JsonElement,
        fallbackAfter: Long,
        requestedLimit: Int = AgentHubClient.DEFAULT_EVENTS_LIMIT,
    ): AgentHubEventPage {
        val safeLimit = requestedLimit.coerceAtLeast(1)
        if (root is JsonArray) {
            val events = root.mapNotNull { (it as? JsonObject)?.let(::parseEvent) }
            val next = events.maxOfOrNull { it.seq } ?: fallbackAfter
            return AgentHubEventPage(
                events = events,
                nextAfter = next,
                hasMore = events.size >= safeLimit,
                truncated = false,
            )
        }
        val obj = root as? JsonObject ?: return AgentHubEventPage(nextAfter = fallbackAfter)
        val events = obj.arrayOrNull("events", "items")
            ?.mapNotNull { (it as? JsonObject)?.let(::parseEvent) }
            .orEmpty()
        val maxSeq = events.maxOfOrNull { it.seq } ?: fallbackAfter
        val nextAfter = obj.longOrNull("next_after", "nextAfter", "next_cursor", "nextCursor", "next_seq", "nextSeq")
            ?: maxSeq
        val explicitHasMore = obj.boolOrNull("has_more", "hasMore", "more")
        val hasMore = explicitHasMore ?: (events.size >= safeLimit)
        val truncated = obj.boolOrNull("truncated") ?: false
        return AgentHubEventPage(
            events = events,
            nextAfter = nextAfter,
            hasMore = hasMore,
            truncated = truncated,
        )
    }

    fun parseEvent(obj: JsonObject): AgentHubEvent {
        val payload = obj["payload"] as? JsonObject
        val innerEvent = payload?.get("event") as? JsonObject
        val rawObj = (innerEvent?.get("raw") as? JsonObject) ?: (payload?.get("raw") as? JsonObject)
        val rawParams = rawObj?.get("params") as? JsonObject
        val itemObj = (rawParams?.get("item") as? JsonObject) ?: (innerEvent?.get("item") as? JsonObject)

        val seq = obj.longOrNull("cursor", "seq", "sequence", "event_seq")
            ?: payload?.longOrNull("cursor", "seq", "sequence", "event_seq")
            ?: innerEvent?.longOrNull("cursor", "seq")
            ?: 0L
        val kind = innerEvent?.nonBlankStringOrNull("kind", "type", "method")
            ?: rawObj?.nonBlankStringOrNull("method", "kind", "type")
            ?: obj.nonBlankStringOrNull("kind", "type", "event_type")
            ?: payload?.nonBlankStringOrNull("kind", "type", "event_type")
            ?: ""

        val sources = listOfNotNull(obj, innerEvent, rawParams, itemObj, rawObj, payload)
        val kindLower = kind.lowercase()

        val role = firstString(sources, "role")
        val title = firstString(sources, "title", "label", "summary", "question", "prompt")
        val text = firstString(sources, "delta", "text", "content", "message", "reason", "description", "question", "prompt")
        val status = firstString(sources, "status", "state", "decision")
        val createdAt = firstString(sources, "created_at", "createdAt", "ts", "timestamp")
        val requestId = firstString(
            sources,
            "approval_id",
            "approvalId",
            "question_id",
            "questionId",
            "request_id",
            "requestId",
            "intervention_id",
        )
        val toolName = firstString(sources, "tool_name", "toolName", "tool", "name")
        val callId = firstString(sources, "call_id", "callId", "tool_call_id", "item_id", "itemId")
        val command = firstCommandString(sources, "command", "cmd")
        val diff = firstString(sources, "diff", "patch")
        val result = firstString(sources, "result", "output", "aggregatedOutput", "aggregated_output", "stdout")
            ?: if ("outputdelta" in kindLower || "output_delta" in kindLower) {
                firstString(sources, "delta")
            } else {
                null
            }
        val subagentId = firstString(sources, "subagent_id", "subagentId")
        val options = firstOptionsList(sources, "options", "choices")

        return AgentHubEvent(
            seq = seq,
            kind = kind,
            role = role,
            title = title,
            text = text,
            status = status,
            createdAt = createdAt,
            requestId = requestId,
            toolName = toolName,
            callId = callId,
            command = command,
            diff = diff,
            result = result,
            subagentId = subagentId,
            options = options,
            payload = payload,
        )
    }

    fun parseCommandResult(root: JsonElement?, clientCmdId: String): AgentHubCommandResult {
        val obj = root as? JsonObject ?: return AgentHubCommandResult(ok = true, clientCmdId = clientCmdId)
        return AgentHubCommandResult(
            ok = obj.boolOrNull("ok", "accepted", "success") ?: true,
            clientCmdId = obj.nonBlankStringOrNull("client_cmd_id", "clientCmdId") ?: clientCmdId,
            status = obj.nonBlankStringOrNull("status", "state") ?: "accepted",
            message = obj.nonBlankStringOrNull("message", "detail", "error"),
        )
    }

    private fun findRunnerPendingForSession(
        runner: AgentHubRunner?,
        allRunners: List<AgentHubRunner>,
        hubSessionId: String,
    ): AgentHubPendingApproval? {
        fun findIn(r: AgentHubRunner): AgentHubPendingApproval? =
            r.pendingApprovals.firstOrNull { it.hubSessionId == hubSessionId }
                ?: r.pendingQuestions.firstOrNull { it.hubSessionId == hubSessionId }

        if (runner != null) {
            return findIn(runner)
        }
        for (candidate in allRunners) {
            findIn(candidate)?.let { return it }
        }
        return null
    }

    private fun parsePendingApproval(obj: JsonObject): AgentHubPendingApproval? {
        val direct = obj["pending_approval"] ?: obj["pendingApproval"]
        if (direct != null && direct !is JsonNull) {
            when (direct) {
                is JsonObject -> return parseApprovalObject(direct, defaultKind = "approval")
                is JsonPrimitive -> if (direct.booleanOrNull == true) {
                    return AgentHubPendingApproval(title = "Approval required")
                }
                else -> Unit
            }
        }
        val directQuestion = obj["pending_question"] ?: obj["pendingQuestion"]
        if (directQuestion != null && directQuestion !is JsonNull) {
            when (directQuestion) {
                is JsonObject -> return parseApprovalObject(directQuestion, defaultKind = "question")
                is JsonPrimitive -> if (directQuestion.booleanOrNull == true) {
                    return AgentHubPendingApproval(kind = "question", title = "Input needed")
                }
                else -> Unit
            }
        }
        val approvals = obj.arrayOrNull("pending_approvals", "pendingApprovals")
        val firstApproval = approvals?.firstOrNull() as? JsonObject
        if (firstApproval != null) return parseApprovalObject(firstApproval, defaultKind = "approval")
        val questions = obj.arrayOrNull("pending_questions", "pendingQuestions")
        val firstQuestion = questions?.firstOrNull() as? JsonObject
        if (firstQuestion != null) return parseApprovalObject(firstQuestion, defaultKind = "question")

        val approvalCount = (obj["pending_approvals"] as? JsonPrimitive)?.longOrNull ?: 0L
        if (approvalCount > 0L) return AgentHubPendingApproval(title = "Approval required")
        val questionCount = (obj["pending_questions"] as? JsonPrimitive)?.longOrNull ?: 0L
        if (questionCount > 0L) return AgentHubPendingApproval(kind = "question", title = "Input needed")
        return null
    }

    private fun parsePendingList(arr: JsonArray?, defaultKind: String): List<AgentHubPendingApproval> {
        if (arr == null) return emptyList()
        return arr.mapNotNull { (it as? JsonObject)?.let { item -> parseApprovalObject(item, defaultKind) } }
    }

    private fun parseApprovalObject(obj: JsonObject, defaultKind: String): AgentHubPendingApproval {
        val title = obj.nonBlankStringOrNull("title", "summary", "tool", "tool_name", "question", "prompt")
            ?: if (defaultKind == "question") "Input needed" else "Approval required"
        val detail = obj.nonBlankStringOrNull("detail", "text", "message", "description", "reason")
            ?: obj.nonBlankStringOrNull("question", "prompt")?.takeIf { it != title }
            ?: ""
        return AgentHubPendingApproval(
            requestId = obj.nonBlankStringOrNull(
                "approval_id",
                "approvalId",
                "question_id",
                "questionId",
                "request_id",
                "requestId",
                "id",
            ).orEmpty(),
            kind = obj.nonBlankStringOrNull("kind", "type") ?: defaultKind,
            title = title,
            detail = detail,
            command = obj.commandStringOrNull("command", "cmd"),
            options = obj.optionsList("options", "choices"),
            createdAt = obj.nonBlankStringOrNull("created_at", "createdAt", "ts", "timestamp"),
            hubSessionId = obj.nonBlankStringOrNull("hub_session_id", "hubSessionId", "session_id", "sessionId"),
        )
    }

    private fun firstString(sources: List<JsonObject>, vararg keys: String): String? {
        for (source in sources) {
            source.stringOrNull(*keys)?.let { return it }
        }
        return null
    }

    private fun firstNonBlank(sources: List<JsonObject>, vararg keys: String): String? {
        for (source in sources) {
            source.nonBlankStringOrNull(*keys)?.let { return it }
        }
        return null
    }

    private fun firstLong(sources: List<JsonObject>, vararg keys: String): Long? {
        for (source in sources) {
            source.longOrNull(*keys)?.let { return it }
        }
        return null
    }

    private fun firstBool(sources: List<JsonObject>, vararg keys: String): Boolean? {
        for (source in sources) {
            source.boolOrNull(*keys)?.let { return it }
        }
        return null
    }

    private fun firstCommandString(sources: List<JsonObject>, vararg keys: String): String? {
        for (source in sources) {
            source.commandStringOrNull(*keys)?.let { return it }
        }
        return null
    }

    private fun firstOptionsList(sources: List<JsonObject>, vararg keys: String): List<String> {
        for (source in sources) {
            val found = source.optionsList(*keys)
            if (found.isNotEmpty()) return found
        }
        return emptyList()
    }
}

private fun JsonObject.stringOrNull(vararg keys: String): String? {
    for (key in keys) {
        val primitive = this[key] as? JsonPrimitive ?: continue
        if (primitive is JsonNull) continue
        val content = primitive.contentOrNull
        if (content != null) return content
    }
    return null
}

private fun JsonObject.nonBlankStringOrNull(vararg keys: String): String? {
    for (key in keys) {
        val primitive = this[key] as? JsonPrimitive ?: continue
        if (primitive is JsonNull) continue
        val content = primitive.contentOrNull?.trim()
        if (!content.isNullOrEmpty()) return content
    }
    return null
}

private fun JsonObject.commandStringOrNull(vararg keys: String): String? {
    for (key in keys) {
        when (val value = this[key]) {
            is JsonPrimitive -> if (value !is JsonNull) {
                value.contentOrNull?.takeIf { it.isNotBlank() }?.let { return it }
            }
            is JsonArray -> {
                val joined = value.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() } }
                    .joinToString(" ")
                if (joined.isNotBlank()) return joined
            }
            else -> Unit
        }
    }
    return null
}

private fun JsonObject.longOrNull(vararg keys: String): Long? {
    for (key in keys) {
        val primitive = this[key] as? JsonPrimitive ?: continue
        primitive.longOrNull?.let { return it }
    }
    return null
}

private fun JsonObject.boolOrNull(vararg keys: String): Boolean? {
    for (key in keys) {
        val primitive = this[key] as? JsonPrimitive ?: continue
        primitive.booleanOrNull?.let { return it }
    }
    return null
}

private fun JsonObject.arrayOrNull(vararg keys: String): JsonArray? {
    for (key in keys) {
        val value = this[key] ?: continue
        if (value is JsonArray) return value
    }
    return null
}

private fun JsonObject.stringList(vararg keys: String): List<String> {
    val arr = arrayOrNull(*keys) ?: return emptyList()
    return arr.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() } }
}

private fun JsonObject.optionsList(vararg keys: String): List<String> {
    val arr = arrayOrNull(*keys) ?: return emptyList()
    return arr.mapNotNull { element ->
        when (element) {
            is JsonPrimitive -> element.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            is JsonObject -> element.nonBlankStringOrNull("label", "name", "text", "value", "id")
            else -> null
        }
    }
}
