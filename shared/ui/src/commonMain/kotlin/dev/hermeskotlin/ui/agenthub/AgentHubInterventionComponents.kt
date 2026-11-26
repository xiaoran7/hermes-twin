package dev.hermeskotlin.ui.agenthub

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Check
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.MessageCircleQuestion
import com.composables.icons.lucide.Send
import com.composables.icons.lucide.ShieldAlert
import com.composables.icons.lucide.X
import com.composeunstyled.Text
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.agenthub.AgentHubAuthExpiredReason
import dev.hermeskotlin.core.agenthub.AgentHubIntervention
import dev.hermeskotlin.core.agenthub.InterventionKind
import dev.hermeskotlin.designsystem.accentSoft
import dev.hermeskotlin.designsystem.accentText
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.code
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonSize
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.IconButton
import dev.hermeskotlin.designsystem.components.TextField
import dev.hermeskotlin.designsystem.danger
import dev.hermeskotlin.designsystem.dangerSoft
import dev.hermeskotlin.designsystem.eyebrow
import dev.hermeskotlin.designsystem.label as labelStyle
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusLarge
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.radiusSmall
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.success
import dev.hermeskotlin.designsystem.successSoft
import dev.hermeskotlin.designsystem.surface
import dev.hermeskotlin.designsystem.surface2
import dev.hermeskotlin.designsystem.text as textColor
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.designsystem.warning
import dev.hermeskotlin.designsystem.warningSoft
import dev.hermeskotlin.designsystem.well
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun localizedAgentHubStatus(rawStatus: String, hasPendingApproval: Boolean = false): String {
    if (hasPendingApproval) return stringResource(Res.string.agenthub_status_needs_approval)
    return when (rawStatus.trim().lowercase()) {
        "", "idle" -> stringResource(Res.string.agenthub_status_idle)
        "running" -> stringResource(Res.string.agenthub_status_running)
        "streaming" -> stringResource(Res.string.agenthub_status_streaming)
        "thinking" -> stringResource(Res.string.agenthub_status_thinking)
        "working", "active", "busy", "in_progress" -> stringResource(Res.string.agenthub_status_working)
        "completed", "done", "finished", "ready", "ok", "success", "succeeded" ->
            stringResource(Res.string.agenthub_status_completed)
        "pending", "queued" -> stringResource(Res.string.agenthub_status_pending)
        "error", "failed", "crashed" -> stringResource(Res.string.agenthub_status_error)
        "disconnected", "offline" -> stringResource(Res.string.agenthub_status_offline)
        "online", "connected" -> stringResource(Res.string.agenthub_status_online)
        "paused", "stopped", "interrupted", "cancelled", "canceled" ->
            stringResource(Res.string.agenthub_status_stopped)
        "waiting_approval", "needs_approval", "awaiting_approval", "approval" ->
            stringResource(Res.string.agenthub_status_needs_approval)
        "waiting_input", "awaiting_input" -> stringResource(Res.string.agenthub_status_waiting_input)
        else -> rawStatus.replace('_', ' ').replaceFirstChar { it.uppercase() }
    }
}

@Composable
internal fun localizedInterventionTitle(rawTitle: String, kind: InterventionKind): String {
    val trimmed = rawTitle.trim()
    return when {
        trimmed.isEmpty() -> stringResource(
            if (kind == InterventionKind.Question) Res.string.agenthub_input_needed
            else Res.string.agenthub_approval_required,
        )
        trimmed.equals("Approval required", ignoreCase = true) -> stringResource(Res.string.agenthub_approval_required)
        trimmed.equals("Input needed", ignoreCase = true) -> stringResource(Res.string.agenthub_input_needed)
        else -> rawTitle
    }
}

