package dev.hermeskotlin.ui.schedule

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.composables.icons.lucide.AlarmClock
import com.composables.icons.lucide.CalendarClock
import com.composables.icons.lucide.CalendarDays
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.RefreshCw
import com.composables.icons.lucide.Settings2
import com.composables.icons.lucide.Trash2
import com.composeunstyled.Text
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.schedule.CaptureMode
import dev.hermeskotlin.core.schedule.ScheduleCalendarMath
import dev.hermeskotlin.core.schedule.ScheduleEvent
import dev.hermeskotlin.designsystem.accentSoft
import dev.hermeskotlin.designsystem.accentText
import dev.hermeskotlin.designsystem.background
import dev.hermeskotlin.designsystem.body
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.code
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonSize
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.IconButton
import dev.hermeskotlin.designsystem.components.SectionLabel
import dev.hermeskotlin.designsystem.components.SegmentedControl
import dev.hermeskotlin.designsystem.components.Surface
import dev.hermeskotlin.designsystem.components.halo
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusSmall
import dev.hermeskotlin.designsystem.surface2
import dev.hermeskotlin.designsystem.text as textColor
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.PlatformBackHandler
import dev.hermeskotlin.ui.components.EmptyState
import dev.hermeskotlin.ui.inbox.text
import dev.hermeskotlin.ui.resources.*
import dev.hermeskotlin.ui.sessions.MessageBanner
import dev.hermeskotlin.ui.sessions.SubpageHeader
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.viewmodel.koinViewModel

/**
 * Solum notification triage & local schedule screen with three tabs:
 * 1. 今日日程 (Today / Upcoming)
 * 2. 待确认提议 (Human-confirmed Cloud Proposals with before -> after comparison)
 * 3. 通知回看 (Notification Ledger + Loss Honesty Banner + Promote-to-Event + Sync-Now)
 */
@Composable
fun ScheduleScreen(
    onBack: () -> Unit,
    notificationAccessGranted: Boolean? = null,
    onOpenNotificationAccess: (() -> Unit)? = null,
    installedApps: List<AppConsentCandidate>? = null,
    exactAlarmGranted: Boolean? = null,
    postNotificationsGranted: Boolean? = null,
    onOpenExactAlarmSettings: (() -> Unit)? = null,
    onOpenAppNotificationSettings: (() -> Unit)? = null,
    viewModel: ScheduleViewModel = koinViewModel(),
) {
    val ui = viewModel.uiState.collectAsStateWithLifecycle().value
    val fallbackAccess = if (
        notificationAccessGranted == null ||
        onOpenNotificationAccess == null ||
        installedApps == null ||
        exactAlarmGranted == null ||
        postNotificationsGranted == null ||
        onOpenExactAlarmSettings == null ||
        onOpenAppNotificationSettings == null
    ) {
        rememberSchedulePlatformAccess()
    } else {
        null
    }
    val resolvedNotificationAccessGranted = notificationAccessGranted ?: fallbackAccess?.notificationAccessGranted ?: false
    val resolvedInstalledApps = installedApps ?: fallbackAccess?.installedApps.orEmpty()
    val resolvedOpenNotificationAccess: () -> Unit =
        onOpenNotificationAccess ?: { fallbackAccess?.openNotificationAccessSettings(); Unit }

    LifecycleStartEffect(viewModel) {
        viewModel.refreshClock()
        onStopOrDispose {}
    }

    LaunchedEffect(viewModel) {
        while (true) {
            delay(60_000L)
            viewModel.refreshClock()
        }
    }

    LaunchedEffect(ui.bannerMessage) {
        if (ui.bannerMessage != null) {
            delay(4_000)
            viewModel.dismissBanner()
        }
    }

    LaunchedEffect(ui.settingsNoticeMessage) {
        if (ui.settingsNoticeMessage != null) {
            delay(4_000)
            viewModel.dismissSettingsNotice()
        }
    }

    PlatformBackHandler(enabled = true) {
        if (ui.settingsOpen) viewModel.closeSettings() else onBack()
    }

    ScheduleContent(
        ui = ui,
        notificationAccessGranted = resolvedNotificationAccessGranted,
        installedApps = resolvedInstalledApps,
        exactAlarmGranted = exactAlarmGranted ?: fallbackAccess?.exactAlarmGranted ?: true,
        postNotificationsGranted = postNotificationsGranted ?: fallbackAccess?.postNotificationsGranted ?: true,
        onBack = onBack,
        onSelectTab = viewModel::selectTab,
        onSelectLedgerFilter = viewModel::selectLedgerFilter,
        onOpenSettings = viewModel::openSettings,
        onCloseSettings = viewModel::closeSettings,
        onOpenNotificationAccess = resolvedOpenNotificationAccess,
        onOpenExactAlarmSettings = onOpenExactAlarmSettings ?: { fallbackAccess?.openExactAlarmSettings(); Unit },
        onOpenAppNotificationSettings = onOpenAppNotificationSettings ?: { fallbackAccess?.openAppNotificationSettings(); Unit },
        onSyncNow = viewModel::syncNow,
        onConfirmProposal = viewModel::confirmProposal,
        onDismissProposal = viewModel::dismissProposal,
        onCancelEvent = viewModel::cancelEvent,
        onPromoteCapture = viewModel::promoteCapture,
        onAcknowledgeLoss = viewModel::acknowledgeLoss,
        onDismissBanner = viewModel::dismissBanner,
        onCaptureModeChange = viewModel::setCaptureMode,
        onCloudTriageChange = viewModel::setCloudTriageEnabled,
        onBatchIntervalChange = viewModel::setBatchIntervalMinutes,
        onAppCaptureAllowedChange = viewModel::setAppCaptureAllowed,
        onAppAutoEventAllowedChange = viewModel::setAppAutoEventAllowed,
        onSelectCommonApps = { viewModel.selectCommonApps(resolvedInstalledApps) },
    )
}

