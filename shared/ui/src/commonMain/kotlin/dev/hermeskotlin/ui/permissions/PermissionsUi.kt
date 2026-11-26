package dev.hermeskotlin.ui.permissions

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Activity
import com.composables.icons.lucide.AlarmClock
import com.composables.icons.lucide.BellRing
import com.composables.icons.lucide.Check
import com.composables.icons.lucide.Image
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.ShieldAlert
import com.composeunstyled.Text
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.designsystem.accentSoft
import dev.hermeskotlin.designsystem.accentText
import dev.hermeskotlin.designsystem.body
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonSize
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.Dialog
import dev.hermeskotlin.designsystem.components.Surface
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusSmall
import dev.hermeskotlin.designsystem.success
import dev.hermeskotlin.designsystem.surface2
import dev.hermeskotlin.designsystem.surface3
import dev.hermeskotlin.designsystem.text
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.designsystem.warning
import dev.hermeskotlin.ui.isDesktop
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.stringResource

/**
 * Proactive one-time permissions setup dialog shown on Android after signing in when core permissions
 * (notifications, app notification access, media/storage, or background battery keep-alive) are missing.
 */
@Composable
fun PermissionsOnboardingHost(active: Boolean) {
    if (isDesktop || !active) return
    val perms = rememberAppPermissions()
    val snap = perms.snapshot
    if (perms.onboardingDismissed || !snap.shouldPromptOnboarding) return

    Dialog(
        visible = true,
        onDismissRequest = perms::dismissOnboarding,
        title = stringResource(Res.string.permissions_onboarding_title),
        actions = {
            Button(
                stringResource(Res.string.permissions_onboarding_later),
                onClick = perms::dismissOnboarding,
                variant = ButtonVariant.Ghost,
                size = ButtonSize.Small,
            )
            if (snap.missingRuntimeAny) {
                Button(
                    stringResource(Res.string.permissions_onboarding_grant_runtime),
                    onClick = perms::requestEssentialRuntimePermissions,
                    size = ButtonSize.Small,
                )
            } else {
                Button(
                    stringResource(Res.string.permissions_onboarding_done),
                    onClick = perms::dismissOnboarding,
                    size = ButtonSize.Small,
                )
            }
        },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                stringResource(Res.string.permissions_onboarding_intro),
                style = Theme[typography][caption],
                color = Theme[colors][textTertiary],
            )
            PermissionStatusRow(
                icon = Lucide.BellRing,
                title = stringResource(Res.string.permissions_post_notifications_title),
                detail = stringResource(Res.string.permissions_post_notifications_detail),
                granted = snap.postNotifications,
                onAction = perms::requestNotifications,
            )
            PermissionStatusRow(
                icon = Lucide.ShieldAlert,
                title = stringResource(Res.string.permissions_listener_title),
                detail = stringResource(Res.string.permissions_listener_detail),
                granted = snap.notificationListener,
                onAction = perms::openNotificationListenerSettings,
            )
            PermissionStatusRow(
                icon = Lucide.Image,
                title = stringResource(Res.string.permissions_storage_title),
                detail = stringResource(Res.string.permissions_storage_detail),
                granted = snap.storageMedia,
                onAction = perms::requestStorageMedia,
            )
            PermissionStatusRow(
                icon = Lucide.AlarmClock,
                title = stringResource(Res.string.permissions_exact_alarm_title),
                detail = stringResource(Res.string.permissions_exact_alarm_detail),
                granted = snap.exactAlarm,
                onAction = perms::openExactAlarmSettings,
            )
            PermissionStatusRow(
                icon = Lucide.Activity,
                title = stringResource(Res.string.permissions_battery_title),
                detail = stringResource(Res.string.permissions_battery_detail),
                granted = snap.batteryUnrestricted,
                onAction = perms::requestIgnoreBatteryOptimizations,
            )
        }
    }
}

/**
 * Compact settings section exposing live status and one-tap grant controls for all 5 core Android permissions.
 */
