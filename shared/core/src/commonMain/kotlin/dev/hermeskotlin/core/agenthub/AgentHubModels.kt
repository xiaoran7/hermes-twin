package dev.hermeskotlin.core.agenthub

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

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
    @SerialName("host_generation") val hostGeneration: String = "",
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
    @SerialName("host_generation") val hostGeneration: String = "",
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
    @SerialName("hub_session_id") val hubSessionId: String? = null,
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
