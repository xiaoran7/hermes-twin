package dev.hermeskotlin.core.agenthub

internal sealed interface ParsedSegment {
    data class Thinking(val text: String, val isStreaming: Boolean) : ParsedSegment
    data class AssistantText(val text: String, val isStreaming: Boolean) : ParsedSegment
}

private const val THINKING_OPEN = "<thinking>"
private const val THINKING_CLOSE = "</thinking>"
private const val THINK_OPEN = "<think>"
private const val THINK_CLOSE = "</think>"
private val OPEN_THINK_TAGS = listOf(THINKING_OPEN, THINK_OPEN)

private data class ThinkTagMatch(val index: Int, val openTag: String, val closeTag: String)
private data class ThinkOpenScan(val match: ThinkTagMatch?, val endsInFence: Boolean)

/**
 * Splits raw assistant text containing zero or more `<think>...</think>` or `<thinking>...</thinking>`
 * blocks into ordered thinking and prose segments while ignoring tags inside fenced code blocks (`` ``` ``).
 * Uses case-insensitive index matching directly on [raw] to avoid Unicode `.lowercase()` length shifts.
 */
internal fun splitThinkingSegments(raw: String, streaming: Boolean): List<ParsedSegment> {
    if (raw.isEmpty()) return emptyList()
    val result = mutableListOf<ParsedSegment>()
    var cursor = 0

    while (cursor < raw.length) {
        val scan = findNextThinkingOpen(raw, cursor)
        val match = scan.match
        if (match == null) {
            val tail = raw.substring(cursor)
            val cleaned = if (streaming && !scan.endsInFence) {
                stripTrailingTagPrefix(tail, OPEN_THINK_TAGS)
            } else {
                tail
            }
            if (cleaned.isNotBlank()) {
                result += ParsedSegment.AssistantText(cleaned.trim(), isStreaming = streaming)
            }
            break
        }

        if (match.index > cursor) {
            val before = raw.substring(cursor, match.index).trim()
            if (before.isNotEmpty()) {
                result += ParsedSegment.AssistantText(before, isStreaming = false)
            }
        }

        val contentStart = match.index + match.openTag.length
        val closeIdx = raw.indexOf(match.closeTag, startIndex = contentStart, ignoreCase = true)
        if (closeIdx < 0) {
            val tailThink = raw.substring(contentStart)
            val cleanedThink = if (streaming) stripTrailingTagPrefix(tailThink, listOf(match.closeTag)) else tailThink
            if (cleanedThink.isNotBlank()) {
                result += ParsedSegment.Thinking(cleanedThink.trim(), isStreaming = streaming)
            }
            break
        }

        val thought = raw.substring(contentStart, closeIdx).trim()
        if (thought.isNotEmpty()) {
            result += ParsedSegment.Thinking(thought, isStreaming = false)
        }
        cursor = closeIdx + match.closeTag.length
    }

    return result
}

private fun findNextThinkingOpen(raw: String, startIndex: Int): ThinkOpenScan {
    var i = startIndex
    var inFence = false
    var atLineStart = startIndex == 0 || raw[startIndex - 1] == '\n'
    while (i < raw.length) {
        if (atLineStart) {
            var ws = i
            while (ws < raw.length && (raw[ws] == ' ' || raw[ws] == '\t')) ws++
            if (raw.startsWith("```", startIndex = ws)) {
                inFence = !inFence
                val nl = raw.indexOf('\n', startIndex = ws + 3)
                if (nl < 0) return ThinkOpenScan(match = null, endsInFence = inFence)
                i = nl + 1
                atLineStart = true
                continue
            }
        }
        if (!inFence && raw[i] == '<') {
            if (raw.regionMatches(i, THINKING_OPEN, 0, THINKING_OPEN.length, ignoreCase = true)) {
                return ThinkOpenScan(ThinkTagMatch(i, THINKING_OPEN, THINKING_CLOSE), endsInFence = false)
            }
            if (raw.regionMatches(i, THINK_OPEN, 0, THINK_OPEN.length, ignoreCase = true)) {
                return ThinkOpenScan(ThinkTagMatch(i, THINK_OPEN, THINK_CLOSE), endsInFence = false)
            }
        }
        atLineStart = raw[i] == '\n'
        i++
    }
    return ThinkOpenScan(match = null, endsInFence = inFence)
}

/** Strips an incomplete trailing prefix of any tag in [tags] (e.g. `"<thin"` or `"</think"`) while streaming. */
private fun stripTrailingTagPrefix(text: String, tags: List<String>): String {
    val maxTagLen = tags.maxOfOrNull { it.length } ?: return text
    val maxCheck = minOf(text.length, maxTagLen - 1)
    for (len in maxCheck downTo 1) {
        val suffix = text.substring(text.length - len)
        if (tags.any { tag -> len < tag.length && tag.startsWith(suffix, ignoreCase = true) }) {
            return text.substring(0, text.length - len)
        }
    }
    return text
}

internal fun splitAgentHubToolPayload(raw: String?): Pair<String, String?> {
    if (raw.isNullOrEmpty()) return "" to null
    val normalized = raw.replace("\r\n", "\n")
    val sepIndex = normalized.indexOf(AGENTHUB_TOOL_RESULT_SEPARATOR)
    if (sepIndex < 0) return normalized.trimEnd() to null
    val commandPart = normalized.substring(0, sepIndex).trimEnd()
    val resultPart = normalized.substring(sepIndex + AGENTHUB_TOOL_RESULT_SEPARATOR.length).trimStart()
    return commandPart to resultPart
}

internal fun looksLikeAgentHubUnifiedDiff(text: String): Boolean {
    if (text.isBlank()) return false
    if (text.startsWith("diff --git ") || "\ndiff --git " in text) return true
    if ("@@ " in text && ("--- " in text || "+++ " in text)) return true
    return false
}

internal fun appendBoundedBuffer(buffer: StringBuilder, chunk: String) {
    val remaining = AgentHubTranscriptFold.MAX_STREAM_BUFFER_CHARS - buffer.length
    if (remaining <= 0) return
    if (chunk.length <= remaining) {
        buffer.append(chunk)
    } else {
        buffer.append(chunk, 0, remaining)
    }
}

internal fun appendBoundedResultString(existing: String, chunk: String): String {
    val remaining = AgentHubTranscriptFold.MAX_STREAM_BUFFER_CHARS - existing.length
    if (remaining <= 0) return existing
    return if (chunk.length <= remaining) existing + chunk else existing + chunk.substring(0, remaining)
}
