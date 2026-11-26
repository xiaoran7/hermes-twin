package dev.hermeskotlin.ui.agenthub

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.CircleUser
import com.composables.icons.lucide.Globe
import com.composables.icons.lucide.KeyRound
import com.composables.icons.lucide.Lock
import com.composables.icons.lucide.LogOut
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Mail
import com.composables.icons.lucide.ShieldCheck
import com.composeunstyled.Text
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.agenthub.AgentHubAuthExpiredReason
import dev.hermeskotlin.core.agenthub.AgentHubConnectionTestResult
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.BottomSheet
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonSize
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.SegmentedControl
import dev.hermeskotlin.designsystem.components.SheetHeader
import dev.hermeskotlin.designsystem.components.Status
import dev.hermeskotlin.designsystem.components.StatusDot
import dev.hermeskotlin.designsystem.components.TextField
import dev.hermeskotlin.designsystem.components.handCursor
import dev.hermeskotlin.designsystem.label as labelStyle
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.strokeStrong
import dev.hermeskotlin.designsystem.success
import dev.hermeskotlin.designsystem.successSoft
import dev.hermeskotlin.designsystem.surface
import dev.hermeskotlin.designsystem.surface2
import dev.hermeskotlin.designsystem.text as textColor
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.stringResource

/**
 * Gateway connection & authentication bottom sheet for AgentHub.
 * Supports production cookie sign-in (`POST /v1/auth/login`) as the default mode alongside
 * Bearer Token auth and optional Cloudflare Access Service Token headers.
 */
@Composable
internal fun AgentHubConfigSheet(
    visible: Boolean,
    isAlreadyConfigured: Boolean,
    isSignedInWithCookie: Boolean,
    signedInEmail: String,
    isSessionExpired: Boolean = false,
    authExpiredReason: AgentHubAuthExpiredReason? = null,
    authMode: AgentHubAuthMode,
    gatewayUrlField: TextFieldState,
    emailField: TextFieldState,
    passwordField: TextFieldState,
    bearerTokenField: TextFieldState,
    cfClientIdField: TextFieldState,
    cfClientSecretField: TextFieldState,
    urlError: String?,
    loginError: String?,
    isSigningIn: Boolean,
    isSigningOut: Boolean,
    isTesting: Boolean,
    isSaving: Boolean,
    isDisconnecting: Boolean = false,
    testResult: AgentHubConnectionTestResult?,
    testErrorMessage: String?,
    onSelectAuthMode: (AgentHubAuthMode) -> Unit,
    onDismiss: () -> Unit,
    onSignIn: () -> Unit,
    onSignOut: () -> Unit,
    onTest: () -> Unit,
    onSave: () -> Unit,
    onDisconnect: () -> Unit,
) {
    var showCloudflareFields by rememberSaveable(visible) {
        mutableStateOf(cfClientIdField.text.isNotEmpty() || cfClientSecretField.text.isNotEmpty())
    }
    val accountTabLabel = stringResource(Res.string.agenthub_auth_mode_account)
    val tokenTabLabel = stringResource(Res.string.agenthub_auth_mode_token)
    val isBusy = isSigningIn || isSigningOut || isTesting || isSaving || isDisconnecting

    BottomSheet(visible = visible, onDismiss = onDismiss) {
        SheetHeader(
            title = stringResource(Res.string.agenthub_config_title),
            subtitle = stringResource(Res.string.agenthub_config_subtitle),
        )
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SegmentedControl(
                options = listOf(AgentHubAuthMode.Account, AgentHubAuthMode.BearerToken),
                selected = authMode,
                onSelect = onSelectAuthMode,
                optionLabel = { mode ->
                    when (mode) {
                        AgentHubAuthMode.Account -> accountTabLabel
                        AgentHubAuthMode.BearerToken -> tokenTabLabel
                    }
                },
                enabled = !isBusy,
            )

            if (isSessionExpired && !isSignedInWithCookie) {
                val expiredPrompt = stringResource(
                    if (authExpiredReason == AgentHubAuthExpiredReason.BearerTokenRejected) {
                        Res.string.agenthub_token_expired_banner
                    } else {
                        Res.string.agenthub_session_expired_banner
                    },
                )
                ConfigStatusBox(status = Status.Warning, text = expiredPrompt)
            } else if (authMode == AgentHubAuthMode.Account && isSignedInWithCookie) {
                SignedInAccountBanner(
                    signedInEmail = signedInEmail,
                    isSigningOut = isSigningOut,
                    enabled = !isBusy,
                    onSignOut = onSignOut,
                )
            }

            TextField(
                state = gatewayUrlField,
                label = stringResource(Res.string.agenthub_gateway_url_label),
                placeholder = stringResource(Res.string.agenthub_gateway_url_placeholder),
                supportingText = stringResource(Res.string.agenthub_gateway_url_support),
                error = urlError,
                enabled = !isBusy,
                leadingIcon = Lucide.Globe,
                clearable = true,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Next,
                    autoCorrectEnabled = false,
                ),
            )

            if (authMode == AgentHubAuthMode.Account) {
                TextField(
                    state = emailField,
                    label = stringResource(Res.string.agenthub_email_label),
                    placeholder = stringResource(Res.string.agenthub_email_placeholder),
                    enabled = !isBusy,
                    leadingIcon = Lucide.Mail,
                    clearable = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Email,
                        imeAction = ImeAction.Next,
                        autoCorrectEnabled = false,
                    ),
                )
                TextField(
                    state = passwordField,
                    label = stringResource(Res.string.agenthub_password_label),
                    placeholder = stringResource(Res.string.agenthub_password_placeholder),
                    supportingText = stringResource(Res.string.agenthub_password_support),
                    enabled = !isBusy,
                    password = true,
                    leadingIcon = Lucide.Lock,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    onKeyboardAction = {
                        if (!isBusy) onSignIn()
                    },
                )
            } else {
                TextField(
                    state = bearerTokenField,
                    label = stringResource(Res.string.agenthub_bearer_token_label),
                    placeholder = stringResource(Res.string.agenthub_bearer_token_placeholder),
                    enabled = !isBusy,
                    password = true,
                    leadingIcon = Lucide.KeyRound,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                )
            }

            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Theme[radii][radiusMedium]))
                    .handCursor()
                    .clickable { showCloudflareFields = !showCloudflareFields }
                    .padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                UnstyledIcon(
                    if (showCloudflareFields) Lucide.ChevronDown else Lucide.ChevronRight,
                    contentDescription = null,
                    tint = Theme[colors][textTertiary],
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    stringResource(Res.string.agenthub_cf_access_header),
                    style = Theme[typography][labelStyle],
                    color = Theme[colors][textSecondary],
                )
            }

            if (showCloudflareFields) {
                TextField(
                    state = cfClientIdField,
                    label = stringResource(Res.string.agenthub_cf_client_id_label),
                    placeholder = stringResource(Res.string.agenthub_cf_client_id_placeholder),
                    enabled = !isBusy,
                    leadingIcon = Lucide.ShieldCheck,
                    clearable = true,
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                )
                TextField(
                    state = cfClientSecretField,
                    label = stringResource(Res.string.agenthub_cf_client_secret_label),
                    placeholder = stringResource(Res.string.agenthub_cf_client_secret_placeholder),
                    enabled = !isBusy,
                    password = true,
                    leadingIcon = Lucide.Lock,
                )
            }

            if (authMode == AgentHubAuthMode.Account) {
                if (loginError != null && loginError != urlError) {
                    ConfigStatusBox(status = Status.Error, text = loginError)
                }
                Button(
                    text = stringResource(Res.string.agenthub_sign_in_connect),
                    onClick = onSignIn,
                    variant = ButtonVariant.Primary,
                    size = ButtonSize.Medium,
                    loading = isSigningIn,
                    enabled = !isBusy,
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                )
            } else {
                if (testResult != null && (testResult.ok || testErrorMessage != urlError)) {
                    val testText = if (testResult.ok) {
                        stringResource(
                            Res.string.agenthub_test_ok_summary,
                            testResult.onlineRunnerCount,
                            testResult.runnerCount,
                            testResult.sessionCount,
                            testResult.latencyMillis,
                        )
                    } else {
                        testErrorMessage
                            ?: testResult.message.ifBlank { stringResource(Res.string.agenthub_err_connection_test_failed) }
                    }
                    ConfigStatusBox(
                        status = if (testResult.ok) Status.Ok else Status.Error,
                        text = testText,
                    )
                }

                Row(
                    Modifier.fillMaxWidth().padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        text = stringResource(Res.string.agenthub_test_connection),
                        onClick = onTest,
                        variant = ButtonVariant.Outline,
                        size = ButtonSize.Medium,
                        loading = isTesting,
                        enabled = !isBusy,
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        text = stringResource(Res.string.agenthub_save_connect),
                        onClick = onSave,
                        variant = ButtonVariant.Primary,
                        size = ButtonSize.Medium,
                        loading = isSaving,
                        enabled = !isBusy,
                        modifier = Modifier.weight(1.4f),
                    )
                }
            }

            if (isAlreadyConfigured) {
                Button(
                    text = stringResource(Res.string.agenthub_disconnect_gateway),
                    onClick = onDisconnect,
                    variant = ButtonVariant.Ghost,
                    size = ButtonSize.Small,
                    loading = isDisconnecting,
                    enabled = !isBusy,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
            }
        }
    }
}