/** Stateless view of [ScheduleScreen] for previews and clean host composition. */
@Composable
fun ScheduleContent(
    ui: ScheduleUiState,
    notificationAccessGranted: Boolean,
    installedApps: List<AppConsentCandidate>,
    onBack: () -> Unit,
    onSelectTab: (ScheduleTab) -> Unit,
    onSelectLedgerFilter: (LedgerFilter) -> Unit,
    onOpenSettings: () -> Unit,
    onCloseSettings: () -> Unit,
    onOpenNotificationAccess: () -> Unit,
    onSyncNow: () -> Unit,
    onConfirmProposal: (String) -> Unit,
    onDismissProposal: (String) -> Unit,
    onCancelEvent: (String) -> Unit,
    onPromoteCapture: (String) -> Unit,
    onAcknowledgeLoss: () -> Unit,
    onDismissBanner: () -> Unit,
    onCaptureModeChange: (CaptureMode) -> Unit,
    onCloudTriageChange: (Boolean) -> Unit,
    onBatchIntervalChange: (Int) -> Unit,
    onAppCaptureAllowedChange: (String, Boolean) -> Unit,
    onAppAutoEventAllowedChange: (String, Boolean) -> Unit,
    onSelectCommonApps: () -> Unit = {},
    exactAlarmGranted: Boolean = true,
    postNotificationsGranted: Boolean = true,
    onOpenExactAlarmSettings: () -> Unit = {},
    onOpenAppNotificationSettings: () -> Unit = {},
) {
    val policy = ui.schedule.policy
    val subtitle = stringResource(
        if (policy.cloudTriageEnabled) {
            Res.string.schedule_subtitle_cloud_on
        } else {
            Res.string.schedule_subtitle_local_only
        },
    )
    val tabUpcoming = stringResource(Res.string.schedule_tab_upcoming)
    val tabProposals = stringResource(Res.string.schedule_tab_proposals)
    val tabLedger = stringResource(Res.string.schedule_tab_ledger)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Theme[colors][background])
            .halo()
            .windowInsetsPadding(WindowInsets.safeDrawing),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(modifier = Modifier.widthIn(max = 680.dp).fillMaxSize()) {
            SubpageHeader(title = stringResource(Res.string.schedule_title), onBack = onBack, subtitle = subtitle) {
                IconButton(
                    icon = Lucide.RefreshCw,
                    contentDescription = stringResource(Res.string.schedule_sync_now_cd),
                    onClick = onSyncNow,
                    enabled = !ui.syncing,
                )
                IconButton(
                    icon = Lucide.Settings2,
                    contentDescription = stringResource(Res.string.schedule_settings_cd),
                    onClick = onOpenSettings,
                )
            }

            if (!notificationAccessGranted || !postNotificationsGranted) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 4.dp),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            stringResource(Res.string.schedule_perm_banner_title),
                            style = Theme[typography][bodySmall],
                            color = Theme[colors][textColor],
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (!notificationAccessGranted) {
                                Button(
                                    stringResource(Res.string.schedule_perm_banner_listener),
                                    onClick = onOpenNotificationAccess,
                                    size = ButtonSize.Small,
                                )
                            }
                            if (!postNotificationsGranted) {
                                Button(
                                    stringResource(Res.string.schedule_perm_banner_notify),
                                    onClick = onOpenAppNotificationSettings,
                                    variant = if (notificationAccessGranted) ButtonVariant.Primary else ButtonVariant.Secondary,
                                    size = ButtonSize.Small,
                                )
                            }
                        }
                    }
                }
            }

            if (ui.isLoaded && notificationAccessGranted && policy.captureMode == CaptureMode.Allowlist && policy.allowedPackages.isEmpty()) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 4.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(Res.string.schedule_setup_choose_apps_title),
                            style = Theme[typography][bodySmall],
                            color = Theme[colors][textColor],
                            modifier = Modifier.weight(1f),
                        )
                        Button(
                            text = stringResource(Res.string.schedule_setup_choose_apps_action),
                            onClick = onOpenSettings,
                            variant = ButtonVariant.Primary,
                            size = ButtonSize.Small,
                        )
                    }
                }
            }

            SegmentedControl(
                options = listOf(ScheduleTab.Upcoming, ScheduleTab.Proposals, ScheduleTab.Ledger),
                selected = ui.selectedTab,
                onSelect = onSelectTab,
                optionLabel = { tab ->
                    when (tab) {
                        ScheduleTab.Upcoming -> tabUpcoming
                        ScheduleTab.Proposals -> tabProposals
                        ScheduleTab.Ledger -> tabLedger
                    }
                },
                optionBadge = { tab ->
                    when (tab) {
                        ScheduleTab.Upcoming -> ui.activeEvents.size.takeIf { it > 0 }?.toString()
                        ScheduleTab.Proposals -> ui.pendingProposals.size.takeIf { it > 0 }?.toString()
                        ScheduleTab.Ledger -> ui.needsReviewCount.takeIf { it > 0 }?.toString()
                    }
                },
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
            )

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when (ui.selectedTab) {
                    ScheduleTab.Upcoming -> UpcomingTab(
                        events = ui.activeEvents,
                        nowEpochMs = ui.nowEpochMs,
                        tzOffsetMinutes = ui.tzOffsetMinutes,
                        onCancelEvent = onCancelEvent,
                    )
                    ScheduleTab.Proposals -> ProposalsTab(
                        pending = ui.pendingProposals,
                        decided = ui.decidedProposals,
                        events = ui.schedule.events,
                        tzOffsetMinutes = ui.tzOffsetMinutes,
                        nowEpochMs = ui.nowEpochMs,
                        onConfirm = onConfirmProposal,
                        onDismiss = onDismissProposal,
                    )
                    ScheduleTab.Ledger -> LedgerTab(
                        captures = ui.schedule.captures,
                        filter = ui.ledgerFilter,
                        lossReport = ui.schedule.lossReport,
                        syncing = ui.syncing,
                        nowEpochMs = ui.nowEpochMs,
                        tzOffsetMinutes = ui.tzOffsetMinutes,
                        onSelectFilter = onSelectLedgerFilter,
                        onSyncNow = onSyncNow,
                        onPromote = onPromoteCapture,
                        onAcknowledgeLoss = onAcknowledgeLoss,
                    )
                }
            }
        }

        ui.bannerMessage?.let { msg ->
            MessageBanner(
                message = msg.text(),
                onDismiss = onDismissBanner,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .widthIn(max = 640.dp)
                    .padding(bottom = 20.dp),
            )
        }
    }

    ScheduleSettingsSheet(
        visible = ui.settingsOpen,
        policy = policy,
        captures = ui.schedule.captures,
        sevenDayAutoCounts = ui.schedule.sevenDayAutoCounts,
        notificationAccessGranted = notificationAccessGranted,
        exactAlarmGranted = exactAlarmGranted,
        postNotificationsGranted = postNotificationsGranted,
        installedApps = installedApps,
        onDismiss = onCloseSettings,
        onOpenNotificationAccess = onOpenNotificationAccess,
        onOpenExactAlarmSettings = onOpenExactAlarmSettings,
        onOpenAppNotificationSettings = onOpenAppNotificationSettings,
        onCaptureModeChange = onCaptureModeChange,
        onCloudTriageChange = onCloudTriageChange,
        onBatchIntervalChange = onBatchIntervalChange,
        onAppCaptureAllowedChange = onAppCaptureAllowedChange,
        onAppAutoEventAllowedChange = onAppAutoEventAllowedChange,
        onSelectCommonApps = onSelectCommonApps,
        noticeMessage = ui.settingsNoticeMessage?.text(),
    )
}

