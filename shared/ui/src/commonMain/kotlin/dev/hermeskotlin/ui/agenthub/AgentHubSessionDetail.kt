package dev.hermeskotlin.ui.agenthub

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Bot
import com.composables.icons.lucide.Brain
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.CircleAlert
import com.composables.icons.lucide.CircleStop
import com.composables.icons.lucide.FileDiff
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.MessageSquare
import com.composables.icons.lucide.RefreshCw
import com.composables.icons.lucide.Send
import com.composables.icons.lucide.SquareTerminal
import com.composeunstyled.Text
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.agenthub.AgentHubAuthExpiredReason
import dev.hermeskotlin.core.agenthub.AgentHubSession
import dev.hermeskotlin.core.agenthub.AgentHubTranscriptState
import dev.hermeskotlin.core.agenthub.FoldedTranscriptItem
import dev.hermeskotlin.designsystem.accent
import dev.hermeskotlin.designsystem.accentSoft
import dev.hermeskotlin.designsystem.accentText
import dev.hermeskotlin.designsystem.background
import dev.hermeskotlin.designsystem.body
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonSize
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.IconButton
import dev.hermeskotlin.designsystem.components.Spinner
import dev.hermeskotlin.designsystem.components.Surface
import dev.hermeskotlin.designsystem.components.TextField
import dev.hermeskotlin.designsystem.components.halo
import dev.hermeskotlin.designsystem.components.handCursor
import dev.hermeskotlin.designsystem.danger
import dev.hermeskotlin.designsystem.dangerSoft
import dev.hermeskotlin.designsystem.label as labelStyle
import dev.hermeskotlin.designsystem.onAccent
import dev.hermeskotlin.designsystem.onUserBubble
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusLarge
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.surface
import dev.hermeskotlin.designsystem.surface2
import dev.hermeskotlin.designsystem.text as textColor
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.designsystem.userBubble
import dev.hermeskotlin.designsystem.userBubbleStroke
import dev.hermeskotlin.designsystem.well
import dev.hermeskotlin.ui.components.EmptyState
import dev.hermeskotlin.ui.resources.*
import dev.hermeskotlin.ui.sessions.SubpageHeader
import org.jetbrains.compose.resources.stringResource

/**
 * Live remote conversation detail view for an AgentHub session:
 * collapsible `<thinking>` blocks, structured tool/diff cards, pending intervention bar
 * (Approve/Deny or Question options + custom answer), interrupt control, and prompt composer.
 */
@Composable
internal fun AgentHubSessionDetail(
    session: AgentHubSession,
    runnerName: String,
    transcript: AgentHubTranscriptState,
    promptField: TextFieldState,
    isLoading: Boolean,
    isSendingPrompt: Boolean,
    isInterrupting: Boolean,
    busyInterventionIds: Set<String>,
    isSessionExpired: Boolean = false,
    authExpiredReason: AgentHubAuthExpiredReason? = null,
    errorMessage: String?,
    statusBanner: String?,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onReauthenticate: () -> Unit = {},
    onSendPrompt: () -> Unit,
    onRespondApproval: (requestId: String, decision: String) -> Unit,
    onAnswerQuestion: (requestId: String, answer: String) -> Unit,
    onInterrupt: () -> Unit,
    onDismissError: () -> Unit,
    onDismissBanner: () -> Unit,
) {
    val listState = rememberLazyListState()
    val subtitle = buildList {
        if (runnerName.isNotBlank()) add(runnerName)
        if (session.provider.isNotBlank()) add(session.provider.replaceFirstChar { it.uppercase() })
        if (session.workspaceDisplay.isNotBlank()) add(session.workspaceDisplay)
    }.joinToString(" · ")

    LaunchedEffect(session.key, transcript.items.isNotEmpty()) {
        if (transcript.items.isNotEmpty()) {
            listState.scrollToItem(transcript.items.lastIndex)
        }
    }

    LaunchedEffect(transcript.items.size, transcript.lastSeq) {
        if (transcript.items.isNotEmpty()) {
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            if (transcript.items.size <= 3 || lastVisible >= transcript.items.lastIndex - 2) {
                listState.animateScrollToItem(transcript.items.lastIndex)
            }
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Theme[colors][background])
            .halo()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .imePadding(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(Modifier.widthIn(max = 760.dp).fillMaxSize()) {
            SubpageHeader(
                title = session.displayTitle,
                subtitle = subtitle.ifBlank { null },
                onBack = onBack,
                actions = {
                    if (session.isRunning || transcript.isStreaming) {
                        Button(
                            text = stringResource(Res.string.agenthub_stop),
                            onClick = onInterrupt,
                            variant = ButtonVariant.Danger,
                            size = ButtonSize.Small,
                            loading = isInterrupting,
                            leadingIcon = Lucide.CircleStop,
                        )
                    } else {
                        IconButton(
                            icon = Lucide.CircleStop,
                            contentDescription = stringResource(Res.string.agenthub_interrupt_turn),
                            onClick = onInterrupt,
                            enabled = !isInterrupting,
                            tint = Theme[colors][textSecondary],
                        )
                    }
                    if (isLoading) {
                        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                            Spinner(Modifier.size(18.dp))
                        }
                    } else {
                        IconButton(
                            icon = Lucide.RefreshCw,
                            contentDescription = stringResource(Res.string.agenthub_refresh_transcript),
                            onClick = onRefresh,
                            tint = Theme[colors][textSecondary],
                        )
                    }
                },
            )

            if (isSessionExpired) {
                SessionExpiredBanner(
                    reason = authExpiredReason,
                    onReauthenticate = onReauthenticate,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                )
            } else if (errorMessage != null) {
                DetailNoticeStrip(
                    text = errorMessage,
                    isError = true,
                    onDismiss = onDismissError,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                )
            } else if (statusBanner != null) {
                DetailNoticeStrip(
                    text = statusBanner,
                    isError = false,
                    onDismiss = onDismissBanner,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                )
            }

            Box(Modifier.weight(1f).fillMaxWidth()) {
                when {
                    isLoading && transcript.items.isEmpty() -> {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Spinner(Modifier.size(28.dp))
                        }
                    }
                    transcript.items.isEmpty() -> {
                        EmptyState(
                            icon = Lucide.MessageSquare,
                            title = stringResource(Res.string.agenthub_no_messages_title),
                            body = stringResource(Res.string.agenthub_no_messages_body),
                        )
                    }
                    else -> {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            items(transcript.items, key = { it.id }) { item ->
                                TranscriptItemRow(item)
                            }
                        }
                    }
                }
            }

            if (transcript.pendingInterventions.isNotEmpty()) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    transcript.pendingInterventions.forEach { intervention ->
                        PendingInterventionCard(
                            intervention = intervention,
                            busy = intervention.requestId.isNotEmpty() && intervention.requestId in busyInterventionIds,
                            onApprove = { onRespondApproval(intervention.requestId, "approve") },
                            onDeny = { onRespondApproval(intervention.requestId, "deny") },
                            onAnswerQuestion = { answer -> onAnswerQuestion(intervention.requestId, answer) },
                        )
                    }
                }
            }

            PromptComposerBar(
                promptField = promptField,
                isSending = isSendingPrompt,
                onSend = onSendPrompt,
            )
        }
    }
}

