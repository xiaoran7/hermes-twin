package dev.hermeskotlin.core.agenthub

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AgentHubTranscriptFoldTest {

    @Test
    fun extractsInlineThinkingAndThinkTagsWithUnicodeAndIgnoresFencedCodeBlocks() {
        val state = AgentHubTranscriptFold.foldAll(
            listOf(
                AgentHubEvent(seq = 1, kind = "user", text = "Show an example"),
                AgentHubEvent(
                    seq = 2,
                    kind = "assistant",
                    text = buildString {
                        append("İstanbul \u0130stanbul\n")
                        append("```xml\n")
                        append("<think>literal inside code fence</think>\n")
                        append("<thinking>also literal inside fence</thinking>\n")
                        append("```\n")
                        append("<THINK>Real short tag reasoning.</THINK>\n")
                        append("<thinking>Real long tag reasoning.</thinking>\n")
                        append("Final visible answer.")
                    },
                ),
            ),
        )

        assertEquals(5, state.items.size)
        assertIs<FoldedTranscriptItem.User>(state.items[0])

        val introWithFence = assertIs<FoldedTranscriptItem.Assistant>(state.items[1])
        assertTrue("<think>literal inside code fence</think>" in introWithFence.text)
        assertTrue("<thinking>also literal inside fence</thinking>" in introWithFence.text)

        val thinkShort = assertIs<FoldedTranscriptItem.Thinking>(state.items[2])
        assertEquals("Real short tag reasoning.", thinkShort.text)

        val thinkLong = assertIs<FoldedTranscriptItem.Thinking>(state.items[3])
        assertEquals("Real long tag reasoning.", thinkLong.text)

        val answer = assertIs<FoldedTranscriptItem.Assistant>(state.items[4])
        assertEquals("Final visible answer.", answer.text)
    }

    @Test
    fun foldsDedicatedThinkingDeltasWithoutDuplicatingFinalThinkingAndFinalizesActiveAssistant() {
        val fold = AgentHubTranscriptFold()

        val streaming = fold.apply(
            listOf(
                AgentHubEvent(seq = 1, kind = "thinking_delta", text = "Checking logs"),
                AgentHubEvent(seq = 2, kind = "thinking_delta", text = " and config."),
            ),
        )
        assertEquals(1, streaming.items.size)
        val liveThinking = assertIs<FoldedTranscriptItem.Thinking>(streaming.items.single())
        assertEquals("Checking logs and config.", liveThinking.text)
        assertTrue(liveThinking.isStreaming)
        assertTrue(streaming.isStreaming)

        val finalized = fold.apply(
            listOf(
                AgentHubEvent(seq = 3, kind = "thinking", text = "Checking logs and config."),
                AgentHubEvent(seq = 4, kind = "delta", text = "Partial assistant text"),
                AgentHubEvent(seq = 5, kind = "thinking", text = "Second thought after assistant delta"),
            ),
        )
        assertEquals(3, finalized.items.size)
        val doneThinking = assertIs<FoldedTranscriptItem.Thinking>(finalized.items[0])
        assertEquals("Checking logs and config.", doneThinking.text)
        assertFalse(doneThinking.isStreaming)

        val reply = assertIs<FoldedTranscriptItem.Assistant>(finalized.items[1])
        assertEquals("Partial assistant text", reply.text)
        assertFalse(reply.isStreaming, "handleFinalThinking must finalize active streaming assistant")

        val secondThink = assertIs<FoldedTranscriptItem.Thinking>(finalized.items[2])
        assertEquals("Second thought after assistant delta", secondThink.text)
        assertFalse(finalized.isStreaming)
    }

    @Test
    fun splitsToolAndDiffPayloadsOnResultSeparator() {
        val shellPayload = "git status -sb${AGENTHUB_TOOL_RESULT_SEPARATOR}## main...origin/main\n M README.md"
        val diffPayload = buildString {
            append("diff --git a/App.kt b/App.kt\n")
            append("--- a/App.kt\n")
            append("+++ b/App.kt\n")
            append("@@ -1,2 +1,2 @@\n")
            append("-val old = 1\n")
            append("+val fresh = 2")
            append(AGENTHUB_TOOL_RESULT_SEPARATOR)
            append("Patch applied cleanly.")
        }

        val state = AgentHubTranscriptFold.foldAll(
            listOf(
                AgentHubEvent(seq = 1, kind = "tool_call", title = "Shell", toolName = "bash", text = shellPayload, status = "ok"),
                AgentHubEvent(seq = 2, kind = "tool", title = "Apply patch", text = diffPayload, status = "ok"),
            ),
        )

        assertEquals(2, state.items.size)

        val shell = assertIs<FoldedTranscriptItem.ToolCall>(state.items[0])
        assertEquals("git status -sb", shell.commandOrDiff)
        assertEquals("## main...origin/main\n M README.md", shell.result)
        assertFalse(shell.isDiff)

        val diff = assertIs<FoldedTranscriptItem.ToolCall>(state.items[1])
        assertTrue(diff.isDiff)
        assertTrue(diff.commandOrDiff.startsWith("diff --git a/App.kt b/App.kt"))
        assertEquals("Patch applied cleanly.", diff.result)
    }

    @Test
    fun mergesToolResultByCallIdAndDoesNotCorruptUnrelatedToolCallOnMismatch() {
        val state = AgentHubTranscriptFold.foldAll(
            listOf(
                AgentHubEvent(seq = 1, kind = "tool_call", callId = "call-7", toolName = "pytest", command = "pytest -q", status = "running"),
                AgentHubEvent(seq = 2, kind = "tool_result", callId = "call-unmatched", text = "orphan output", status = "completed"),
                AgentHubEvent(seq = 3, kind = "tool_result", callId = "call-7", text = "12 passed in 0.4s", status = "completed"),
            ),
        )

        assertEquals(2, state.items.size)
        val first = assertIs<FoldedTranscriptItem.ToolCall>(state.items[0])
        assertEquals("call-7", first.callId)
        assertEquals("pytest -q", first.commandOrDiff)
        assertEquals("12 passed in 0.4s", first.result)

        val orphan = assertIs<FoldedTranscriptItem.ToolCall>(state.items[1])
        assertEquals("call-unmatched", orphan.callId)
        assertEquals("orphan output", orphan.result)
    }

    @Test
    fun foldsV289SlashEventKindsIncludingStreamingCommandOutput() {
        val state = AgentHubTranscriptFold.foldAll(
            listOf(
                AgentHubEvent(seq = 1, kind = "item/reasoning/delta", text = "Planning "),
                AgentHubEvent(seq = 2, kind = "item/reasoning/delta", text = "checks"),
                AgentHubEvent(seq = 3, kind = "item/commandExecution/started", callId = "cmd-1", command = "cargo test"),
                AgentHubEvent(seq = 4, kind = "item/commandExecution/outputDelta", callId = "cmd-1", result = "line 1\n"),
                AgentHubEvent(seq = 5, kind = "item/commandExecution/outputDelta", callId = "cmd-1", result = "line 2\n"),
                AgentHubEvent(seq = 6, kind = "item/commandExecution/completed", callId = "cmd-1", result = "line 1\nline 2\nok", status = "completed"),
                AgentHubEvent(seq = 7, kind = "item/agentMessage/delta", text = "All tests "),
                AgentHubEvent(seq = 8, kind = "item/agentMessage/delta", text = "passed."),
                AgentHubEvent(seq = 9, kind = "turn/completed"),
            ),
        )

        assertEquals(3, state.items.size)
        assertEquals("Planning checks", assertIs<FoldedTranscriptItem.Thinking>(state.items[0]).text)
        val tool = assertIs<FoldedTranscriptItem.ToolCall>(state.items[1])
        assertEquals("cargo test", tool.commandOrDiff)
        assertEquals("line 1\nline 2\nok", tool.result)
        assertEquals("completed", tool.status)
        val msg = assertIs<FoldedTranscriptItem.Assistant>(state.items[2])
        assertEquals("All tests passed.", msg.text)
        assertFalse(msg.isStreaming)
    }

    @Test
    fun coalescesStreamingDeltasIncludingSplitThinkingTagsWithoutDuplicatingFinalMessage() {
        val fold = AgentHubTranscriptFold()

        val step1 = fold.apply(AgentHubEvent(seq = 1, kind = "delta", text = "<thin"))
        assertTrue(step1.items.isEmpty())
        assertTrue(step1.isStreaming)

        val step2 = fold.apply(AgentHubEvent(seq = 2, kind = "delta", text = "king>Plan step 1"))
        val midThink = assertIs<FoldedTranscriptItem.Thinking>(step2.items.single())
        assertEquals("Plan step 1", midThink.text)
        assertTrue(midThink.isStreaming)

        val step3 = fold.apply(
            listOf(
                AgentHubEvent(seq = 3, kind = "delta", text = "</thinking>Ready to "),
                AgentHubEvent(seq = 4, kind = "delta", text = "deploy."),
            ),
        )
        assertEquals(2, step3.items.size)
        assertFalse(assertIs<FoldedTranscriptItem.Thinking>(step3.items[0]).isStreaming)
        val liveReply = assertIs<FoldedTranscriptItem.Assistant>(step3.items[1])
        assertEquals("Ready to deploy.", liveReply.text)
        assertTrue(liveReply.isStreaming)

        val done = fold.apply(
            listOf(
                AgentHubEvent(seq = 5, kind = "assistant", text = "<thinking>Plan step 1</thinking>Ready to deploy."),
                AgentHubEvent(seq = 6, kind = "turn_complete"),
                AgentHubEvent(seq = 7, kind = "assistant", text = "<thinking>Plan step 1</thinking>Ready to deploy."),
            ),
        )

        assertEquals(2, done.items.size)
        assertEquals("Plan step 1", assertIs<FoldedTranscriptItem.Thinking>(done.items[0]).text)
        val finalReply = assertIs<FoldedTranscriptItem.Assistant>(done.items[1])
        assertEquals("Ready to deploy.", finalReply.text)
        assertFalse(finalReply.isStreaming)
        assertFalse(done.isStreaming)
    }

    @Test
    fun ignoresReplayedEventsWithLowerOrEqualSequenceNumbers() {
        val fold = AgentHubTranscriptFold()
        fold.apply(
            listOf(
                AgentHubEvent(seq = 10, kind = "user", text = "First"),
                AgentHubEvent(seq = 11, kind = "assistant", text = "Second"),
            ),
        )
        val afterReplay = fold.apply(
            listOf(
                AgentHubEvent(seq = 10, kind = "user", text = "First"),
                AgentHubEvent(seq = 11, kind = "assistant", text = "Second"),
                AgentHubEvent(seq = 12, kind = "user", text = "Third"),
            ),
        )

        assertEquals(3, afterReplay.items.size)
        assertEquals(12L, afterReplay.lastSeq)
    }

    @Test
    fun syntheticSeedIsNonActionableUntilRealIdArrivesOrDetailClearsIt() {
        val fold = AgentHubTranscriptFold()

        val seeded = fold.seedPendingApproval(
            AgentHubSession(
                runnerId = "portable-pc",
                hubSessionId = "s-1",
                provider = "codex",
                pendingApproval = AgentHubPendingApproval(requestId = "", title = "Pending shell command"),
            ),
        )
        assertEquals(1, seeded.pendingInterventions.size)
        val placeholder = seeded.pendingInterventions.single()
        assertEquals("", placeholder.requestId, "Must never fabricate a transmittable session-pending-* ID")
        assertFalse(placeholder.isActionable)

        val cleared = fold.clearSyntheticPendingSeed()
        assertTrue(cleared.pendingInterventions.isEmpty())

        fold.seedPendingApproval(
            AgentHubSession(
                runnerId = "portable-pc",
                hubSessionId = "s-1",
                provider = "codex",
                pendingApproval = AgentHubPendingApproval(requestId = "", title = "Pending shell command"),
            ),
        )

        val opened = fold.apply(
            listOf(
                AgentHubEvent(
                    seq = 20,
                    kind = "approval/requested",
                    requestId = "req-exec-1",
                    title = "Run database migration",
                    text = "Requires confirmation before altering schema",
                    command = "alembic upgrade head",
                ),
                AgentHubEvent(
                    seq = 21,
                    kind = "question/requested",
                    requestId = "req-q-2",
                    title = "Choose target environment",
                    options = listOf("sandbox", "staging"),
                ),
            ),
        )
        assertEquals(2, opened.pendingInterventions.size)
        assertEquals("req-exec-1", opened.pendingInterventions[0].requestId)
        assertTrue(opened.pendingInterventions[0].isActionable)
        assertEquals(InterventionKind.Approval, opened.pendingInterventions[0].kind)
        assertEquals("alembic upgrade head", opened.pendingInterventions[0].command)
        assertEquals(InterventionKind.Question, opened.pendingInterventions[1].kind)
        assertTrue(opened.pendingInterventions[1].isActionable)
        assertEquals(listOf("sandbox", "staging"), opened.pendingInterventions[1].options)

        val afterApprove = fold.apply(
            AgentHubEvent(seq = 22, kind = "approval/resolved", requestId = "req-exec-1", status = "approved"),
        )
        assertEquals(1, afterApprove.pendingInterventions.size)
        assertEquals("req-q-2", afterApprove.pendingInterventions.single().requestId)

        val afterInterrupt = fold.apply(AgentHubEvent(seq = 23, kind = "turn/interrupted"))
        assertTrue(afterInterrupt.pendingInterventions.isEmpty())
        val notice = assertIs<FoldedTranscriptItem.System>(afterInterrupt.items.last())
        assertEquals("Turn interrupted.", notice.text)
        assertNull(notice.createdAt)
    }

    @Test
    fun capsItemsAt500AndStreamBuffersAt128KiB() {
        val fold = AgentHubTranscriptFold()
        val bulkEvents = (1L..620L).map { seq ->
            AgentHubEvent(seq = seq, kind = "user", text = "Message #$seq")
        }
        val state = fold.apply(bulkEvents)
        assertEquals(AgentHubTranscriptFold.MAX_ITEMS, state.items.size)
        assertEquals("Message #121", assertIs<FoldedTranscriptItem.User>(state.items.first()).text)
        assertEquals("Message #620", assertIs<FoldedTranscriptItem.User>(state.items.last()).text)

        val chunk = "x".repeat(40_000)
        val streamed = fold.apply(
            listOf(
                AgentHubEvent(seq = 700, kind = "delta", text = chunk),
                AgentHubEvent(seq = 701, kind = "delta", text = chunk),
                AgentHubEvent(seq = 702, kind = "delta", text = chunk),
                AgentHubEvent(seq = 703, kind = "delta", text = chunk),
                AgentHubEvent(seq = 704, kind = "turn_complete"),
            ),
        )
        val lastAssistant = assertIs<FoldedTranscriptItem.Assistant>(streamed.items.last())
        assertEquals(AgentHubTranscriptFold.MAX_STREAM_BUFFER_CHARS, lastAssistant.text.length)
    }

    @Test
    fun handlesLiveUnderscoreInterventionsFiltersForeignSessionEventsAndClearsStalePending() {
        val fold = AgentHubTranscriptFold(expectedHubSessionId = "sess-current")

        // Foreign runner-level event for another session advances lastSeq but does NOT pollute items or pending.
        val afterForeign = fold.apply(
            listOf(
                AgentHubEvent(
                    seq = 10,
                    kind = "approval_requested",
                    requestId = "apr-foreign",
                    title = "Foreign approval",
                    command = "rm -rf /tmp/foreign",
                    hubSessionId = "sess-other",
                ),
            ),
        )
        assertEquals(10L, afterForeign.lastSeq)
        assertTrue(afterForeign.pendingInterventions.isEmpty())
        assertTrue(afterForeign.items.isEmpty())

        // Live underscore events for the current session open and resolve interventions cleanly.
        val afterOpen = fold.apply(
            listOf(
                AgentHubEvent(
                    seq = 11,
                    kind = "approval_requested",
                    requestId = "apr-own-1",
                    title = "Run deploy",
                    command = "./deploy.sh",
                    hubSessionId = "sess-current",
                ),
                AgentHubEvent(
                    seq = 12,
                    kind = "question_requested",
                    requestId = "q-own-2",
                    title = "Region",
                    text = "Pick region",
                    options = listOf("us", "ap"),
                    hubSessionId = "sess-current",
                ),
            ),
        )
        assertEquals(2, afterOpen.pendingInterventions.size)
        assertEquals("./deploy.sh", afterOpen.pendingInterventions[0].command)
        assertEquals(InterventionKind.Question, afterOpen.pendingInterventions[1].kind)
        assertEquals("Pick region", afterOpen.pendingInterventions[1].detail)

        val afterQuestionResolved = fold.apply(
            AgentHubEvent(seq = 13, kind = "question_resolved", requestId = "q-own-2"),
        )
        assertEquals(1, afterQuestionResolved.pendingInterventions.size)
        assertEquals("apr-own-1", afterQuestionResolved.pendingInterventions.single().requestId)

        // turn_completed clears stale unresolved interventions.
        val afterTurnCompleted = fold.apply(
            AgentHubEvent(seq = 14, kind = "turn_completed"),
        )
        assertTrue(afterTurnCompleted.pendingInterventions.isEmpty())

        // host_lost also clears stale unresolved interventions and marks system notice as error.
        fold.apply(
            AgentHubEvent(seq = 15, kind = "approval_requested", requestId = "apr-own-3", title = "Shell"),
        )
        assertEquals(1, fold.snapshot().pendingInterventions.size)
        val afterHostLost = fold.apply(
            AgentHubEvent(seq = 16, kind = "host_lost", text = "Workstation disconnected"),
        )
        assertTrue(afterHostLost.pendingInterventions.isEmpty())
        val errNotice = assertIs<FoldedTranscriptItem.System>(afterHostLost.items.last())
        assertTrue(errNotice.isError)
    }

    @Test
    fun blankSubagentIdFallsBackToSeqKeyWithoutDuplicateLazyColumnKeys() {
        val state = AgentHubTranscriptFold.foldAll(
            listOf(
                AgentHubEvent(seq = 1, kind = "subagent_started", subagentId = "", title = "Worker A"),
                AgentHubEvent(seq = 2, kind = "subagent_started", subagentId = "   ", title = "Worker B"),
            ),
        )
        assertEquals(2, state.items.size)
        assertEquals("subagent-1", state.items[0].id)
        assertEquals("subagent-2", state.items[1].id)
    }
}
