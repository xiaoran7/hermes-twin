package dev.hermeskotlin.ui.phonecontrol

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Activity
import com.composables.icons.lucide.BellRing
import com.composables.icons.lucide.Check
import com.composables.icons.lucide.CircleStop
import com.composables.icons.lucide.Copy
import com.composables.icons.lucide.Globe
import com.composables.icons.lucide.KeyRound
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.MonitorSmartphone
import com.composables.icons.lucide.RefreshCw
import com.composables.icons.lucide.ShieldAlert
import com.composables.icons.lucide.ShieldCheck
import com.composables.icons.lucide.Zap
import com.composeunstyled.Text
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.vscreen.BiometricProof
import dev.hermeskotlin.core.vscreen.VScreenConfig
import dev.hermeskotlin.core.vscreen.VScreenRunRecord
import dev.hermeskotlin.core.vscreen.VScreenStatus
import dev.hermeskotlin.core.vscreen.VScreenWakeEvent
import dev.hermeskotlin.designsystem.accentText
import dev.hermeskotlin.designsystem.body
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.code
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonSize
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.SectionLabel
import dev.hermeskotlin.designsystem.components.Status
import dev.hermeskotlin.designsystem.components.StatusDot
import dev.hermeskotlin.designsystem.components.Surface
import dev.hermeskotlin.designsystem.components.Switch
import dev.hermeskotlin.designsystem.components.TextField
import dev.hermeskotlin.designsystem.components.handCursor
import dev.hermeskotlin.designsystem.danger
import dev.hermeskotlin.designsystem.dangerSoft
import dev.hermeskotlin.designsystem.label
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.radiusSmall
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.success
import dev.hermeskotlin.designsystem.successSoft
import dev.hermeskotlin.designsystem.surface2
import dev.hermeskotlin.designsystem.text
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.designsystem.warning
import dev.hermeskotlin.designsystem.warningSoft
import dev.hermeskotlin.designsystem.well
import dev.hermeskotlin.ui.components.relativeTime
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun ControlSection(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionLabel(title, modifier = Modifier.padding(start = 6.dp))
        Surface(Modifier.fillMaxWidth()) {
            Column(content = content)
        }
    }
}

@Composable
internal fun HairlineDivider() {
    Box(
        Modifier
            .padding(horizontal = 14.dp)
            .fillMaxWidth()
            .height(1.dp)
            .background(Theme[colors][stroke]),
    )
}

@Composable
internal fun ControlSwitchRow(
    title: String,
    detail: String?,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    icon: ImageVector,
    enabled: Boolean = true,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .handCursor(enabled)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(horizontal = 14.dp, vertical = 13.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(32.dp)
                .background(Theme[colors][surface2], RoundedCornerShape(Theme[radii][radiusSmall])),
            contentAlignment = Alignment.Center,
        ) {
            UnstyledIcon(icon, contentDescription = null, tint = Theme[colors][textSecondary], modifier = Modifier.size(16.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = Theme[typography][body], color = Theme[colors][text])
            if (detail != null) {
                Text(detail, style = Theme[typography][bodySmall], color = Theme[colors][textTertiary])
            }
        }
        Switch(checked)
    }
}