@Composable
private fun TranscriptItemRow(item: FoldedTranscriptItem) {
    when (item) {
        is FoldedTranscriptItem.User -> UserTranscriptBubble(item)
        is FoldedTranscriptItem.Assistant -> AssistantTranscriptCard(item)
        is FoldedTranscriptItem.Thinking -> CollapsibleThinkingCard(item)
        is FoldedTranscriptItem.ToolCall -> ToolCallDiffCard(item)
        is FoldedTranscriptItem.Subagent -> SubagentTranscriptCard(item)
        is FoldedTranscriptItem.System -> SystemTranscriptNotice(item)
    }
}

@Composable
private fun UserTranscriptBubble(item: FoldedTranscriptItem.User) {
    val shape = RoundedCornerShape(Theme[radii][radiusLarge])
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        SelectionContainer {
            Box(
                Modifier
                    .widthIn(max = 560.dp)
                    .clip(shape)
                    .background(Theme[colors][userBubble], shape)
                    .border(1.dp, Theme[colors][userBubbleStroke], shape)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Text(
                    item.text,
                    style = Theme[typography][body],
                    color = Theme[colors][onUserBubble],
                )
            }
        }
    }
}

@Composable
private fun AssistantTranscriptCard(item: FoldedTranscriptItem.Assistant) {
    Surface(Modifier.fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            SelectionContainer {
                Text(
                    item.text,
                    style = Theme[typography][body],
                    color = Theme[colors][textColor],
                )
            }
            if (item.isStreaming) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Spinner(Modifier.size(12.dp))
                    Text(
                        stringResource(Res.string.agenthub_streaming),
                        style = Theme[typography][caption],
                        color = Theme[colors][textTertiary],
                    )
                }
            }
        }
    }
}

@Composable
private fun CollapsibleThinkingCard(item: FoldedTranscriptItem.Thinking) {
    var expanded by rememberSaveable(item.id) { mutableStateOf(false) }
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Theme[colors][surface2], shape)
            .border(1.dp, Theme[colors][stroke], shape)
            .animateContentSize(),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .handCursor()
                .clickable { expanded = !expanded }
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            UnstyledIcon(
                Lucide.Brain,
                contentDescription = null,
                tint = Theme[colors][accentText],
                modifier = Modifier.size(15.dp),
            )
            Text(
                stringResource(if (item.isStreaming) Res.string.agenthub_thinking else Res.string.agenthub_reasoning),
                style = Theme[typography][labelStyle].copy(fontWeight = FontWeight.Medium),
                color = Theme[colors][textSecondary],
                modifier = Modifier.weight(1f),
            )
            if (item.isStreaming) {
                Spinner(Modifier.size(12.dp))
            }
            UnstyledIcon(
                if (expanded) Lucide.ChevronDown else Lucide.ChevronRight,
                contentDescription = stringResource(
                    if (expanded) Res.string.agenthub_collapse_reasoning else Res.string.agenthub_expand_reasoning,
                ),
                tint = Theme[colors][textTertiary],
                modifier = Modifier.size(16.dp),
            )
        }
        if (expanded) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .background(Theme[colors][well])
                    .padding(12.dp),
            ) {
                SelectionContainer {
                    Text(
                        item.text,
                        style = Theme[typography][bodySmall],
                        color = Theme[colors][textSecondary],
                    )
                }
            }
        }
    }
}

