package dev.hermeskotlin.core.agenthub

/** Snapshot emitted by [AgentHubTranscriptFold] for rendering a remote session conversation. */
data class AgentHubTranscriptState(
    val items: List<FoldedTranscriptItem> = emptyList(),
    val pendingInterventions: List<AgentHubIntervention> = emptyList(),
    val lastSeq: Long = 0L,
    val isStreaming: Boolean = false,
)

/**
 * Pure-Kotlin incremental transcript folder matching AgentHub's `IncrementalTranscriptFold` semantics:
 * - Folds `<think>...</think>` / `<thinking>...</thinking>` blocks (ignoring fenced code blocks)
 *   and dedicated `thinking`/`reasoning` events into collapsible items
 * - Splits tool payloads on `"\n\n〔结果〕\n"` into command/diff and result sections
 * - Coalesces streaming delta chunks into the active assistant turn without duplicating finalized messages
 * - Tracks unresolved approval and question interventions across events without fabricating command IDs
 * - Bounds rendered items to [MAX_ITEMS] (500) and streaming buffers to [MAX_STREAM_BUFFER_CHARS] (128 KiB)
 */
class AgentHubTranscriptFold(
    private val expectedHubSessionId: String? = null,
) {

    private val items = mutableListOf<FoldedTranscriptItem>()
    private val pendingById = linkedMapOf<String, AgentHubIntervention>()
    private var lastSeq: Long = 0L

    // Active streaming assistant turn buffer (supports chunked inline <think>/<thinking> tags).
    private var activeAssistantBuffer: StringBuilder? = null
    private var activeAssistantBaseIndex: Int = -1
    private var activeAssistantFirstSeq: Long = 0L
    private var activeAssistantCreatedAt: String? = null
    private var lastFinalizedAssistantRaw: String? = null

    // Active streaming dedicated thinking block.
    private var activeThinkingIndex: Int = -1
    private var activeThinkingBuffer: StringBuilder? = null
    private var lastFinalizedThinkingRaw: String? = null

    // Monotonic synthetic sequence counter for events that omit `seq`.
    private var syntheticSeq: Long = 0L

    fun snapshot(): AgentHubTranscriptState = AgentHubTranscriptState(
        items = items.toList(),
        pendingInterventions = pendingById.values.toList(),
        lastSeq = lastSeq,
        isStreaming = activeAssistantBuffer != null || activeThinkingBuffer != null,
    )

    fun reset() {
        items.clear()
        pendingById.clear()
        lastSeq = 0L
        clearActiveAssistant()
        clearActiveThinking()
        lastFinalizedAssistantRaw = null
        lastFinalizedThinkingRaw = null
        syntheticSeq = 0L
    }

    /**
     * Seeds a pending intervention from session metadata when transcript events haven't reported it yet.
     * Never fabricates a transmittable ID: entries without a canonical `approval_id`/`question_id`
     * are marked `isActionable = false` until detail or transcript events supply the real ID.
     */
    fun seedPendingApproval(session: AgentHubSession): AgentHubTranscriptState {
        val summary = session.pendingApproval ?: return clearSyntheticPendingSeed()
        val summaryHubId = summary.hubSessionId?.trim().orEmpty()
        if (summaryHubId.isNotEmpty() && session.hubSessionId.isNotBlank() && summaryHubId != session.hubSessionId.trim()) {
            return clearSyntheticPendingSeed()
        }
        val canonicalId = summary.requestId.trim()
        val isQuestion = summary.kind.lowercase().let {
            "question" in it || "input" in it || "clarify" in it
        } || summary.options.isNotEmpty()
        val defaultTitle = if (isQuestion) "Input needed" else "Approval required"

        if (canonicalId.isNotEmpty()) {
            removeSyntheticPendingSeeds()
            if (canonicalId !in pendingById) {
                pendingById[canonicalId] = AgentHubIntervention(
                    requestId = canonicalId,
                    kind = if (isQuestion) InterventionKind.Question else InterventionKind.Approval,
                    title = summary.title.ifBlank { defaultTitle },
                    detail = summary.detail,
                    command = summary.command,
                    options = summary.options,
                    seq = lastSeq,
                    createdAt = summary.createdAt,
                    isActionable = true,
                )
            }
        } else if (pendingById.isEmpty()) {
            pendingById[SYNTHETIC_PENDING_KEY] = AgentHubIntervention(
                requestId = "",
                kind = if (isQuestion) InterventionKind.Question else InterventionKind.Approval,
                title = summary.title.ifBlank { defaultTitle },
                detail = summary.detail,
                command = summary.command,
                options = summary.options,
                seq = lastSeq,
                createdAt = summary.createdAt,
                isActionable = false,
            )
        }
        return snapshot()
    }

    /** Clears non-actionable placeholder intervention seeds when session detail reports none pending. */
    fun clearSyntheticPendingSeed(): AgentHubTranscriptState {
        removeSyntheticPendingSeeds()
        return snapshot()
    }

    /** Incrementally applies a batch of remote events and returns the updated immutable state. */
    fun apply(events: List<AgentHubEvent>): AgentHubTranscriptState {
        for (event in events) {
            applyOne(event)
        }
        return snapshot()
    }

    /** Applies a single remote event incrementally. */
    fun apply(event: AgentHubEvent): AgentHubTranscriptState {
        applyOne(event)
        return snapshot()
    }

    private fun applyOne(event: AgentHubEvent) {
        if (event.seq > 0L) {
            if (event.seq <= lastSeq) return
            lastSeq = event.seq
        }
        val eventHubId = event.hubSessionId?.trim().orEmpty()
        val targetHubId = expectedHubSessionId?.trim().orEmpty()
        if (targetHubId.isNotEmpty() && eventHubId.isNotEmpty() && eventHubId != targetHubId) {
            return
        }
        val effectiveSeq = if (event.seq > 0L) event.seq else --syntheticSeq
        val kind = event.kind.trim().lowercase()
        val role = event.role?.trim()?.lowercase()

        when {
            kind in IGNORED_KINDS -> return
            isInterventionResolution(kind, event.status) -> handleInterventionResolution(event)
            isInterventionOpening(kind) -> handleInterventionOpening(event, effectiveSeq)
            isInterruptEvent(kind) -> handleInterrupt(event, effectiveSeq)
            isThinkingDeltaEvent(kind) -> handleThinkingDelta(event, effectiveSeq)
            isFinalThinkingEvent(kind) -> handleFinalThinking(event, effectiveSeq)
            isAssistantDeltaEvent(kind) -> handleAssistantDelta(event, effectiveSeq)
            isTurnBoundaryEvent(kind) -> {
                finalizeActiveThinking()
                finalizeActiveAssistant(overrideText = event.text)
                if (kind in TURN_COMPLETED_CLEAR_KINDS) {
                    pendingById.clear()
                }
            }
            isToolEvent(kind) -> handleToolEvent(event, kind, effectiveSeq)
            isSubagentEvent(kind, event) -> handleSubagentEvent(event, effectiveSeq)
            isUserEvent(kind, role) -> handleUserEvent(event, effectiveSeq)
            isAssistantFinalEvent(kind, role) -> handleAssistantFinal(event, effectiveSeq)
            isSystemOrErrorEvent(kind) -> handleSystemEvent(event, kind, effectiveSeq)
            else -> handleFallbackEvent(event, effectiveSeq)
        }
    }

    private fun handleUserEvent(event: AgentHubEvent, seq: Long) {
        finalizeActiveThinking()
        finalizeActiveAssistant(overrideText = null)
        lastFinalizedAssistantRaw = null
        lastFinalizedThinkingRaw = null
        val text = event.text?.trim().orEmpty()
        if (text.isEmpty()) return
        appendItem(
            FoldedTranscriptItem.User(
                id = "user-$seq",
                seq = seq,
                text = text,
                createdAt = event.createdAt,
            ),
        )
    }

    private fun handleThinkingDelta(event: AgentHubEvent, seq: Long) {
        val chunk = event.text ?: return
        if (chunk.isEmpty()) return
        lastFinalizedThinkingRaw = null
        if (activeAssistantBuffer != null) {
            finalizeActiveAssistant(overrideText = null)
        }
        val buffer = activeThinkingBuffer
        if (buffer == null || activeThinkingIndex !in items.indices) {
            val next = StringBuilder()
            appendBoundedBuffer(next, chunk)
            activeThinkingBuffer = next
            activeThinkingIndex = items.size
            appendItem(
                FoldedTranscriptItem.Thinking(
                    id = "thinking-$seq",
                    seq = seq,
                    text = next.toString(),
                    isStreaming = true,
                    createdAt = event.createdAt,
                ),
            )
        } else {
            appendBoundedBuffer(buffer, chunk)
            val current = items[activeThinkingIndex] as? FoldedTranscriptItem.Thinking
            items[activeThinkingIndex] = FoldedTranscriptItem.Thinking(
                id = current?.id ?: "thinking-$seq",
                seq = current?.seq ?: seq,
                text = buffer.toString(),
                isStreaming = true,
                createdAt = current?.createdAt ?: event.createdAt,
            )
        }
    }

    private fun handleFinalThinking(event: AgentHubEvent, seq: Long) {
        if (activeAssistantBuffer != null) {
            finalizeActiveAssistant(overrideText = null)
        }
        val raw = event.text?.trim().orEmpty().take(MAX_STREAM_BUFFER_CHARS)
        if (raw.isEmpty()) {
            finalizeActiveThinking()
            return
        }
        if (activeThinkingBuffer != null && activeThinkingIndex in items.indices) {
            val current = items[activeThinkingIndex] as? FoldedTranscriptItem.Thinking
            items[activeThinkingIndex] = FoldedTranscriptItem.Thinking(
                id = current?.id ?: "thinking-$seq",
                seq = current?.seq ?: seq,
                text = raw,
                isStreaming = false,
                createdAt = current?.createdAt ?: event.createdAt,
            )
            clearActiveThinking()
            lastFinalizedThinkingRaw = raw
            return
        }
        if (lastFinalizedThinkingRaw == raw) return
        appendItem(
            FoldedTranscriptItem.Thinking(
                id = "thinking-$seq",
                seq = seq,
                text = raw,
                isStreaming = false,
                createdAt = event.createdAt,
            ),
        )
        lastFinalizedThinkingRaw = raw
    }

    private fun handleAssistantDelta(event: AgentHubEvent, seq: Long) {
        val chunk = event.text ?: return
        if (chunk.isEmpty()) return
        finalizeActiveThinking()
        lastFinalizedAssistantRaw = null

        val buffer = activeAssistantBuffer
        if (buffer == null) {
            val next = StringBuilder()
            appendBoundedBuffer(next, chunk)
            activeAssistantBuffer = next
            activeAssistantBaseIndex = items.size
            activeAssistantFirstSeq = seq
            activeAssistantCreatedAt = event.createdAt
        } else {
            appendBoundedBuffer(buffer, chunk)
        }
        renderActiveAssistant(streaming = true)
    }

    private fun handleAssistantFinal(event: AgentHubEvent, seq: Long) {
        finalizeActiveThinking()
        val raw = event.text.orEmpty().take(MAX_STREAM_BUFFER_CHARS)
        if (activeAssistantBuffer != null) {
            finalizeActiveAssistant(overrideText = raw.takeIf { it.isNotBlank() })
            return
        }
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return
        if (lastFinalizedAssistantRaw == trimmed) return

        val segments = splitThinkingSegments(raw, streaming = false)
        appendParsedSegments(segments, baseSeq = seq, createdAt = event.createdAt)
        lastFinalizedAssistantRaw = trimmed
    }

    private fun finalizeActiveAssistant(overrideText: String?) {
        val buffer = activeAssistantBuffer ?: return
        val finalRaw = (overrideText?.takeIf { it.isNotBlank() } ?: buffer.toString()).take(MAX_STREAM_BUFFER_CHARS)
        val baseIndex = activeAssistantBaseIndex
        val firstSeq = activeAssistantFirstSeq
        val createdAt = activeAssistantCreatedAt
        clearActiveAssistant()

        if (baseIndex in 0..items.size) {
            while (items.size > baseIndex) {
                items.removeAt(items.lastIndex)
            }
        }
        val segments = splitThinkingSegments(finalRaw, streaming = false)
        appendParsedSegments(segments, baseSeq = firstSeq, createdAt = createdAt)
        lastFinalizedAssistantRaw = finalRaw.trim().takeIf { it.isNotEmpty() }
    }

    private fun renderActiveAssistant(streaming: Boolean) {
        val buffer = activeAssistantBuffer ?: return
        val baseIndex = activeAssistantBaseIndex
        if (baseIndex in 0..items.size) {
            while (items.size > baseIndex) {
                items.removeAt(items.lastIndex)
            }
        }
        val segments = splitThinkingSegments(buffer.toString(), streaming = streaming)
        appendParsedSegments(segments, baseSeq = activeAssistantFirstSeq, createdAt = activeAssistantCreatedAt)
    }

    private fun appendParsedSegments(
        segments: List<ParsedSegment>,
        baseSeq: Long,
        createdAt: String?,
    ) {
        segments.forEachIndexed { index, segment ->
            when (segment) {
                is ParsedSegment.Thinking -> {
                    if (segment.text.isNotBlank()) {
                        appendItem(
                            FoldedTranscriptItem.Thinking(
                                id = "think-$baseSeq-$index",
                                seq = baseSeq,
                                text = segment.text,
                                isStreaming = segment.isStreaming,
                                createdAt = createdAt,
                            ),
                        )
                    }
                }
                is ParsedSegment.AssistantText -> {
                    if (segment.text.isNotBlank()) {
                        appendItem(
                            FoldedTranscriptItem.Assistant(
                                id = "asst-$baseSeq-$index",
                                seq = baseSeq,
                                text = segment.text,
                                isStreaming = segment.isStreaming,
                                createdAt = createdAt,
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun finalizeActiveThinking() {
        val buffer = activeThinkingBuffer ?: return
        val idx = activeThinkingIndex
        val raw = buffer.toString().trim()
        clearActiveThinking()
        if (idx in items.indices) {
            val existing = items[idx] as? FoldedTranscriptItem.Thinking
            if (existing != null) {
                if (raw.isEmpty()) {
                    items.removeAt(idx)
                } else {
                    items[idx] = existing.copy(text = raw, isStreaming = false)
                    lastFinalizedThinkingRaw = raw
                }
            }
        }
    }

    private fun handleToolEvent(event: AgentHubEvent, kind: String, seq: Long) {
        finalizeActiveThinking()
        finalizeActiveAssistant(overrideText = null)
        lastFinalizedAssistantRaw = null

        val isOutputDelta = "outputdelta" in kind || "output_delta" in kind
        val isResultOnly = isOutputDelta ||
            kind == "tool_result" ||
            kind == "tool_output" ||
            kind == "command_result" ||
            kind.endsWith("/completed")
        val normalizedText = event.text?.replace("\r\n", "\n")
        val splitResult = splitToolPayload(normalizedText)

        val commandOrDiff = when {
            !event.diff.isNullOrBlank() -> event.diff
            !event.command.isNullOrBlank() -> event.command
            !isResultOnly -> splitResult.first
            else -> ""
        }
        val resultText = when {
            !event.result.isNullOrBlank() -> event.result
            splitResult.second != null -> splitResult.second
            isResultOnly -> normalizedText?.let { if (isOutputDelta) it else it.trim() }?.takeIf { it.isNotEmpty() }
            else -> null
        }

        if (isResultOnly) {
            val matchIndex = findMatchingToolCallIndex(event.callId)
            if (matchIndex >= 0) {
                val existing = items[matchIndex] as FoldedTranscriptItem.ToolCall
                val mergedResult = when {
                    resultText == null -> existing.result
                    isOutputDelta -> appendBoundedResultString(existing.result.orEmpty(), resultText)
                    else -> resultText.take(MAX_STREAM_BUFFER_CHARS)
                }
                val mergedCommand = existing.commandOrDiff.ifBlank { commandOrDiff }
                val mergedStatus = when {
                    !event.status.isNullOrBlank() -> event.status
                    isOutputDelta -> existing.status ?: "running"
                    else -> "completed"
                }
                items[matchIndex] = existing.copy(
                    commandOrDiff = mergedCommand,
                    result = mergedResult,
                    status = mergedStatus,
                )
                return
            }
        }

        val isDiff = !event.diff.isNullOrBlank() ||
            "diff" in kind ||
            "patch" in kind ||
            "filechange" in kind ||
            looksLikeUnifiedDiff(commandOrDiff)
        val title = event.title?.takeIf { it.isNotBlank() }
            ?: event.toolName?.takeIf { it.isNotBlank() }
            ?: if (isDiff) "File diff" else "Tool call"

        appendItem(
            FoldedTranscriptItem.ToolCall(
                id = "tool-$seq",
                seq = seq,
                title = title,
                toolName = event.toolName,
                callId = event.callId,
                commandOrDiff = commandOrDiff,
                result = resultText?.take(MAX_STREAM_BUFFER_CHARS),
                status = event.status ?: if (kind.endsWith("/started")) "running" else null,
                isDiff = isDiff,
                createdAt = event.createdAt,
            ),
        )
    }

    private fun findMatchingToolCallIndex(callId: String?): Int {
        if (!callId.isNullOrBlank()) {
            for (i in items.indices.reversed()) {
                val item = items[i] as? FoldedTranscriptItem.ToolCall ?: continue
                if (item.callId == callId) return i
            }
            return -1
        }
        val lastIdx = items.lastIndex
        val tail = items.getOrNull(lastIdx) as? FoldedTranscriptItem.ToolCall
        return if (tail != null && tail.result == null) lastIdx else -1
    }

    private fun handleSubagentEvent(event: AgentHubEvent, seq: Long) {
        finalizeActiveThinking()
        finalizeActiveAssistant(overrideText = null)
        lastFinalizedAssistantRaw = null

        val subId = event.subagentId?.trim()?.takeIf { it.isNotEmpty() }
        val title = event.title?.takeIf { it.isNotBlank() } ?: "Subagent"
        val text = event.text?.trim().orEmpty()
        if (subId != null) {
            val existingIdx = items.indexOfLast {
                it is FoldedTranscriptItem.Subagent && it.subagentId == subId
            }
            if (existingIdx >= 0) {
                val existing = items[existingIdx] as FoldedTranscriptItem.Subagent
                items[existingIdx] = existing.copy(
                    title = event.title?.takeIf { it.isNotBlank() } ?: existing.title,
                    text = text.ifEmpty { existing.text },
                    status = event.status ?: existing.status,
                )
                return
            }
        }
        appendItem(
            FoldedTranscriptItem.Subagent(
                id = "subagent-${subId ?: seq}",
                seq = seq,
                title = title,
                subagentId = subId,
                text = text,
                status = event.status,
                createdAt = event.createdAt,
            ),
        )
    }

    private fun handleInterventionOpening(event: AgentHubEvent, seq: Long) {
        finalizeActiveThinking()
        finalizeActiveAssistant(overrideText = null)
        val canonicalId = event.requestId?.trim().orEmpty()
        val hasCanonicalId = canonicalId.isNotEmpty()
        val mapKey = if (hasCanonicalId) canonicalId else "$SYNTHETIC_EVENT_PREFIX$seq"
        val kindLower = event.kind.lowercase()
        val isQuestion = "question" in kindLower ||
            "input" in kindLower ||
            "clarify" in kindLower ||
            "ask" in kindLower ||
            event.options.isNotEmpty()
        val title = event.title?.takeIf { it.isNotBlank() }
            ?: event.toolName?.takeIf { it.isNotBlank() }
            ?: if (isQuestion) "Input requested" else "Approval required"
        val rawDetail = event.text?.trim().orEmpty()
        val detail = if (rawDetail == title) "" else rawDetail

        if (hasCanonicalId) {
            removeSyntheticPendingSeeds()
        }

        pendingById[mapKey] = AgentHubIntervention(
            requestId = canonicalId,
            kind = if (isQuestion) InterventionKind.Question else InterventionKind.Approval,
            title = title,
            detail = detail,
            command = event.command,
            diff = event.diff,
            options = event.options,
            seq = seq,
            createdAt = event.createdAt,
            isActionable = hasCanonicalId,
        )
    }

    private fun handleInterventionResolution(event: AgentHubEvent) {
        val reqId = event.requestId?.trim()?.takeIf { it.isNotEmpty() }
        if (reqId != null) {
            pendingById.remove(reqId)
            removeSyntheticPendingSeeds()
        } else if (pendingById.size == 1) {
            pendingById.clear()
        }
    }

    private fun handleInterrupt(event: AgentHubEvent, seq: Long) {
        finalizeActiveThinking()
        finalizeActiveAssistant(overrideText = null)
        pendingById.clear()
        val text = event.text?.trim().orEmpty().ifEmpty { "Turn interrupted." }
        appendItem(
            FoldedTranscriptItem.System(
                id = "sys-$seq",
                seq = seq,
                title = event.title ?: "Interrupted",
                text = text,
                isError = false,
                createdAt = event.createdAt,
            ),
        )
    }

    private fun handleSystemEvent(event: AgentHubEvent, kind: String, seq: Long) {
        finalizeActiveThinking()
        finalizeActiveAssistant(overrideText = null)
        if (kind in HOST_LOST_KINDS) {
            pendingById.clear()
        }
        val text = event.text?.trim().orEmpty()
        if (text.isEmpty() && event.title.isNullOrBlank()) return
        val isError = "error" in kind ||
            "fail" in kind ||
            kind in HOST_LOST_KINDS ||
            event.status.equals("error", ignoreCase = true)
        appendItem(
            FoldedTranscriptItem.System(
                id = "sys-$seq",
                seq = seq,
                title = event.title,
                text = text.ifEmpty { event.title.orEmpty() },
                isError = isError,
                createdAt = event.createdAt,
            ),
        )
    }

    private fun handleFallbackEvent(event: AgentHubEvent, seq: Long) {
        val text = event.text?.trim().orEmpty()
        if (text.isEmpty()) return
        finalizeActiveThinking()
        finalizeActiveAssistant(overrideText = null)
        appendItem(
            FoldedTranscriptItem.System(
                id = "sys-$seq",
                seq = seq,
                title = event.title ?: event.kind.takeIf { it.isNotBlank() },
                text = text,
                isError = false,
                createdAt = event.createdAt,
            ),
        )
    }

    private fun appendItem(item: FoldedTranscriptItem) {
        items += item
        trimItemsToCap()
    }

    private fun trimItemsToCap() {
        if (items.size <= MAX_ITEMS) return
        val excess = items.size - MAX_ITEMS
        items.subList(0, excess).clear()
        if (activeAssistantBaseIndex >= 0) {
            activeAssistantBaseIndex = (activeAssistantBaseIndex - excess).coerceAtLeast(0)
        }
        if (activeThinkingIndex >= 0) {
            activeThinkingIndex -= excess
            if (activeThinkingIndex < 0) {
                clearActiveThinking()
            }
        }
    }

    private fun removeSyntheticPendingSeeds() {
        pendingById.remove(SYNTHETIC_PENDING_KEY)
        pendingById.keys.filter { it.startsWith(SYNTHETIC_EVENT_PREFIX) }.forEach { pendingById.remove(it) }
    }

    private fun clearActiveAssistant() {
        activeAssistantBuffer = null
        activeAssistantBaseIndex = -1
        activeAssistantFirstSeq = 0L
        activeAssistantCreatedAt = null
    }

    private fun clearActiveThinking() {
        activeThinkingBuffer = null
        activeThinkingIndex = -1
    }

    companion object {
        const val MAX_ITEMS = 500
        const val MAX_STREAM_BUFFER_CHARS = 128 * 1024

        private const val SYNTHETIC_PENDING_KEY = "__pending_placeholder__"
        private const val SYNTHETIC_EVENT_PREFIX = "__event_placeholder_"

        private val IGNORED_KINDS = setOf(
            "ping", "pong", "heartbeat", "keepalive", "noop", "turn_start", "turn/started", "status", "session/status",
        )
        private val TERMINAL_INTERVENTION_STATUSES = setOf(
            "approved", "denied", "rejected", "resolved", "answered",
            "cancelled", "canceled", "expired", "completed", "done", "dismissed",
        )
        private val INTERVENTION_OPEN_KINDS = setOf(
            "approval", "approval_request", "approval_requested", "approval_required",
            "permission_request", "tool_approval",
            "approval/requested", "approval/request", "approval/required",
            "input_request", "question", "question_requested", "clarify", "ask_user", "intervention",
            "question/requested", "question/request",
        )
        private val INTERVENTION_RESOLVE_KINDS = setOf(
            "approval_resolved", "approval_response", "approval_decision",
            "approval_approved", "approval_denied", "approved", "denied",
            "approval/resolved", "approval/approved", "approval/denied", "approval/response",
            "intervention_resolved", "input_resolved", "question_answered", "question_resolved",
            "clarify_resolved", "question/answered", "question/resolved",
        )
        private val THINKING_DELTA_KINDS = setOf(
            "thinking_delta", "reasoning_delta", "thought_delta",
            "item/reasoning/delta", "item/reasoning/summarytextdelta", "item/thinking/delta",
        )
        private val THINKING_FINAL_KINDS = setOf(
            "thinking", "reasoning", "thought", "thinking_done", "thinking_end",
            "item/reasoning", "item/reasoning/completed", "item/thinking/completed",
        )
        private val ASSISTANT_DELTA_KINDS = setOf(
            "delta", "text_delta", "assistant_delta", "content_delta", "message_delta", "chunk", "token",
            "item/agentmessage/delta", "item/agent_message/delta",
        )
        private val TURN_BOUNDARY_KINDS = setOf(
            "turn_complete", "turn_completed", "turn_end", "message_end", "assistant_end", "done",
            "turn/completed", "turn/end",
        )
        private val TURN_COMPLETED_CLEAR_KINDS = setOf(
            "turn_complete", "turn_completed", "turn_end", "done",
            "turn/completed", "turn/end",
        )
        private val HOST_LOST_KINDS = setOf(
            "host_lost", "host/lost",
        )
        private val TOOL_KINDS = setOf(
            "tool", "tool_call", "tool_use", "tool_result", "tool_output",
            "command", "command_result", "exec", "bash", "diff", "patch", "file_diff",
            "item/commandexecution", "item/commandexecution/started",
            "item/commandexecution/outputdelta", "item/commandexecution/completed",
            "item/filechange", "item/filechange/started", "item/filechange/completed",
        )
        private val INTERRUPT_KINDS = setOf(
            "interrupt", "interrupted", "turn_interrupted", "cancelled", "aborted",
            "turn/interrupted", "turn/cancelled",
        )

        /** Convenience stateless helper for folding a full list of events in one pass. */
        fun foldAll(
            events: List<AgentHubEvent>,
            expectedHubSessionId: String? = null,
        ): AgentHubTranscriptState = AgentHubTranscriptFold(expectedHubSessionId).apply(events)

        /** Splits a tool payload on `"\n\n〔结果〕\n"` into `(commandOrDiff, resultOrNull)`. */
        fun splitToolPayload(raw: String?): Pair<String, String?> = splitAgentHubToolPayload(raw)

        /** Heuristic check for unified diff payloads. */
        fun looksLikeUnifiedDiff(text: String): Boolean = looksLikeAgentHubUnifiedDiff(text)

        private fun isInterventionOpening(kind: String): Boolean = kind in INTERVENTION_OPEN_KINDS

        private fun isInterventionResolution(kind: String, status: String?): Boolean {
            if (kind in INTERVENTION_RESOLVE_KINDS) return true
            val normalizedStatus = status?.trim()?.lowercase()
            if (kind in INTERVENTION_OPEN_KINDS && normalizedStatus != null && normalizedStatus in TERMINAL_INTERVENTION_STATUSES) {
                return true
            }
            return false
        }

        private fun isInterruptEvent(kind: String): Boolean = kind in INTERRUPT_KINDS
        private fun isThinkingDeltaEvent(kind: String): Boolean = kind in THINKING_DELTA_KINDS
        private fun isFinalThinkingEvent(kind: String): Boolean = kind in THINKING_FINAL_KINDS
        private fun isAssistantDeltaEvent(kind: String): Boolean = kind in ASSISTANT_DELTA_KINDS
        private fun isTurnBoundaryEvent(kind: String): Boolean = kind in TURN_BOUNDARY_KINDS
        private fun isToolEvent(kind: String): Boolean =
            kind in TOOL_KINDS ||
                kind.startsWith("item/commandexecution/") ||
                kind.startsWith("item/filechange/")

        private fun isSubagentEvent(kind: String, event: AgentHubEvent): Boolean =
            "subagent" in kind || "delegate" in kind || !event.subagentId.isNullOrBlank()

        private fun isUserEvent(kind: String, role: String?): Boolean =
            kind == "user" || kind == "prompt" || kind == "user_message" ||
                kind == "item/usermessage" || kind == "item/usermessage/completed" ||
                (kind == "message" && role == "user")

        private fun isAssistantFinalEvent(kind: String, role: String?): Boolean =
            kind == "assistant" || kind == "assistant_message" || kind == "response" || kind == "final" ||
                kind == "item/agentmessage" || kind == "item/agentmessage/completed" ||
                (kind == "message" && (role == "assistant" || role == null))

        private fun isSystemOrErrorEvent(kind: String): Boolean =
            kind == "system" || kind == "error" || kind == "turn_error" || kind == "turn/error" ||
                kind == "turn/failed" || kind == "notice" || kind == "warning" || kind in HOST_LOST_KINDS
    }
}