@Composable
internal fun VScreenConnectionCard(
    config: VScreenConfig,
    status: VScreenStatus,
    uiState: PhoneControlUiState,
    endpointField: TextFieldState,
    tokenField: TextFieldState,
    onAutoProbeChange: (Boolean) -> Unit,
    onSaveAndProbe: () -> Unit,
    onRefreshStatus: () -> Unit,
) {
    val (dotStatus, dotLabel) = resolveStatusDot(status, uiState.probing)
    ControlSection(stringResource(Res.string.vscreen_section_status)) {
        Column(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StatusDot(dotStatus, dotLabel, modifier = Modifier.weight(1f))
                if (status.appVersion != null) {
                    BadgePill(
                        text = "v${status.appVersion}",
                        fg = Theme[colors][textSecondary],
                        bg = Theme[colors][surface2],
                    )
                }
            }

            if (status.reachable) {
                VScreenReadinessMeta(status)
            } else if (!status.error.isNullOrBlank()) {
                Text(
                    status.error.orEmpty(),
                    style = Theme[typography][bodySmall],
                    color = Theme[colors][danger],
                )
            }

            TextField(
                state = endpointField,
                label = stringResource(Res.string.vscreen_endpoint_label),
                placeholder = VScreenConfig.DEFAULT_LOCAL_ENDPOINT,
                supportingText = stringResource(Res.string.vscreen_endpoint_support),
                leadingIcon = Lucide.Globe,
                clearable = true,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Next,
                ),
            )

            TextField(
                state = tokenField,
                label = stringResource(Res.string.vscreen_token_label),
                placeholder = stringResource(Res.string.vscreen_token_placeholder),
                supportingText = stringResource(Res.string.vscreen_token_support),
                leadingIcon = Lucide.KeyRound,
                password = true,
                clearable = true,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    imeAction = ImeAction.Done,
                ),
                onKeyboardAction = { onSaveAndProbe() },
            )

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    text = stringResource(Res.string.vscreen_save_and_probe),
                    onClick = onSaveAndProbe,
                    variant = ButtonVariant.Primary,
                    size = ButtonSize.Medium,
                    loading = uiState.probing,
                    leadingIcon = Lucide.MonitorSmartphone,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    text = stringResource(Res.string.vscreen_refresh),
                    onClick = onRefreshStatus,
                    variant = ButtonVariant.Outline,
                    size = ButtonSize.Medium,
                    enabled = !uiState.probing,
                    leadingIcon = Lucide.RefreshCw,
                )
            }
        }
        HairlineDivider()
        ControlSwitchRow(
            title = stringResource(Res.string.vscreen_auto_probe_title),
            detail = stringResource(Res.string.vscreen_auto_probe_detail),
            checked = config.autoProbeLocalPorts,
            onCheckedChange = onAutoProbeChange,
            icon = Lucide.Activity,
        )
    }
}

@Composable
private fun VScreenReadinessMeta(status: VScreenStatus) {
    val parts = mutableListOf<String>()
    val privilege = status.privilege
    if (privilege != null) {
        parts.add(stringResource(Res.string.vscreen_meta_privilege, privilege))
    }
    val connection = status.connection
    if (connection != null) {
        parts.add(stringResource(Res.string.vscreen_meta_connection, connection))
    }
    parts.add(
        stringResource(
            if (status.accessibilityConnected) {
                Res.string.vscreen_meta_accessibility_on
            } else {
                Res.string.vscreen_meta_accessibility_off
            },
        ),
    )
    val displayId = status.displayId
    if (displayId != null) {
        parts.add(stringResource(Res.string.vscreen_meta_display_id, displayId))
    }
    if (status.activeKeeps > 0) {
        parts.add(stringResource(Res.string.vscreen_meta_active_keeps, status.activeKeeps))
    }

    Column(
        Modifier
            .fillMaxWidth()
            .background(Theme[colors][well], RoundedCornerShape(Theme[radii][radiusMedium]))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            parts.joinToString(" · "),
            style = Theme[typography][bodySmall],
            color = Theme[colors][textSecondary],
        )
        if (!status.currentApp.isNullOrBlank()) {
            Text(
                stringResource(Res.string.vscreen_meta_current_app, status.currentApp.orEmpty()),
                style = Theme[typography][caption],
                color = Theme[colors][textTertiary],
            )
        }
        if (status.userTakeover) {
            Text(
                stringResource(Res.string.vscreen_meta_user_takeover),
                style = Theme[typography][caption],
                color = Theme[colors][warning],
            )
        }
        if (status.userStopped) {
            Text(
                stringResource(Res.string.vscreen_meta_user_stopped),
                style = Theme[typography][caption],
                color = Theme[colors][danger],
            )
        }
        if (status.blockingReasons.isNotEmpty()) {
            var joinedReasons = ""
            for (reason in status.blockingReasons) {
                joinedReasons = if (joinedReasons.isEmpty()) {
                    reason
                } else {
                    stringResource(Res.string.vscreen_blocking_item_join, joinedReasons, reason)
                }
            }
            Text(
                stringResource(Res.string.vscreen_meta_blocking_reasons, joinedReasons),
                style = Theme[typography][caption],
                color = Theme[colors][warning],
            )
        }
    }
}

