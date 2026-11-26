package dev.hermeskotlin.ui.schedule

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.composables.icons.lucide.ListChecks
import com.composables.icons.lucide.Lock
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.ShieldAlert
import com.composables.icons.lucide.ShieldCheck
import com.composables.icons.lucide.Sparkles
import com.composeunstyled.Text
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.schedule.CaptureMode
import dev.hermeskotlin.core.schedule.NotifPolicyConfig
import dev.hermeskotlin.core.schedule.NotificationCapture
import dev.hermeskotlin.designsystem.accentSoft
import dev.hermeskotlin.designsystem.accentText
import dev.hermeskotlin.designsystem.body
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.code
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.BottomSheet
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonSize
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.Chip
import dev.hermeskotlin.designsystem.components.SectionLabel
import dev.hermeskotlin.designsystem.components.SegmentedControl
import dev.hermeskotlin.designsystem.components.SheetHeader
import dev.hermeskotlin.designsystem.components.Surface
import dev.hermeskotlin.designsystem.components.Switch
import dev.hermeskotlin.designsystem.components.handCursor
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.radiusSmall
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.success
import dev.hermeskotlin.designsystem.successSoft
import dev.hermeskotlin.designsystem.surface
import dev.hermeskotlin.designsystem.surface2
import dev.hermeskotlin.designsystem.text as textColor
import dev.hermeskotlin.designsystem.textMuted
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.designsystem.warning
import dev.hermeskotlin.designsystem.warningSoft
import dev.hermeskotlin.ui.resources.*
import dev.hermeskotlin.ui.settings.Divider
import org.jetbrains.compose.resources.stringResource

private val BATCH_INTERVAL_OPTIONS = listOf(5, 15, 30, 60)

/** Common messaging, work, delivery, SMS, and mail apps supported by one-tap preset selection. */
val COMMON_NOTIFICATION_PRESET_PACKAGES: Set<String> = linkedSetOf(
    "com.tencent.mm",
    "com.tencent.mobileqq",
    "com.alibaba.android.rimet",
    "com.ss.android.lark",
    "com.tencent.wework",
    "com.cainiao.wireless",
    "com.sf.activity",
    "com.android.mms",
    "com.google.android.apps.messaging",
    "com.vivo.message",
    "com.android.email",
    "com.tencent.androidqqmail",
    "com.google.android.gm",
    "org.telegram.messenger",
    "com.Slack",
    "com.whatsapp",
)

/**
 * Pure helper matching [installedApps] against [COMMON_NOTIFICATION_PRESET_PACKAGES].
 * Returned package names are used ONLY for notification-read consent (`allowedPackages`),
 * never for `autoEventPackages`.
 */
fun matchCommonNotificationPackages(installedApps: List<AppConsentCandidate>): Set<String> =
    installedApps
        .asSequence()
        .map { it.packageName.trim() }
        .filter { it.isNotEmpty() && it in COMMON_NOTIFICATION_PRESET_PACKAGES }
        .toCollection(LinkedHashSet())

@Composable
private fun defaultAppCandidates(): List<AppConsentCandidate> = listOf(
    AppConsentCandidate("com.tencent.mm", stringResource(Res.string.schedule_default_app_wechat)),
    AppConsentCandidate("com.alibaba.android.rimet", stringResource(Res.string.schedule_default_app_dingtalk)),
    AppConsentCandidate("com.ss.android.lark", stringResource(Res.string.schedule_default_app_lark)),
    AppConsentCandidate("com.android.mms", stringResource(Res.string.schedule_default_app_sms)),
    AppConsentCandidate("com.ctrip.android.view", stringResource(Res.string.schedule_default_app_ctrip)),
    AppConsentCandidate("com.MobileTicket", stringResource(Res.string.schedule_default_app_12306)),
)