@Composable
internal fun localizedPendingApprovalLabel(rawTitle: String?): String {
    val trimmed = rawTitle?.trim().orEmpty()
    return when {
        trimmed.isEmpty() -> stringResource(Res.string.agenthub_waiting_approval)
        trimmed.equals("Approval required", ignoreCase = true) -> stringResource(Res.string.agenthub_approval_required)
        trimmed.equals("Input needed", ignoreCase = true) -> stringResource(Res.string.agenthub_input_needed)
        else -> trimmed
    }
}

@Composable
internal fun CodeRecessedBlock(label: String, content: String, highlightDiff: Boolean) {
    val blockShape = RoundedCornerShape(Theme[radii][radiusSmall])
    val successBg = Theme[colors][successSoft]
    val successFg = Theme[colors][success]
    val dangerBg = Theme[colors][dangerSoft]
    val dangerFg = Theme[colors][danger]
    val hunkBg = Theme[colors][accentSoft]
    val hunkFg = Theme[colors][accentText]
    val neutralFg = Theme[colors][textSecondary]

    val diffAnnotated = remember(content, highlightDiff, successBg, successFg, dangerBg, dangerFg, hunkBg, hunkFg, neutralFg) {
        if (!highlightDiff) {
            null
        } else {
            buildAnnotatedString {
                val lines = content.lines()
                lines.forEachIndexed { index, line ->
                    if (index > 0) append('\n')
                    val style = when {
                        line.startsWith("+") && !line.startsWith("+++") ->
                            SpanStyle(color = successFg, background = successBg)
                        line.startsWith("-") && !line.startsWith("---") ->
                            SpanStyle(color = dangerFg, background = dangerBg)
                        line.startsWith("@@") ->
                            SpanStyle(color = hunkFg, background = hunkBg)
                        else -> null
                    }
                    if (style != null) {
                        withStyle(style) { append(line) }
                    } else {
                        append(line)
                    }
                }
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            label,
            style = Theme[typography][eyebrow],
            color = Theme[colors][textTertiary],
        )
        SelectionContainer {
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(blockShape)
                    .background(Theme[colors][well], blockShape)
                    .border(1.dp, Theme[colors][stroke], blockShape)
                    .horizontalScroll(rememberScrollState())
                    .padding(10.dp),
            ) {
                if (diffAnnotated != null) {
                    Text(
                        diffAnnotated,
                        style = Theme[typography][code],
                        color = neutralFg,
                    )
                } else {
                    Text(
                        content,
                        style = Theme[typography][code],
                        color = neutralFg,
                    )
                }
            }
        }
    }
}

