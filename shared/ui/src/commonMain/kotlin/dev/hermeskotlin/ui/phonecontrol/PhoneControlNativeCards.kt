package dev.hermeskotlin.ui.phonecontrol

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Camera
import com.composables.icons.lucide.CircleAlert
import com.composables.icons.lucide.CircleCheck
import com.composables.icons.lucide.Cpu
import com.composables.icons.lucide.Globe
import com.composables.icons.lucide.KeyRound
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.MonitorSmartphone
import com.composables.icons.lucide.RefreshCw
import com.composables.icons.lucide.ShieldCheck
import com.composables.icons.lucide.Smartphone
import com.composeunstyled.Text
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.vscreen.NativeShizukuState
import dev.hermeskotlin.core.vscreen.ShizukuDisplayMode
import dev.hermeskotlin.core.vscreen.VScreenBackendMode
import dev.hermeskotlin.core.vscreen.VScreenConfig
import dev.hermeskotlin.designsystem.body
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonSize
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.SegmentedControl
import dev.hermeskotlin.designsystem.components.Status
import dev.hermeskotlin.designsystem.components.StatusDot
import dev.hermeskotlin.designsystem.danger
import dev.hermeskotlin.designsystem.dangerSoft
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusMedium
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
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.stringResource

/** Top backend selector switching between built-in Shizuku SDK (default) and external Agent-VScreen. */
@Composable
internal fun BackendModeSelectorCard(
    selected: VScreenBackendMode,
    onSelect: (VScreenBackendMode) -> Unit,
) {
    val nativeLabel = stringResource(Res.string.shizuku_backend_native)
    val externalLabel = stringResource(Res.string.shizuku_backend_external)
    ControlSection(stringResource(Res.string.shizuku_backend_section)) {
        Column(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SegmentedControl(
                options = listOf(
                    VScreenBackendMode.NATIVE_SHIZUKU,
                    VScreenBackendMode.EXTERNAL_AGENT_VSCREEN,
                ),
                selected = selected,
                onSelect = onSelect,
                optionLabel = { mode ->
                    when (mode) {
                        VScreenBackendMode.NATIVE_SHIZUKU -> nativeLabel
                        VScreenBackendMode.EXTERNAL_AGENT_VSCREEN -> externalLabel
                    }
                },
                optionIcon = { mode ->
                    when (mode) {
                        VScreenBackendMode.NATIVE_SHIZUKU -> Lucide.Cpu
                        VScreenBackendMode.EXTERNAL_AGENT_VSCREEN -> Lucide.Globe
                    }
                },
            )
            Text(
                stringResource(
                    if (selected == VScreenBackendMode.NATIVE_SHIZUKU) {
                        Res.string.shizuku_backend_native_hint
                    } else {
                        Res.string.shizuku_backend_external_hint
                    },
                ),
                style = Theme[typography][caption],
                color = Theme[colors][textTertiary],
            )
        }
    }
}

/** Real-time native Shizuku status, permission grant, display mode switch, and local self-check card. */
@Composable
internal fun NativeShizukuCard(
    config: VScreenConfig,
    shizukuState: NativeShizukuState,
    uiState: PhoneControlUiState,
    onRequestPermission: () -> Unit,
    onRefreshStatus: () -> Unit,
    onDisplayModeChange: (ShizukuDisplayMode) -> Unit,
    onRunSelfCheck: () -> Unit,
) {
    val (dotStatus, dotLabel) = when {
        uiState.probing -> Status.Neutral to stringResource(Res.string.vscreen_status_probing)
        shizukuState.ready -> Status.Ok to stringResource(Res.string.shizuku_dot_ready)
        shizukuState.binderAlive -> Status.Warning to stringResource(Res.string.shizuku_dot_need_perm)
        else -> Status.Error to stringResource(Res.string.shizuku_dot_stopped)
    }

    ControlSection(stringResource(Res.string.shizuku_section_status)) {
        Column(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StatusDot(dotStatus, dotLabel, modifier = Modifier.weight(1f))
                if (shizukuState.shizukuVersion > 0) {
                    BadgePill(
                        text = stringResource(Res.string.shizuku_status_version_badge, shizukuState.shizukuVersion),
                        fg = Theme[colors][textSecondary],
                        bg = Theme[colors][surface2],
                    )
                }
            }

            NativeShizukuReadinessBox(shizukuState)

            if (!shizukuState.binderAlive) {
                Text(
                    stringResource(Res.string.shizuku_guide_start),
                    style = Theme[typography][caption],
                    color = Theme[colors][textTertiary],
                )
            } else if (!shizukuState.lastError.isNullOrBlank() && !shizukuState.ready) {
                Text(
                    shizukuState.lastError.orEmpty(),
                    style = Theme[typography][caption],
                    color = Theme[colors][warning],
                )
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    text = stringResource(
                        if (shizukuState.permissionGranted) {
                            Res.string.shizuku_btn_permission_granted
                        } else {
                            Res.string.shizuku_btn_request_permission
                        },
                    ),
                    onClick = onRequestPermission,
                    variant = if (shizukuState.permissionGranted) ButtonVariant.Secondary else ButtonVariant.Primary,
                    size = ButtonSize.Medium,
                    enabled = shizukuState.binderAlive && !shizukuState.permissionGranted,
                    leadingIcon = if (shizukuState.permissionGranted) Lucide.ShieldCheck else Lucide.KeyRound,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    text = stringResource(Res.string.shizuku_btn_refresh),
                    onClick = onRefreshStatus,
                    variant = ButtonVariant.Outline,
                    size = ButtonSize.Medium,
                    loading = uiState.probing,
                    leadingIcon = Lucide.RefreshCw,
                )
            }
        }

        HairlineDivider()

        val virtualLabel = stringResource(Res.string.shizuku_display_virtual)
        val mainLabel = stringResource(Res.string.shizuku_display_main)
        Column(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                stringResource(Res.string.shizuku_display_mode_label),
                style = Theme[typography][body],
                color = Theme[colors][text],
            )
            SegmentedControl(
                options = listOf(
                    ShizukuDisplayMode.MAIN_SCREEN,
                    ShizukuDisplayMode.VIRTUAL_DISPLAY,
                ),
                selected = config.displayMode,
                onSelect = onDisplayModeChange,
                optionLabel = { mode ->
                    when (mode) {
                        ShizukuDisplayMode.VIRTUAL_DISPLAY -> virtualLabel
                        ShizukuDisplayMode.MAIN_SCREEN -> mainLabel
                    }
                },
                optionIcon = { mode ->
                    when (mode) {
                        ShizukuDisplayMode.VIRTUAL_DISPLAY -> Lucide.MonitorSmartphone
                        ShizukuDisplayMode.MAIN_SCREEN -> Lucide.Smartphone
                    }
                },
            )
            Text(
                stringResource(
                    if (config.displayMode == ShizukuDisplayMode.VIRTUAL_DISPLAY) {
                        Res.string.shizuku_display_virtual_hint
                    } else {
                        Res.string.shizuku_display_main_hint
                    },
                ),
                style = Theme[typography][caption],
                color = Theme[colors][textTertiary],
            )
        }

        HairlineDivider()

        Column(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Button(
                text = stringResource(Res.string.shizuku_btn_self_check),
                onClick = onRunSelfCheck,
                variant = ButtonVariant.Secondary,
                size = ButtonSize.Medium,
                loading = uiState.selfChecking,
                enabled = shizukuState.ready && !uiState.selfChecking,
                leadingIcon = Lucide.Camera,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                stringResource(Res.string.shizuku_self_check_hint),
                style = Theme[typography][caption],
                color = Theme[colors][textTertiary],
            )
            uiState.selfCheck?.let { SelfCheckSummaryBox(it) }
        }
    }
}

