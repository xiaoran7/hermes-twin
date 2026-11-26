package dev.hermeskotlin.ui.schedule

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.composables.icons.lucide.ArrowRight
import com.composables.icons.lucide.BellRing
import com.composables.icons.lucide.Check
import com.composables.icons.lucide.History
import com.composables.icons.lucide.Lock
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Plus
import com.composables.icons.lucide.RefreshCw
import com.composables.icons.lucide.Sparkles
import com.composables.icons.lucide.TriangleAlert
import com.composables.icons.lucide.X
import com.composables.icons.lucide.Zap
import com.composeunstyled.Text
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.schedule.CaptureLane
import dev.hermeskotlin.core.schedule.CaptureState
import dev.hermeskotlin.core.schedule.IntakeLossReport
import dev.hermeskotlin.core.schedule.NotificationCapture
import dev.hermeskotlin.core.schedule.ProposalKind
import dev.hermeskotlin.core.schedule.ProposalState
import dev.hermeskotlin.core.schedule.ScheduleCalendarMath
import dev.hermeskotlin.core.schedule.ScheduleEvent
import dev.hermeskotlin.core.schedule.ScheduleProposal
import dev.hermeskotlin.designsystem.accentSoft
import dev.hermeskotlin.designsystem.accentText
import dev.hermeskotlin.designsystem.body
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.code
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonSize
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.Chip
import dev.hermeskotlin.designsystem.components.SectionLabel
import dev.hermeskotlin.designsystem.components.Surface
import dev.hermeskotlin.designsystem.danger
import dev.hermeskotlin.designsystem.dangerSoft
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.radiusSmall
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.success
import dev.hermeskotlin.designsystem.successSoft
import dev.hermeskotlin.designsystem.surface2
import dev.hermeskotlin.designsystem.text as textColor
import dev.hermeskotlin.designsystem.textMuted
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.designsystem.warning
import dev.hermeskotlin.designsystem.warningSoft
import dev.hermeskotlin.ui.components.EmptyState
import dev.hermeskotlin.ui.resources.*
import dev.hermeskotlin.ui.settings.Divider
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