@Composable
internal fun SecurityControlCard(
    config: VScreenConfig,
    uiState: PhoneControlUiState,
    activeRunCount: Int,
    lastProof: BiometricProof?,
    lastGuardError: String?,
    onToggleArmed: (Boolean) -> Unit,
    onKillSwitch: () -> Unit,
) {
    ControlSection(stringResource(Res.string.vscreen_section_security)) {
        val armDetail = when {
            config.armed -> {
                val chip = if (lastProof?.strongBoxBacked == true) "StrongBox" else "TEE"
                stringResource(Res.string.vscreen_arm_detail_armed, chip, activeRunCount)
            }
            !uiState.biometricAvailable -> stringResource(Res.string.vscreen_arm_detail_unavailable)
            else -> stringResource(Res.string.vscreen_arm_detail_locked)
        }
        ControlSwitchRow(
            title = stringResource(Res.string.vscreen_arm_title),
            detail = armDetail,
            checked = config.armed,
            onCheckedChange = onToggleArmed,
            icon = if (config.armed) Lucide.ShieldCheck else Lucide.ShieldAlert,
            enabled = !uiState.arming && !uiState.stopping,
        )
        if (!lastGuardError.isNullOrBlank()) {
            Text(
                lastGuardError,
                style = Theme[typography][caption],
                color = Theme[colors][danger],
                modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 10.dp),
            )
        }
        HairlineDivider()
        Column(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                text = stringResource(Res.string.vscreen_kill_switch),
                onClick = onKillSwitch,
                variant = ButtonVariant.Danger,
                size = ButtonSize.Large,
                loading = uiState.stopping,
                leadingIcon = Lucide.CircleStop,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                stringResource(Res.string.vscreen_kill_switch_hint),
                style = Theme[typography][caption],
                color = Theme[colors][textTertiary],
            )
        }
    }
}

@Composable
internal fun EventTargetSetupCard(
    configured: Boolean,
    copied: Boolean,
    onCopyPackage: () -> Unit,
    onConfiguredChange: (Boolean) -> Unit,
) {
    ControlSection(stringResource(Res.string.vscreen_section_event_target)) {
        Column(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                stringResource(Res.string.vscreen_event_target_intro),
                style = Theme[typography][bodySmall],
                color = Theme[colors][textSecondary],
            )
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(Theme[colors][well], RoundedCornerShape(Theme[radii][radiusMedium]))
                    .border(1.dp, Theme[colors][stroke], RoundedCornerShape(Theme[radii][radiusMedium]))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "event_target = ${VScreenConfig.EVENT_TARGET_PACKAGE}",
                    style = Theme[typography][code],
                    color = Theme[colors][accentText],
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    text = stringResource(if (copied) Res.string.vscreen_copied else Res.string.vscreen_copy_package),
                    onClick = onCopyPackage,
                    variant = ButtonVariant.Secondary,
                    size = ButtonSize.Small,
                    leadingIcon = if (copied) Lucide.Check else Lucide.Copy,
                )
            }
            Text(
                stringResource(Res.string.vscreen_event_target_relay_hint),
                style = Theme[typography][caption],
                color = Theme[colors][textTertiary],
            )
        }
        HairlineDivider()
        ControlSwitchRow(
            title = stringResource(Res.string.vscreen_event_target_configured_title),
            detail = stringResource(
                if (configured) {
                    Res.string.vscreen_event_target_configured_on
                } else {
                    Res.string.vscreen_event_target_configured_off
                },
            ),
            checked = configured,
            onCheckedChange = onConfiguredChange,
            icon = Lucide.BellRing,
        )
    }
}

@Composable
internal fun RecentActivityCards(
    recentRuns: List<VScreenRunRecord>,
    wakeEvents: List<VScreenWakeEvent>,
    nowMillis: Long,
) {
    ControlSection(stringResource(Res.string.vscreen_section_recent_runs)) {
        if (recentRuns.isEmpty()) {
            EmptyTimelineRow(stringResource(Res.string.vscreen_empty_runs))
        } else {
            recentRuns.take(12).forEachIndexed { idx, run ->
                if (idx > 0) HairlineDivider()
                RunRecordRow(run, nowMillis)
            }
        }
    }

    ControlSection(stringResource(Res.string.vscreen_section_wake_events)) {
        if (wakeEvents.isEmpty()) {
            EmptyTimelineRow(stringResource(Res.string.vscreen_empty_wake_events))
        } else {
            wakeEvents.take(15).forEachIndexed { idx, event ->
                if (idx > 0) HairlineDivider()
                WakeEventRow(event, nowMillis)
            }
        }
    }
}