/**
 * Settings bottom sheet for Solum notification intake: listener permission shortcut,
 * capture mode, opt-in cloud triage with immutable `local_only` notice, batch cadence,
 * and per-app split consent (Read vs Auto-Create Event + 7-day audit count).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ScheduleSettingsSheet(
    visible: Boolean,
    policy: NotifPolicyConfig,
    captures: List<NotificationCapture>,
    sevenDayAutoCounts: Map<String, Int>,
    notificationAccessGranted: Boolean,
    installedApps: List<AppConsentCandidate>,
    onDismiss: () -> Unit,
    onOpenNotificationAccess: () -> Unit,
    onCaptureModeChange: (CaptureMode) -> Unit,
    onCloudTriageChange: (Boolean) -> Unit,
    onBatchIntervalChange: (Int) -> Unit,
    onAppCaptureAllowedChange: (String, Boolean) -> Unit,
    onAppAutoEventAllowedChange: (String, Boolean) -> Unit,
    onSelectCommonApps: () -> Unit = {},
    noticeMessage: String? = null,
    exactAlarmGranted: Boolean = true,
    postNotificationsGranted: Boolean = true,
    onOpenExactAlarmSettings: () -> Unit = {},
    onOpenAppNotificationSettings: () -> Unit = {},
) {
    val defaultCandidates = defaultAppCandidates()
    val candidates = remember(installedApps, policy, captures, sevenDayAutoCounts, defaultCandidates) {
        buildConsentList(installedApps, policy, captures, sevenDayAutoCounts, defaultCandidates)
    }
    val modeAllowlistLabel = stringResource(Res.string.schedule_capture_mode_allowlist)
    val modeAllLabel = stringResource(Res.string.schedule_capture_mode_all)

    BottomSheet(visible = visible, onDismiss = onDismiss) {
        SheetHeader(
            title = stringResource(Res.string.schedule_settings_title),
            subtitle = stringResource(Res.string.schedule_settings_subtitle),
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 560.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (!noticeMessage.isNullOrBlank()) {
                val noticeShape = RoundedCornerShape(Theme[radii][radiusSmall])
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Theme[colors][surface2], noticeShape)
                        .border(1.dp, Theme[colors][stroke], noticeShape)
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                ) {
                    Text(
                        text = noticeMessage,
                        style = Theme[typography][caption],
                        color = Theme[colors][textSecondary],
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PermissionStatusCard(
                    granted = notificationAccessGranted,
                    titleGranted = stringResource(Res.string.schedule_perm_notif_granted_title),
                    titleDenied = stringResource(Res.string.schedule_perm_notif_denied_title),
                    bodyGranted = stringResource(
                        if (policy.captureMode == CaptureMode.Allowlist) {
                            Res.string.schedule_perm_notif_granted_allowlist
                        } else {
                            Res.string.schedule_perm_notif_granted_all
                        },
                    ),
                    bodyDenied = stringResource(Res.string.schedule_perm_notif_denied_body),
                    onOpenSettings = onOpenNotificationAccess,
                )
                PermissionStatusCard(
                    granted = exactAlarmGranted,
                    titleGranted = stringResource(Res.string.schedule_perm_alarm_granted_title),
                    titleDenied = stringResource(Res.string.schedule_perm_alarm_denied_title),
                    bodyGranted = stringResource(Res.string.schedule_perm_alarm_granted_body),
                    bodyDenied = stringResource(Res.string.schedule_perm_alarm_denied_body),
                    onOpenSettings = onOpenExactAlarmSettings,
                )
                PermissionStatusCard(
                    granted = postNotificationsGranted,
                    titleGranted = stringResource(Res.string.schedule_perm_post_granted_title),
                    titleDenied = stringResource(Res.string.schedule_perm_post_denied_title),
                    bodyGranted = stringResource(Res.string.schedule_perm_post_granted_body),
                    bodyDenied = stringResource(Res.string.schedule_perm_post_denied_body),
                    onOpenSettings = onOpenAppNotificationSettings,
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionLabel(
                    stringResource(Res.string.schedule_section_capture_scope),
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
                SegmentedControl(
                    options = listOf(CaptureMode.Allowlist, CaptureMode.All),
                    selected = policy.captureMode,
                    onSelect = onCaptureModeChange,
                    optionLabel = { mode ->
                        when (mode) {
                            CaptureMode.Allowlist -> modeAllowlistLabel
                            CaptureMode.All -> modeAllLabel
                        }
                    },
                )
                Text(
                    text = stringResource(
                        if (policy.captureMode == CaptureMode.Allowlist) {
                            Res.string.schedule_capture_scope_allowlist_hint
                        } else {
                            Res.string.schedule_capture_scope_all_hint
                        },
                    ),
                    style = Theme[typography][caption],
                    color = Theme[colors][textTertiary],
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionLabel(
                    stringResource(Res.string.schedule_section_cloud_triage),
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
                Surface(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .handCursor()
                                .toggleable(
                                    value = policy.cloudTriageEnabled,
                                    role = Role.Switch,
                                    onValueChange = onCloudTriageChange,
                                )
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .background(
                                        Theme[colors][if (policy.cloudTriageEnabled) accentSoft else surface2],
                                        RoundedCornerShape(Theme[radii][radiusSmall]),
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                UnstyledIcon(
                                    imageVector = Lucide.Sparkles,
                                    contentDescription = null,
                                    tint = Theme[colors][if (policy.cloudTriageEnabled) accentText else textSecondary],
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = stringResource(Res.string.schedule_cloud_triage_title),
                                    style = Theme[typography][body].copy(fontWeight = FontWeight.Medium),
                                    color = Theme[colors][textColor],
                                )
                                Text(
                                    text = stringResource(Res.string.schedule_cloud_triage_subtitle),
                                    style = Theme[typography][bodySmall],
                                    color = Theme[colors][textTertiary],
                                )
                            }
                            Switch(checked = policy.cloudTriageEnabled)
                        }
                        Divider()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            UnstyledIcon(
                                imageVector = Lucide.Lock,
                                contentDescription = null,
                                tint = Theme[colors][textTertiary],
                                modifier = Modifier.padding(top = 2.dp).size(14.dp),
                            )
                            Text(
                                text = stringResource(Res.string.schedule_cloud_triage_local_only_notice),
                                style = Theme[typography][caption],
                                color = Theme[colors][textTertiary],
                            )
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionLabel(
                    stringResource(Res.string.schedule_section_batch_interval),
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    BATCH_INTERVAL_OPTIONS.forEach { minutes ->
                        Chip(
                            text = stringResource(Res.string.schedule_batch_every_minutes, minutes),
                            selected = policy.batchIntervalMinutes == minutes,
                            onClick = { onBatchIntervalChange(minutes) },
                        )
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionLabel(
                    stringResource(Res.string.schedule_section_app_consent, policy.dailyAutoCapPerApp),
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Button(
                        text = stringResource(Res.string.schedule_select_common_apps),
                        onClick = onSelectCommonApps,
                        variant = ButtonVariant.Secondary,
                        size = ButtonSize.Small,
                        leadingIcon = Lucide.ListChecks,
                        enabled = policy.captureMode == CaptureMode.Allowlist,
                    )
                    Text(
                        text = stringResource(Res.string.schedule_select_common_apps_hint),
                        style = Theme[typography][caption],
                        color = Theme[colors][textTertiary],
                        modifier = Modifier.padding(horizontal = 2.dp),
                    )
                }
                Surface(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        candidates.forEachIndexed { index, app ->
                            if (index > 0) Divider()
                            AppSplitConsentRow(
                                app = app,
                                captureMode = policy.captureMode,
                                readAllowed = policy.isCaptureAllowed(app.packageName),
                                autoAllowed = policy.isAutoEventAllowed(app.packageName),
                                sevenDayCount = sevenDayAutoCounts[app.packageName] ?: 0,
                                onReadChange = { onAppCaptureAllowedChange(app.packageName, it) },
                                onAutoChange = { onAppAutoEventAllowedChange(app.packageName, it) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionStatusCard(
    granted: Boolean,
    titleGranted: String,
    titleDenied: String,
    bodyGranted: String,
    bodyDenied: String,
    onOpenSettings: () -> Unit,
) {
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    val tileColor = Theme[colors][if (granted) successSoft else warningSoft]
    val iconTint = Theme[colors][if (granted) success else warning]
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Theme[colors][surface], shape)
            .border(1.dp, Theme[colors][stroke], shape)
            .padding(14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .background(tileColor, RoundedCornerShape(Theme[radii][radiusSmall])),
            contentAlignment = Alignment.Center,
        ) {
            UnstyledIcon(
                imageVector = if (granted) Lucide.ShieldCheck else Lucide.ShieldAlert,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(18.dp),
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = if (granted) titleGranted else titleDenied,
                style = Theme[typography][body].copy(fontWeight = FontWeight.SemiBold),
                color = Theme[colors][textColor],
            )
            Text(
                text = if (granted) bodyGranted else bodyDenied,
                style = Theme[typography][caption],
                color = Theme[colors][textTertiary],
            )
        }
        Button(
            text = stringResource(
                if (granted) Res.string.schedule_perm_action_settings else Res.string.schedule_perm_action_enable,
            ),
            onClick = onOpenSettings,
            variant = if (granted) ButtonVariant.Secondary else ButtonVariant.Primary,
            size = ButtonSize.Small,
        )
    }
}

@Composable
private fun AppSplitConsentRow(
    app: AppConsentCandidate,
    captureMode: CaptureMode,
    readAllowed: Boolean,
    autoAllowed: Boolean,
    sevenDayCount: Int,
    onReadChange: (Boolean) -> Unit,
    onAutoChange: (Boolean) -> Unit,
) {
    val canToggleRead = captureMode == CaptureMode.Allowlist
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = app.label,
                    style = Theme[typography][body].copy(fontWeight = FontWeight.Medium),
                    color = Theme[colors][textColor],
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = app.packageName,
                    style = Theme[typography][code].copy(fontSize = 11.sp),
                    color = Theme[colors][textMuted],
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = stringResource(Res.string.schedule_app_7d_auto_count, sevenDayCount),
                style = Theme[typography][code].copy(fontSize = 11.sp),
                color = Theme[colors][if (sevenDayCount > 0) accentText else textTertiary],
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .alpha(if (canToggleRead) 1f else 0.6f)
                    .handCursor(canToggleRead)
                    .toggleable(
                        value = readAllowed,
                        enabled = canToggleRead,
                        role = Role.Switch,
                        onValueChange = onReadChange,
                    ),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(
                        if (canToggleRead) Res.string.schedule_app_read_toggle else Res.string.schedule_app_read_global,
                    ),
                    style = Theme[typography][bodySmall],
                    color = Theme[colors][textSecondary],
                )
                Switch(checked = readAllowed)
            }

            Row(
                modifier = Modifier
                    .weight(1f)
                    .alpha(if (readAllowed) 1f else 0.45f)
                    .handCursor(readAllowed)
                    .toggleable(
                        value = autoAllowed,
                        enabled = readAllowed,
                        role = Role.Switch,
                        onValueChange = onAutoChange,
                    ),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(Res.string.schedule_app_auto_event_toggle),
                    style = Theme[typography][bodySmall],
                    color = Theme[colors][textSecondary],
                )
                Switch(checked = autoAllowed)
            }
        }
    }
}

private fun buildConsentList(
    installedApps: List<AppConsentCandidate>,
    policy: NotifPolicyConfig,
    captures: List<NotificationCapture>,
    sevenDayAutoCounts: Map<String, Int>,
    defaultCandidates: List<AppConsentCandidate>,
): List<AppConsentCandidate> {
    val byPkg = LinkedHashMap<String, AppConsentCandidate>()
    for (app in installedApps) {
        if (app.packageName.isNotBlank()) byPkg[app.packageName] = app
    }
    for (cap in captures) {
        if (cap.packageName.isNotBlank() && cap.packageName !in byPkg) {
            byPkg[cap.packageName] = AppConsentCandidate(cap.packageName, cap.appLabel.ifBlank { cap.packageName })
        }
    }
    for (pkg in policy.allowedPackages + policy.autoEventPackages + sevenDayAutoCounts.keys) {
        if (pkg.isNotBlank() && pkg !in byPkg) {
            val defaultLabel = defaultCandidates.firstOrNull { it.packageName == pkg }?.label ?: pkg
            byPkg[pkg] = AppConsentCandidate(pkg, defaultLabel)
        }
    }
    if (byPkg.isEmpty()) {
        for (app in defaultCandidates) {
            byPkg[app.packageName] = app
        }
    }
    return byPkg.values.toList()
}