@Composable
private fun UpcomingTab(
    events: List<ScheduleEvent>,
    nowEpochMs: Long,
    tzOffsetMinutes: Int,
    onCancelEvent: (String) -> Unit,
) {
    val todayEpochDay = ScheduleCalendarMath.toCivil(nowEpochMs, tzOffsetMinutes).epochDay
    val todayEvents = events.filter {
        ScheduleCalendarMath.toCivil(it.startEpochMs, tzOffsetMinutes).epochDay <= todayEpochDay
    }
    val laterEvents = events.filter {
        ScheduleCalendarMath.toCivil(it.startEpochMs, tzOffsetMinutes).epochDay > todayEpochDay
    }

    if (todayEvents.isEmpty() && laterEvents.isEmpty()) {
        EmptyState(
            icon = Lucide.CalendarDays,
            title = stringResource(Res.string.schedule_upcoming_empty_title),
            body = stringResource(Res.string.schedule_upcoming_empty_body),
        )
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 10.dp, bottom = 88.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (todayEvents.isNotEmpty()) {
            item(key = "hdr-today") {
                SectionLabel(
                    stringResource(Res.string.schedule_section_today, todayEvents.size),
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
            items(todayEvents, key = { it.id }) { event ->
                EventCard(event, nowEpochMs, tzOffsetMinutes, onCancel = { onCancelEvent(event.id) })
            }
        }
        if (laterEvents.isNotEmpty()) {
            item(key = "hdr-later") {
                SectionLabel(
                    stringResource(Res.string.schedule_section_later, laterEvents.size),
                    modifier = Modifier.padding(start = 4.dp, top = if (todayEvents.isNotEmpty()) 6.dp else 0.dp),
                )
            }
            items(laterEvents, key = { it.id }) { event ->
                EventCard(event, nowEpochMs, tzOffsetMinutes, onCancel = { onCancelEvent(event.id) })
            }
        }
    }
}

@Composable
private fun EventCard(
    event: ScheduleEvent,
    nowEpochMs: Long,
    tzOffsetMinutes: Int,
    onCancel: () -> Unit,
) {
    val startLabel = formatScheduleDisplay(event.startEpochMs, tzOffsetMinutes, nowEpochMs)
    val endLabel = event.endEpochMs?.let {
        val dt = ScheduleCalendarMath.toCivil(it, tzOffsetMinutes)
        " - ${dt.hour.toString().padStart(2, '0')}:${dt.minute.toString().padStart(2, '0')}"
    }.orEmpty()

    Surface(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .background(Theme[colors][accentSoft], RoundedCornerShape(Theme[radii][radiusSmall])),
                    contentAlignment = Alignment.Center,
                ) {
                    UnstyledIcon(
                        imageVector = Lucide.CalendarClock,
                        contentDescription = null,
                        tint = Theme[colors][accentText],
                        modifier = Modifier.size(18.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = event.title,
                        style = Theme[typography][body].copy(fontWeight = FontWeight.SemiBold),
                        color = Theme[colors][textColor],
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = startLabel + endLabel,
                        style = Theme[typography][code].copy(fontSize = 12.sp),
                        color = Theme[colors][accentText],
                    )
                }
                IconButton(
                    icon = Lucide.Trash2,
                    contentDescription = stringResource(Res.string.schedule_cancel_event_cd),
                    onClick = onCancel,
                    tint = Theme[colors][textTertiary],
                    iconSize = 17.dp,
                )
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StatusPill(
                    label = stringResource(Res.string.schedule_alarm_lead, event.leadMinutes),
                    container = Theme[colors][surface2],
                    content = Theme[colors][textSecondary],
                    icon = Lucide.AlarmClock,
                )
                event.sourcePackage?.takeIf { it.isNotBlank() }?.let { pkg ->
                    StatusPill(
                        label = pkg.substringAfterLast('.'),
                        container = Theme[colors][surface2],
                        content = Theme[colors][textTertiary],
                    )
                }
            }

            if (event.notes.isNotBlank()) {
                Text(
                    text = event.notes,
                    style = Theme[typography][bodySmall],
                    color = Theme[colors][textTertiary],
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun formatScheduleDisplay(epochMs: Long, tzOffsetMinutes: Int, nowEpochMs: Long? = null): String {
    val dt = ScheduleCalendarMath.toCivil(epochMs, tzOffsetMinutes)
    val clock = "${dt.hour.toString().padStart(2, '0')}:${dt.minute.toString().padStart(2, '0')}"
    if (nowEpochMs != null) {
        val today = ScheduleCalendarMath.toCivil(nowEpochMs, tzOffsetMinutes)
        return when (dt.epochDay - today.epochDay) {
            0L -> stringResource(Res.string.schedule_time_today, clock)
            1L -> stringResource(Res.string.schedule_time_tomorrow, clock)
            2L -> stringResource(Res.string.schedule_time_day_after, clock)
            -1L -> stringResource(Res.string.schedule_time_yesterday, clock)
            else -> if (dt.year == today.year) {
                stringResource(Res.string.schedule_time_month_day, dt.month, dt.day, clock)
            } else {
                stringResource(Res.string.schedule_time_year_month_day, dt.year, dt.month, dt.day, clock)
            }
        }
    }
    return stringResource(Res.string.schedule_time_year_month_day, dt.year, dt.month, dt.day, clock)
}

@Composable
internal fun StatusPill(
    label: String,
    container: Color,
    content: Color,
    icon: ImageVector? = null,
) {
    Row(
        modifier = Modifier
            .background(container, CircleShape)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            UnstyledIcon(
                imageVector = icon,
                contentDescription = null,
                tint = content,
                modifier = Modifier.size(11.dp),
            )
        }
        Text(
            text = label,
            style = Theme[typography][caption].copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
            color = content,
            maxLines = 1,
        )
    }
}