/** Tab 2: Cloud Hermes proposals awaiting explicit human Confirm / Dismiss with before -> after diff. */
@Composable
internal fun ProposalsTab(
    pending: List<ScheduleProposal>,
    decided: List<ScheduleProposal>,
    events: List<ScheduleEvent>,
    tzOffsetMinutes: Int,
    nowEpochMs: Long,
    onConfirm: (String) -> Unit,
    onDismiss: (String) -> Unit,
) {
    if (pending.isEmpty() && decided.isEmpty()) {
        EmptyState(
            icon = Lucide.Sparkles,
            title = stringResource(Res.string.schedule_proposals_empty_title),
            body = stringResource(Res.string.schedule_proposals_empty_body),
        )
        return
    }

    val eventsById = events.associateBy { it.id }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 10.dp, bottom = 88.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (pending.isNotEmpty()) {
            item(key = "hdr-pending") {
                SectionLabel(
                    stringResource(Res.string.schedule_proposals_pending_header, pending.size),
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
            items(pending, key = { it.id }) { proposal ->
                ProposalCard(
                    proposal = proposal,
                    originalEvent = proposal.originalEventId?.let { eventsById[it] },
                    tzOffsetMinutes = tzOffsetMinutes,
                    nowEpochMs = nowEpochMs,
                    onConfirm = { onConfirm(proposal.id) },
                    onDismiss = { onDismiss(proposal.id) },
                )
            }
        }
        if (decided.isNotEmpty()) {
            item(key = "hdr-decided") {
                SectionLabel(
                    stringResource(Res.string.schedule_proposals_decided_header, decided.size),
                    modifier = Modifier.padding(start = 4.dp, top = if (pending.isNotEmpty()) 8.dp else 0.dp),
                )
            }
            items(decided.take(20), key = { it.id }) { proposal ->
                ProposalCard(
                    proposal = proposal,
                    originalEvent = proposal.originalEventId?.let { eventsById[it] },
                    tzOffsetMinutes = tzOffsetMinutes,
                    nowEpochMs = nowEpochMs,
                    onConfirm = {},
                    onDismiss = {},
                )
            }
        }
    }
}

@Composable
private fun ProposalCard(
    proposal: ScheduleProposal,
    originalEvent: ScheduleEvent?,
    tzOffsetMinutes: Int,
    nowEpochMs: Long,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val (kindLabel, kindBg, kindFg) = when (proposal.kind) {
        ProposalKind.Create -> Triple(stringResource(Res.string.schedule_proposal_kind_create), Theme[colors][accentSoft], Theme[colors][accentText])
        ProposalKind.Reschedule -> Triple(stringResource(Res.string.schedule_proposal_kind_reschedule), Theme[colors][warningSoft], Theme[colors][warning])
        ProposalKind.Cancel -> Triple(stringResource(Res.string.schedule_proposal_kind_cancel), Theme[colors][dangerSoft], Theme[colors][danger])
        ProposalKind.Todo -> Triple(stringResource(Res.string.schedule_proposal_kind_todo), Theme[colors][successSoft], Theme[colors][success])
    }
    val pct = (proposal.confidence.coerceIn(0.0, 1.0) * 100.0).roundToInt()
    val parsedStartMs = ScheduleCalendarMath.parseIsoToEpochMs(proposal.startIso, tzOffsetMinutes)
    val proposedStartLabel = if (parsedStartMs != null) {
        formatScheduleDisplay(parsedStartMs, tzOffsetMinutes, nowEpochMs)
    } else {
        proposal.startIso
    }

    Surface(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StatusPill(label = kindLabel, container = kindBg, content = kindFg)
                StatusPill(
                    label = stringResource(Res.string.schedule_proposal_confidence, pct),
                    container = Theme[colors][surface2],
                    content = Theme[colors][textSecondary],
                )
                if (proposal.state != ProposalState.Pending) {
                    StatusPill(
                        label = stringResource(
                            if (proposal.state == ProposalState.Accepted) {
                                Res.string.schedule_proposal_state_accepted
                            } else {
                                Res.string.schedule_proposal_state_dismissed
                            },
                        ),
                        container = Theme[colors][if (proposal.state == ProposalState.Accepted) successSoft else surface2],
                        content = Theme[colors][if (proposal.state == ProposalState.Accepted) success else textTertiary],
                    )
                }
            }

            Text(
                text = proposal.title,
                style = Theme[typography][body].copy(fontWeight = FontWeight.SemiBold),
                color = Theme[colors][textColor],
            )

            ProposalBeforeAfterBox(
                kind = proposal.kind,
                originalEvent = originalEvent,
                proposedStartLabel = proposedStartLabel,
                tzOffsetMinutes = tzOffsetMinutes,
                nowEpochMs = nowEpochMs,
            )

            if (proposal.reason.isNotBlank()) {
                Text(
                    text = proposal.reason,
                    style = Theme[typography][bodySmall],
                    color = Theme[colors][textSecondary],
                )
            }

            if (proposal.state == ProposalState.Pending) {
                Divider()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                ) {
                    Button(
                        text = stringResource(Res.string.schedule_proposal_dismiss),
                        onClick = onDismiss,
                        variant = ButtonVariant.Outline,
                        size = ButtonSize.Small,
                        leadingIcon = Lucide.X,
                    )
                    Button(
                        text = stringResource(Res.string.schedule_proposal_confirm),
                        onClick = onConfirm,
                        variant = ButtonVariant.Primary,
                        size = ButtonSize.Small,
                        leadingIcon = Lucide.Check,
                    )
                }
            }
        }
    }
}