@Composable
private fun NativeShizukuReadinessBox(shizukuState: NativeShizukuState) {
    Column(
        Modifier
            .fillMaxWidth()
            .background(Theme[colors][well], RoundedCornerShape(Theme[radii][radiusMedium]))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        StatusKeyValueRow(
            label = stringResource(Res.string.shizuku_status_service_label),
            value = stringResource(
                if (shizukuState.binderAlive) Res.string.shizuku_status_running else Res.string.shizuku_status_stopped,
            ),
            positive = shizukuState.binderAlive,
        )
        StatusKeyValueRow(
            label = stringResource(Res.string.shizuku_status_permission_label),
            value = stringResource(
                if (shizukuState.permissionGranted) Res.string.shizuku_status_granted else Res.string.shizuku_status_denied,
            ),
            positive = shizukuState.permissionGranted,
        )

        val metaParts = buildList {
            if (shizukuState.shizukuUid == 0) {
                add(stringResource(Res.string.shizuku_status_uid_root))
            } else if (shizukuState.shizukuUid == 2000) {
                add(stringResource(Res.string.shizuku_status_uid_adb))
            }
            if (shizukuState.ready) {
                add(
                    stringResource(
                        if (shizukuState.serviceBound) {
                            Res.string.shizuku_status_user_service_bound
                        } else {
                            Res.string.shizuku_status_user_service_standby
                        },
                    ),
                )
            }
            shizukuState.virtualDisplayId?.let { id ->
                add(stringResource(Res.string.shizuku_status_vdisplay_active, id))
            }
        }
        if (metaParts.isNotEmpty()) {
            Text(
                metaParts.joinToString(" · "),
                style = Theme[typography][caption],
                color = Theme[colors][textTertiary],
            )
        }
    }
}

@Composable
private fun StatusKeyValueRow(label: String, value: String, positive: Boolean) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = Theme[typography][bodySmall], color = Theme[colors][textSecondary])
        BadgePill(
            text = value,
            fg = if (positive) Theme[colors][success] else Theme[colors][warning],
            bg = if (positive) Theme[colors][successSoft] else Theme[colors][warningSoft],
        )
    }
}

@Composable
private fun SelfCheckSummaryBox(result: SelfCheckResult) {
    val fg = if (result.ok) Theme[colors][success] else Theme[colors][danger]
    val bg = if (result.ok) Theme[colors][successSoft] else Theme[colors][dangerSoft]
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    val message = when {
        !result.ok -> stringResource(Res.string.shizuku_self_check_fail, result.error.orEmpty())
        result.screenshotKb > 0 -> stringResource(
            Res.string.shizuku_self_check_pass,
            result.elementCount,
            result.screenshotKb,
        )
        else -> stringResource(Res.string.shizuku_self_check_pass_no_shot, result.elementCount)
    }
    Row(
        Modifier
            .fillMaxWidth()
            .background(bg, shape)
            .border(1.dp, fg.copy(alpha = 0.25f), shape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        UnstyledIcon(
            if (result.ok) Lucide.CircleCheck else Lucide.CircleAlert,
            contentDescription = null,
            tint = fg,
            modifier = Modifier.size(16.dp),
        )
        Text(
            message,
            style = Theme[typography][bodySmall],
            color = fg,
        )
    }
}
