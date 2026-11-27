package dev.hermeskotlin.core.agenthub

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/** Maximum permitted character length for a non-NUL `host_generation` token. */
internal const val MAX_AGENTHUB_HOST_GENERATION_CHARS = 128

/**
 * Normalizes a `host_generation` token: trims surrounding whitespace and rejects values
 * containing NUL (`\u0000`) or exceeding [MAX_AGENTHUB_HOST_GENERATION_CHARS] characters.
 */
internal fun sanitizeAgentHubHostGeneration(raw: String?): String {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty() || trimmed.length > MAX_AGENTHUB_HOST_GENERATION_CHARS || '\u0000' in trimmed) {
        return ""
    }
    return trimmed
}

/**
 * Tolerant JSON parser for AgentHub Remote v3 payloads (aligned with AgentHub v2.8.9).
 * Supports canonical `hello`, `binding`, and `payload.event.{kind, approval, question, raw.params}`
 * envelopes while preserving flat-field fallbacks.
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
            val resolvedGeneration = session.hostGeneration.ifBlank {
                runner?.hostGeneration.orEmpty()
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
            hello?.nonBlankStringOrNull(
                "device_name",
                "deviceName",
                "host_name",
                "hostname",
                "hostName",
                "machine_name",
                "name",
            ) ?: obj.nonBlankStringOrNull(
                "host_name",
                "hostname",
                "hostName",
                "device_name",
                "deviceName",
                "machine_name",
                "name",
            )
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
        val hostGeneration = hello?.hostGenerationOrNull("host_generation", "hostGeneration")
            ?: obj.hostGenerationOrNull("host_generation", "hostGeneration")
            ?: ""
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
        val hostGeneration = firstHostGeneration(sources, "host_generation", "hostGeneration").orEmpty()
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
        val truncated = obj.boolOrNull("truncated") ?: false
        val effectiveFallbackAfter = if (truncated) 0L else fallbackAfter
        val maxSeq = events.maxOfOrNull { it.seq } ?: effectiveFallbackAfter
        val nextAfter = obj.longOrNull("next_after", "nextAfter", "next_cursor", "nextCursor", "next_seq", "nextSeq")
            ?: maxSeq
        val explicitHasMore = obj.boolOrNull("has_more", "hasMore", "more")
        val hasMore = explicitHasMore ?: (events.size >= safeLimit)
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
        val approvalObj = (innerEvent?.get("approval") as? JsonObject)
            ?: (payload?.get("approval") as? JsonObject)
            ?: (obj["approval"] as? JsonObject)
        val questionObj = (innerEvent?.get("question") as? JsonObject)
            ?: (payload?.get("question") as? JsonObject)
            ?: (obj["question"] as? JsonObject)
        val rawObj = (innerEvent?.get("raw") as? JsonObject) ?: (payload?.get("raw") as? JsonObject)
        val rawParams = rawObj?.get("params") as? JsonObject
        val rawApprovalObj = rawParams?.get("approval") as? JsonObject
        val rawQuestionObj = rawParams?.get("question") as? JsonObject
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

        val sources = listOfNotNull(
            obj,
            innerEvent,
            approvalObj,
            questionObj,
            rawParams,
            rawApprovalObj,
            rawQuestionObj,
            itemObj,
            rawObj,
            payload,
        )
        val kindLower = kind.lowercase()

        val role = firstNonBlank(sources, "role")
        val title = firstNonBlank(sources, "title", "header", "label", "summary", "question", "prompt")
        val text = firstNonEmptyString(
            sources,
            "delta",
            "text",
            "content",
            "message",
            "reason",
            "description",
            "detail",
            "prompt",
            "question",
        )
        val status = firstNonBlank(sources, "status", "state", "decision")
        val createdAt = firstNonBlank(sources, "created_at", "createdAt", "ts", "timestamp")
        val requestId = firstNonBlank(
            sources,
            "approval_id",
            "approvalId",
            "question_id",
            "questionId",
            "request_id",
            "requestId",
            "intervention_id",
        ) ?: approvalObj?.nonBlankStringOrNull("id")
            ?: questionObj?.nonBlankStringOrNull("id")
            ?: rawApprovalObj?.nonBlankStringOrNull("id")
            ?: rawQuestionObj?.nonBlankStringOrNull("id")
        val toolName = firstNonBlank(sources, "tool_name", "toolName", "tool", "name")
        val callId = firstNonBlank(sources, "call_id", "callId", "tool_call_id", "item_id", "itemId")
        val command = firstCommandString(sources, "command", "command_preview", "commandPreview", "cmd")
        val diff = firstNonEmptyString(sources, "diff", "patch")
        val result = firstNonEmptyString(
            sources,
            "result",
            "output",
            "aggregatedOutput",
            "aggregated_output",
            "stdout",
        ) ?: if ("outputdelta" in kindLower || "output_delta" in kindLower) {
            firstNonEmptyString(sources, "delta")
        } else {
            null
        }
        val subagentId = firstNonBlank(sources, "subagent_id", "subagentId")
        val hubSessionId = firstNonBlank(sources, "hub_session_id", "hubSessionId", "session_id", "sessionId")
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
            hubSessionId = hubSessionId,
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
        val title = obj.nonBlankStringOrNull("title", "header", "summary", "tool", "tool_name", "question", "prompt")
            ?: if (defaultKind == "question") "Input needed" else "Approval required"
        val detail = obj.nonBlankStringOrNull("detail", "text", "message", "description", "reason")
            ?: obj.nonBlankStringOrNull("prompt", "question")?.takeIf { it != title }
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
            command = obj.commandStringOrNull("command", "command_preview", "commandPreview", "cmd"),
            options = obj.optionsList("options", "choices"),
            createdAt = obj.nonBlankStringOrNull("created_at", "createdAt", "ts", "timestamp"),
            hubSessionId = obj.nonBlankStringOrNull("hub_session_id", "hubSessionId", "session_id", "sessionId"),
        )
    }

    private fun firstNonEmptyString(sources: List<JsonObject>, vararg keys: String): String? {
        for (source in sources) {
            source.nonEmptyStringOrNull(*keys)?.let { return it }
        }
        return null
    }

    private fun firstNonBlank(sources: List<JsonObject>, vararg keys: String): String? {
        for (source in sources) {
            source.nonBlankStringOrNull(*keys)?.let { return it }
        }
        return null
    }

    private fun firstHostGeneration(sources: List<JsonObject>, vararg keys: String): String? {
        for (source in sources) {
            source.hostGenerationOrNull(*keys)?.let { return it }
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

private fun JsonObject.nonEmptyStringOrNull(vararg keys: String): String? {
    for (key in keys) {
        val primitive = this[key] as? JsonPrimitive ?: continue
        if (primitive is JsonNull) continue
        val content = primitive.contentOrNull
        if (!content.isNullOrEmpty()) return content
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

private fun JsonObject.hostGenerationOrNull(vararg keys: String): String? {
    for (key in keys) {
        val primitive = this[key] as? JsonPrimitive ?: continue
        if (primitive is JsonNull) continue
        val candidate = if (primitive.isString) {
            primitive.contentOrNull
        } else {
            primitive.longOrNull?.takeIf { it > 0L }?.toString()
        }
        val clean = sanitizeAgentHubHostGeneration(candidate)
        if (clean.isNotEmpty()) return clean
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