@Composable
private fun ProposalBeforeAfterBox(
    kind: ProposalKind,
    originalEvent: ScheduleEvent?,
    proposedStartLabel: String,
    tzOffsetMinutes: Int,
    nowEpochMs: Long,
) {
    val shape = RoundedCornerShape(Theme[radii][radiusSmall])
    val beforeText = when {
        originalEvent != null ->
            "${originalEvent.title} · ${formatScheduleDisplay(originalEvent.startEpochMs, tzOffsetMinutes, nowEpochMs)}"
        kind == ProposalKind.Reschedule || kind == ProposalKind.Cancel ->
            stringResource(Res.string.schedule_before_unmatched)
        else -> stringResource(Res.string.schedule_before_none)
    }
    val afterText = when (kind) {
        ProposalKind.Cancel -> stringResource(Res.string.schedule_after_cancel)
        else -> proposedStartLabel
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Theme[colors][surface2], shape)
            .border(1.dp, Theme[colors][stroke], shape)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = beforeText,
            style = Theme[typography][caption].copy(
                textDecoration = if (kind == ProposalKind.Reschedule || kind == ProposalKind.Cancel) {
                    TextDecoration.LineThrough
                } else {
                    TextDecoration.None
                },
            ),
            color = Theme[colors][textTertiary],
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        UnstyledIcon(
            imageVector = Lucide.ArrowRight,
            contentDescription = null,
            tint = Theme[colors][textMuted],
            modifier = Modifier.size(14.dp),
        )
        Text(
            text = afterText,
            style = Theme[typography][caption].copy(fontWeight = FontWeight.SemiBold),
            color = Theme[colors][if (kind == ProposalKind.Cancel) danger else accentText],
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

/** Tab 3: Notification ledger with Loss Honesty Banner, filter chips, Sync-Now, and Promote-to-Event. */
@Composable
internal fun LedgerTab(
    captures: List<NotificationCapture>,
    filter: LedgerFilter,
    lossReport: IntakeLossReport,
    syncing: Boolean,
    nowEpochMs: Long,
    tzOffsetMinutes: Int,
    onSelectFilter: (LedgerFilter) -> Unit,
    onSyncNow: () -> Unit,
    onPromote: (String) -> Unit,
    onAcknowledgeLoss: () -> Unit,
) {
    val filtered = captures.filter { cap ->
        when (filter) {
            LedgerFilter.All -> true
            LedgerFilter.NeedsReview -> cap.state == CaptureState.NeedsReview || cap.state == CaptureState.Queued
            LedgerFilter.EventCreated -> cap.state == CaptureState.EventCreated || cap.state == CaptureState.Resolved
            LedgerFilter.Filtered -> cap.state == CaptureState.Filtered || cap.state == CaptureState.Deduplicated
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        if (lossReport.hasLoss) {
            LossHonestyBanner(
                loss = lossReport,
                onAcknowledge = onAcknowledgeLoss,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Chip(
                stringResource(Res.string.schedule_filter_all),
                selected = filter == LedgerFilter.All,
                onClick = { onSelectFilter(LedgerFilter.All) },
                count = captures.size,
            )
            Chip(
                stringResource(Res.string.schedule_filter_needs_review),
                selected = filter == LedgerFilter.NeedsReview,
                onClick = { onSelectFilter(LedgerFilter.NeedsReview) },
                count = captures.count { it.state == CaptureState.NeedsReview || it.state == CaptureState.Queued }.takeIf { it > 0 },
                countColor = Theme[colors][warning],
            )
            Chip(
                stringResource(Res.string.schedule_filter_event_created),
                selected = filter == LedgerFilter.EventCreated,
                onClick = { onSelectFilter(LedgerFilter.EventCreated) },
            )
            Chip(
                stringResource(Res.string.schedule_filter_filtered),
                selected = filter == LedgerFilter.Filtered,
                onClick = { onSelectFilter(LedgerFilter.Filtered) },
            )
            Button(
                text = stringResource(if (syncing) Res.string.schedule_syncing else Res.string.schedule_sync_now),
                onClick = onSyncNow,
                variant = ButtonVariant.Secondary,
                size = ButtonSize.Small,
                loading = syncing,
                leadingIcon = Lucide.RefreshCw,
            )
        }

        if (filtered.isEmpty()) {
            EmptyState(
                icon = Lucide.History,
                title = stringResource(Res.string.schedule_ledger_empty_title),
                body = stringResource(Res.string.schedule_ledger_empty_body),
            )
            return
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 88.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(filtered, key = { it.id }) { capture ->
                CaptureLedgerCard(
                    capture = capture,
                    nowEpochMs = nowEpochMs,
                    tzOffsetMinutes = tzOffsetMinutes,
                    onPromote = { onPromote(capture.id) },
                )
            }
        }
    }
}

@Composable
private fun LossHonestyBanner(
    loss: IntakeLossReport,
    onAcknowledge: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    val overflowPart = if (loss.overflowCount > 0) {
        stringResource(
            if (loss.atLeastOverflow) {
                Res.string.schedule_loss_overflow_at_least
            } else {
                Res.string.schedule_loss_overflow_exact
            },
            loss.overflowCount,
        )
    } else {
        null
    }
    val undeliverablePart = if (loss.undeliverableCount > 0) {
        stringResource(Res.string.schedule_loss_undeliverable, loss.undeliverableCount)
    } else {
        null
    }
    val detail = when {
        overflowPart != null && undeliverablePart != null ->
            stringResource(Res.string.schedule_loss_both, overflowPart, undeliverablePart)
        overflowPart != null -> overflowPart
        undeliverablePart != null -> undeliverablePart
        else -> ""
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(Theme[colors][warningSoft], shape)
            .border(1.dp, Theme[colors][warning].copy(alpha = 0.35f), shape)
            .padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        UnstyledIcon(
            imageVector = Lucide.TriangleAlert,
            contentDescription = null,
            tint = Theme[colors][warning],
            modifier = Modifier.size(18.dp),
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = stringResource(Res.string.schedule_loss_title),
                style = Theme[typography][bodySmall].copy(fontWeight = FontWeight.SemiBold),
                color = Theme[colors][textColor],
            )
            Text(
                text = detail,
                style = Theme[typography][caption],
                color = Theme[colors][textSecondary],
            )
        }
        Button(
            text = stringResource(Res.string.schedule_loss_ack),
            onClick = onAcknowledge,
            variant = ButtonVariant.Ghost,
            size = ButtonSize.Small,
        )
    }
}

@Composable
private fun CaptureLedgerCard(
    capture: NotificationCapture,
    nowEpochMs: Long,
    tzOffsetMinutes: Int,
    onPromote: () -> Unit,
) {
    val (stateLabel, stateBg, stateFg) = when (capture.state) {
        CaptureState.Queued -> Triple(stringResource(Res.string.schedule_capture_queued), Theme[colors][surface2], Theme[colors][textSecondary])
        CaptureState.EventCreated -> Triple(stringResource(Res.string.schedule_capture_event_created), Theme[colors][successSoft], Theme[colors][success])
        CaptureState.NeedsReview -> Triple(stringResource(Res.string.schedule_capture_needs_review), Theme[colors][warningSoft], Theme[colors][warning])
        CaptureState.Filtered -> Triple(stringResource(Res.string.schedule_capture_filtered), Theme[colors][surface2], Theme[colors][textMuted])
        CaptureState.Deduplicated -> Triple(stringResource(Res.string.schedule_capture_deduplicated), Theme[colors][surface2], Theme[colors][textMuted])
        CaptureState.Resolved -> Triple(stringResource(Res.string.schedule_capture_resolved), Theme[colors][accentSoft], Theme[colors][accentText])
    }
    val canPromote = capture.state == CaptureState.Queued || capture.state == CaptureState.NeedsReview
    val timeText = formatScheduleDisplay(capture.postedAtMs, tzOffsetMinutes, nowEpochMs)

    Surface(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = capture.appLabel.ifBlank { capture.packageName.substringAfterLast('.') },
                    style = Theme[typography][caption].copy(fontWeight = FontWeight.SemiBold),
                    color = Theme[colors][textSecondary],
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Text(
                    text = timeText,
                    style = Theme[typography][code].copy(fontSize = 11.sp),
                    color = Theme[colors][textMuted],
                )
                StatusPill(label = stateLabel, container = stateBg, content = stateFg)
            }

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (capture.lane == CaptureLane.Urgent) {
                    StatusPill(
                        label = stringResource(Res.string.schedule_lane_urgent),
                        container = Theme[colors][dangerSoft],
                        content = Theme[colors][danger],
                        icon = Lucide.Zap,
                    )
                }
                if (capture.localOnly) {
                    StatusPill(
                        label = stringResource(Res.string.schedule_tag_local_only),
                        container = Theme[colors][surface2],
                        content = Theme[colors][textTertiary],
                        icon = Lucide.Lock,
                    )
                }
                if (capture.cloudSubmitted) {
                    StatusPill(
                        label = stringResource(Res.string.schedule_tag_cloud_submitted),
                        container = Theme[colors][accentSoft],
                        content = Theme[colors][accentText],
                        icon = Lucide.BellRing,
                    )
                }
            }

            if (capture.title.isNotBlank()) {
                Text(
                    text = capture.title,
                    style = Theme[typography][body].copy(fontWeight = FontWeight.Medium),
                    color = Theme[colors][textColor],
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (capture.body.isNotBlank()) {
                Text(
                    text = capture.body,
                    style = Theme[typography][bodySmall],
                    color = Theme[colors][textSecondary],
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (capture.statusReason.isNotBlank()) {
                Text(
                    text = capture.statusReason,
                    style = Theme[typography][caption],
                    color = Theme[colors][textTertiary],
                )
            }

            if (canPromote) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    Button(
                        text = stringResource(Res.string.schedule_promote_to_event),
                        onClick = onPromote,
                        variant = ButtonVariant.Secondary,
                        size = ButtonSize.Small,
                        leadingIcon = Lucide.Plus,
                    )
                }
            }
        }
    }
}