@Composable
private fun RunRecordRow(run: VScreenRunRecord, nowMillis: Long) {
    val (badgeText, badgeFg, badgeBg) = when {
        run.ok -> Triple(stringResource(Res.string.vscreen_badge_ok), Theme[colors][success], Theme[colors][successSoft])
        run.recoverable -> Triple(stringResource(Res.string.vscreen_badge_recoverable), Theme[colors][warning], Theme[colors][warningSoft])
        else -> Triple(stringResource(Res.string.vscreen_badge_blocked), Theme[colors][danger], Theme[colors][dangerSoft])
    }
    val argsText = run.args.joinToString(" ").ifBlank { stringResource(Res.string.vscreen_empty_args) }
    val rawAge = relativeTime(run.atMillis / 1000.0, nowMillis)
    val age = if (rawAge.isEmpty() || rawAge == "now") stringResource(Res.string.vscreen_time_just_now) else rawAge
    val sessionLabel = stringResource(Res.string.vscreen_meta_session, run.session)
    val metaParts = mutableListOf<String>()
    if (run.code.isNotBlank()) metaParts.add(run.code)
    metaParts.add(sessionLabel)
    if (run.durationMs > 0L) metaParts.add("${run.durationMs}ms")
    metaParts.add(age)

    Column(
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                argsText,
                style = Theme[typography][code],
                color = Theme[colors][text],
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            BadgePill(badgeText, badgeFg, badgeBg)
        }
        Text(metaParts.joinToString(" · "), style = Theme[typography][caption], color = Theme[colors][textTertiary])
        if (run.summary.isNotBlank()) {
            Text(
                run.summary,
                style = Theme[typography][bodySmall],
                color = Theme[colors][textSecondary],
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun WakeEventRow(event: VScreenWakeEvent, nowMillis: Long) {
    val (relayText, relayFg, relayBg) = when {
        event.relayed -> Triple(stringResource(Res.string.vscreen_relay_sent), Theme[colors][success], Theme[colors][successSoft])
        !event.relayError.isNullOrBlank() -> Triple(stringResource(Res.string.vscreen_relay_failed), Theme[colors][danger], Theme[colors][dangerSoft])
        else -> Triple(stringResource(Res.string.vscreen_relay_local_only), Theme[colors][textSecondary], Theme[colors][surface2])
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            Modifier
                .padding(top = 2.dp)
                .size(28.dp)
                .background(Theme[colors][surface2], RoundedCornerShape(Theme[radii][radiusSmall])),
            contentAlignment = Alignment.Center,
        ) {
            UnstyledIcon(Lucide.Zap, contentDescription = null, tint = Theme[colors][accentText], modifier = Modifier.size(14.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val headline = buildString {
                    if (event.seq > 0L) append("#${event.seq} ")
                    append(event.name.ifBlank { event.kind })
                }
                Text(
                    headline,
                    style = Theme[typography][body].copy(fontWeight = FontWeight.Medium),
                    color = Theme[colors][text],
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                BadgePill(relayText, relayFg, relayBg)
            }
            if (event.summary.isNotBlank()) {
                Text(
                    event.summary,
                    style = Theme[typography][bodySmall],
                    color = Theme[colors][textSecondary],
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val rawAge = relativeTime(event.receivedAtMillis / 1000.0, nowMillis)
            val age = if (rawAge.isEmpty() || rawAge == "now") stringResource(Res.string.vscreen_time_just_now) else rawAge
            Text(
                stringResource(Res.string.vscreen_wake_meta, event.kind, event.session, age),
                style = Theme[typography][caption],
                color = Theme[colors][textTertiary],
            )
            if (!event.relayError.isNullOrBlank()) {
                Text(
                    event.relayError.orEmpty(),
                    style = Theme[typography][caption],
                    color = Theme[colors][danger],
                )
            }
        }
    }
}

@Composable
private fun EmptyTimelineRow(message: String) {
    Text(
        message,
        style = Theme[typography][bodySmall],
        color = Theme[colors][textTertiary],
        modifier = Modifier.fillMaxWidth().padding(14.dp),
    )
}

@Composable
internal fun BadgePill(text: String, fg: Color, bg: Color) {
    Box(
        Modifier
            .background(bg, RoundedCornerShape(Theme[radii][radiusSmall]))
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(text, style = Theme[typography][label], color = fg, maxLines = 1)
    }
}

@Composable
private fun resolveStatusDot(status: VScreenStatus, probing: Boolean): Pair<Status, String> {
    val endpointLabel = status.endpointUrl.ifBlank { stringResource(Res.string.vscreen_status_loopback) }
    return when {
        probing -> Status.Neutral to stringResource(Res.string.vscreen_status_probing)
        status.ready -> Status.Ok to stringResource(Res.string.vscreen_status_ready, endpointLabel)
        status.reachable -> Status.Warning to stringResource(Res.string.vscreen_status_reachable_not_ready, endpointLabel)
        status.checkedAtMillis > 0L -> Status.Error to stringResource(Res.string.vscreen_status_unreachable)
        else -> Status.Neutral to stringResource(Res.string.vscreen_status_not_probed)
    }
}