@Composable
private fun ToolCallDiffCard(item: FoldedTranscriptItem.ToolCall) {
    var expanded by rememberSaveable(item.id) { mutableStateOf(item.isDiff || item.result == null) }
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Theme[colors][surface], shape)
            .border(1.dp, Theme[colors][stroke], shape)
            .animateContentSize(),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .handCursor()
                .clickable { expanded = !expanded }
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            UnstyledIcon(
                if (item.isDiff) Lucide.FileDiff else Lucide.SquareTerminal,
                contentDescription = null,
                tint = Theme[colors][accentText],
                modifier = Modifier.size(16.dp),
            )
            Text(
                item.title,
                style = Theme[typography][labelStyle].copy(fontWeight = FontWeight.Medium),
                color = Theme[colors][textColor],
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            item.status?.takeIf { it.isNotBlank() }?.let { statusText ->
                val isErr = statusText.equals("error", true) || statusText.equals("failed", true)
                Text(
                    localizedAgentHubStatus(statusText),
                    style = Theme[typography][caption],
                    color = Theme[colors][if (isErr) danger else textTertiary],
                    modifier = Modifier
                        .background(
                            Theme[colors][if (isErr) dangerSoft else surface2],
                            CircleShape,
                        )
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                )
            }
            UnstyledIcon(
                if (expanded) Lucide.ChevronDown else Lucide.ChevronRight,
                contentDescription = stringResource(
                    if (expanded) Res.string.agenthub_collapse_tool_output else Res.string.agenthub_expand_tool_output,
                ),
                tint = Theme[colors][textTertiary],
                modifier = Modifier.size(16.dp),
            )
        }
        if (expanded) {
            Column(
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (item.commandOrDiff.isNotBlank()) {
                    CodeRecessedBlock(
                        label = stringResource(
                            if (item.isDiff) Res.string.agenthub_label_diff else Res.string.agenthub_label_command,
                        ),
                        content = item.commandOrDiff,
                        highlightDiff = item.isDiff,
                    )
                }
                val resultText = item.result
                if (!resultText.isNullOrBlank()) {
                    CodeRecessedBlock(
                        label = stringResource(Res.string.agenthub_label_result),
                        content = resultText,
                        highlightDiff = false,
                    )
                }
            }
        }
    }
}

@Composable
private fun SubagentTranscriptCard(item: FoldedTranscriptItem.Subagent) {
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Theme[colors][accentSoft], shape)
            .border(1.dp, Theme[colors][stroke], shape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            UnstyledIcon(
                Lucide.Bot,
                contentDescription = null,
                tint = Theme[colors][accentText],
                modifier = Modifier.size(15.dp),
            )
            Text(
                item.title,
                style = Theme[typography][labelStyle].copy(fontWeight = FontWeight.SemiBold),
                color = Theme[colors][textColor],
                modifier = Modifier.weight(1f),
            )
            item.status?.takeIf { it.isNotBlank() }?.let { status ->
                Text(
                    localizedAgentHubStatus(status),
                    style = Theme[typography][caption],
                    color = Theme[colors][accentText],
                )
            }
        }
        if (item.text.isNotBlank()) {
            Text(
                item.text,
                style = Theme[typography][bodySmall],
                color = Theme[colors][textSecondary],
            )
        }
    }
}

@Composable
private fun SystemTranscriptNotice(item: FoldedTranscriptItem.System) {
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    val bg = Theme[colors][if (item.isError) dangerSoft else surface2]
    val fg = Theme[colors][if (item.isError) danger else textTertiary]
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(bg, shape)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (item.isError) {
            UnstyledIcon(Lucide.CircleAlert, contentDescription = null, tint = fg, modifier = Modifier.size(15.dp))
        }
        Text(
            item.text,
            style = Theme[typography][bodySmall],
            color = fg,
        )
    }
}

@Composable
private fun PromptComposerBar(
    promptField: TextFieldState,
    isSending: Boolean,
    onSend: () -> Unit,
) {
    val canSend = promptField.text.toString().isNotBlank() && !isSending
    Row(
        Modifier
            .fillMaxWidth()
            .background(Theme[colors][background])
            .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        TextField(
            state = promptField,
            placeholder = stringResource(Res.string.agenthub_prompt_placeholder),
            singleLine = false,
            maxLines = 4,
            enabled = !isSending,
            modifier = Modifier.weight(1f),
        )
        if (isSending) {
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                Spinner(Modifier.size(20.dp))
            }
        } else {
            IconButton(
                icon = Lucide.Send,
                contentDescription = stringResource(Res.string.agenthub_send_prompt),
                onClick = onSend,
                enabled = canSend,
                tint = Theme[colors][onAccent],
                containerColor = Theme[colors][accent],
            )
        }
    }
}