@Composable
internal fun PendingInterventionCard(
    intervention: AgentHubIntervention,
    busy: Boolean,
    onApprove: () -> Unit,
    onDeny: () -> Unit,
    onAnswerQuestion: (String) -> Unit,
) {
    val shape = RoundedCornerShape(Theme[radii][radiusLarge])
    val canAct = intervention.isActionable && !busy
    val answerField = remember(intervention.requestId) { TextFieldState() }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Theme[colors][surface], shape)
            .border(1.dp, Theme[colors][warning], shape)
            .heightIn(max = 260.dp)
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(28.dp)
                    .background(Theme[colors][warningSoft], CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                UnstyledIcon(
                    if (intervention.kind == InterventionKind.Question) {
                        Lucide.MessageCircleQuestion
                    } else {
                        Lucide.ShieldAlert
                    },
                    contentDescription = null,
                    tint = Theme[colors][warning],
                    modifier = Modifier.size(16.dp),
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    localizedInterventionTitle(intervention.title, intervention.kind),
                    style = Theme[typography][labelStyle].copy(fontWeight = FontWeight.SemiBold),
                    color = Theme[colors][textColor],
                )
                if (intervention.detail.isNotBlank()) {
                    Text(
                        intervention.detail,
                        style = Theme[typography][bodySmall],
                        color = Theme[colors][textSecondary],
                    )
                }
            }
        }

        val preview = intervention.diff?.takeIf { it.isNotBlank() } ?: intervention.command?.takeIf { it.isNotBlank() }
        if (preview != null) {
            CodeRecessedBlock(
                label = stringResource(
                    if (!intervention.diff.isNullOrBlank()) Res.string.agenthub_label_diff
                    else Res.string.agenthub_label_command,
                ),
                content = preview,
                highlightDiff = !intervention.diff.isNullOrBlank(),
            )
        }

        if (!intervention.isActionable) {
            Text(
                stringResource(Res.string.agenthub_loading_request),
                style = Theme[typography][caption],
                color = Theme[colors][textTertiary],
            )
        }

        if (intervention.kind == InterventionKind.Question) {
            if (intervention.options.isNotEmpty()) {
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    intervention.options.forEach { option ->
                        Button(
                            text = option,
                            onClick = { onAnswerQuestion(option) },
                            variant = ButtonVariant.Secondary,
                            size = ButtonSize.Small,
                            enabled = canAct,
                        )
                    }
                }
            }
            val customAnswer = answerField.text.toString().trim()
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextField(
                    state = answerField,
                    placeholder = stringResource(Res.string.agenthub_custom_answer_placeholder),
                    singleLine = true,
                    enabled = canAct,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    text = stringResource(Res.string.agenthub_answer),
                    onClick = {
                        if (customAnswer.isNotEmpty()) {
                            onAnswerQuestion(customAnswer)
                        }
                    },
                    variant = ButtonVariant.Primary,
                    size = ButtonSize.Small,
                    enabled = canAct && customAnswer.isNotEmpty(),
                    loading = busy,
                    leadingIcon = Lucide.Send,
                )
            }
        } else {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
            ) {
                Button(
                    text = stringResource(Res.string.agenthub_deny),
                    onClick = onDeny,
                    variant = ButtonVariant.Outline,
                    size = ButtonSize.Small,
                    enabled = canAct,
                    leadingIcon = Lucide.X,
                )
                Button(
                    text = stringResource(Res.string.agenthub_approve),
                    onClick = onApprove,
                    variant = ButtonVariant.Inverse,
                    size = ButtonSize.Small,
                    enabled = canAct,
                    loading = busy,
                    leadingIcon = Lucide.Check,
                )
            }
        }
    }
}

@Composable
internal fun DetailNoticeStrip(
    text: String,
    isError: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    val bg = Theme[colors][if (isError) dangerSoft else surface2]
    val fg = Theme[colors][if (isError) danger else textSecondary]
    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(bg, shape)
            .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text,
            style = Theme[typography][bodySmall],
            color = fg,
            modifier = Modifier.weight(1f),
        )
        IconButton(
            icon = Lucide.X,
            contentDescription = stringResource(Res.string.agenthub_dismiss_message),
            onClick = onDismiss,
            tint = fg,
            iconSize = 16.dp,
        )
    }
    Spacer(Modifier.height(2.dp))
}

@Composable
internal fun SessionExpiredBanner(
    reason: AgentHubAuthExpiredReason?,
    onReauthenticate: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isBearer = reason == AgentHubAuthExpiredReason.BearerTokenRejected
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Theme[colors][warningSoft], shape)
            .border(1.dp, Theme[colors][warning], shape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        UnstyledIcon(
            imageVector = Lucide.ShieldAlert,
            contentDescription = null,
            tint = Theme[colors][warning],
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = stringResource(
                if (isBearer) Res.string.agenthub_token_expired_banner
                else Res.string.agenthub_session_expired_banner,
            ),
            style = Theme[typography][bodySmall].copy(fontWeight = FontWeight.Medium),
            color = Theme[colors][textColor],
            modifier = Modifier.weight(1f),
        )
        Button(
            text = stringResource(
                if (isBearer) Res.string.agenthub_update_token
                else Res.string.agenthub_sign_in_again,
            ),
            onClick = onReauthenticate,
            variant = ButtonVariant.Primary,
            size = ButtonSize.Small,
        )
    }
    Spacer(Modifier.height(2.dp))
}