@Composable
private fun SignedInAccountBanner(
    signedInEmail: String,
    isSigningOut: Boolean,
    enabled: Boolean,
    onSignOut: () -> Unit,
) {
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    val badgeText = if (signedInEmail.isNotBlank()) {
        stringResource(Res.string.agenthub_signed_in_as, signedInEmail)
    } else {
        stringResource(Res.string.agenthub_signed_in_session)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Theme[colors][surface], shape)
            .border(1.dp, Theme[colors][stroke], shape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .background(Theme[colors][successSoft], shape),
            contentAlignment = Alignment.Center,
        ) {
            UnstyledIcon(
                imageVector = Lucide.CircleUser,
                contentDescription = null,
                tint = Theme[colors][success],
                modifier = Modifier.size(16.dp),
            )
        }
        Text(
            text = badgeText,
            style = Theme[typography][bodySmall].copy(fontWeight = FontWeight.Medium),
            color = Theme[colors][textColor],
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Button(
            text = stringResource(Res.string.agenthub_sign_out),
            onClick = onSignOut,
            variant = ButtonVariant.Outline,
            size = ButtonSize.Small,
            loading = isSigningOut,
            enabled = enabled,
            leadingIcon = Lucide.LogOut,
        )
    }
}

@Composable
private fun ConfigStatusBox(
    status: Status,
    text: String,
) {
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    Box(
        Modifier
            .fillMaxWidth()
            .border(1.dp, Theme[colors][strokeStrong], shape)
            .background(Theme[colors][surface2], shape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        StatusDot(status = status, text = text)
    }
}