@Composable
fun PermissionsSettingsBody(perms: AppPermissions) {
    val snap = perms.snapshot
    Column(Modifier.fillMaxWidth()) {
        if (snap.missingRuntimeAny) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    stringResource(Res.string.permissions_missing_summary, snap.missingCount),
                    style = Theme[typography][caption],
                    color = Theme[colors][warning],
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                )
                Button(
                    stringResource(Res.string.permissions_grant_all_runtime),
                    onClick = perms::requestEssentialRuntimePermissions,
                    size = ButtonSize.Small,
                )
            }
            ThinDivider()
        }
        PermissionSettingsRow(
            icon = Lucide.BellRing,
            title = stringResource(Res.string.permissions_post_notifications_title),
            detail = stringResource(Res.string.permissions_post_notifications_detail),
            granted = snap.postNotifications,
            onAction = perms::requestNotifications,
        )
        ThinDivider()
        PermissionSettingsRow(
            icon = Lucide.ShieldAlert,
            title = stringResource(Res.string.permissions_listener_title),
            detail = stringResource(Res.string.permissions_listener_detail),
            granted = snap.notificationListener,
            onAction = perms::openNotificationListenerSettings,
        )
        ThinDivider()
        PermissionSettingsRow(
            icon = Lucide.Image,
            title = stringResource(Res.string.permissions_storage_title),
            detail = stringResource(Res.string.permissions_storage_detail),
            granted = snap.storageMedia,
            onAction = perms::requestStorageMedia,
        )
        ThinDivider()
        PermissionSettingsRow(
            icon = Lucide.AlarmClock,
            title = stringResource(Res.string.permissions_exact_alarm_title),
            detail = stringResource(Res.string.permissions_exact_alarm_detail),
            granted = snap.exactAlarm,
            onAction = perms::openExactAlarmSettings,
        )
        ThinDivider()
        PermissionSettingsRow(
            icon = Lucide.Activity,
            title = stringResource(Res.string.permissions_battery_title),
            detail = stringResource(Res.string.permissions_battery_detail),
            granted = snap.batteryUnrestricted,
            onAction = perms::requestIgnoreBatteryOptimizations,
        )
    }
}

@Composable
private fun PermissionStatusRow(
    icon: ImageVector,
    title: String,
    detail: String,
    granted: Boolean,
    onAction: () -> Unit,
) {
    Surface(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(RoundedCornerShape(Theme[radii][radiusSmall]))
                    .background(if (granted) Theme[colors][accentSoft] else Theme[colors][surface2]),
                contentAlignment = Alignment.Center,
            ) {
                UnstyledIcon(
                    imageVector = if (granted) Lucide.Check else icon,
                    contentDescription = null,
                    tint = if (granted) Theme[colors][success] else Theme[colors][accentText],
                    modifier = Modifier.size(16.dp),
                )
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = Theme[typography][body], color = Theme[colors][text])
                Text(detail, style = Theme[typography][caption], color = Theme[colors][textTertiary])
            }
            if (granted) {
                Text(
                    stringResource(Res.string.permissions_state_granted),
                    style = Theme[typography][caption],
                    color = Theme[colors][success],
                )
            } else {
                Button(
                    stringResource(Res.string.permissions_action_grant),
                    onClick = onAction,
                    variant = ButtonVariant.Secondary,
                    size = ButtonSize.Small,
                )
            }
        }
    }
}

@Composable
private fun PermissionSettingsRow(
    icon: ImageVector,
    title: String,
    detail: String,
    granted: Boolean,
    onAction: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(RoundedCornerShape(Theme[radii][radiusSmall]))
                .background(Theme[colors][surface2]),
            contentAlignment = Alignment.Center,
        ) {
            UnstyledIcon(
                imageVector = if (granted) Lucide.Check else icon,
                contentDescription = null,
                tint = if (granted) Theme[colors][success] else Theme[colors][textTertiary],
                modifier = Modifier.size(16.dp),
            )
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = Theme[typography][body], color = Theme[colors][text])
            Text(detail, style = Theme[typography][caption], color = Theme[colors][textTertiary])
        }
        if (granted) {
            Text(
                stringResource(Res.string.permissions_state_granted),
                style = Theme[typography][caption],
                color = Theme[colors][success],
            )
        } else {
            Button(
                stringResource(Res.string.permissions_action_grant),
                onClick = onAction,
                variant = ButtonVariant.Secondary,
                size = ButtonSize.Small,
            )
        }
    }
}

@Composable
private fun ThinDivider() {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(start = 60.dp)
            .height(1.dp)
            .background(Theme[colors][surface3]),
    )
}
