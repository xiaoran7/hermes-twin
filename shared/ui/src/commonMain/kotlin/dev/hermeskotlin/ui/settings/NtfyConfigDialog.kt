package dev.hermeskotlin.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.composeunstyled.Text
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.push.NtfyClient
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonSize
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.Dialog
import dev.hermeskotlin.designsystem.components.TextField
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.stringResource

/**
 * Configures an optional self-hosted HTTPS ntfy server URL and subscriber Bearer/Basic token
 * for private `deny-all` ntfy deployments (`deploy/ntfy-compose.yml`).
 */
@Composable
internal fun NtfyConfigDialog(
    visible: Boolean,
    currentServer: String,
    currentToken: String,
    onDismiss: () -> Unit,
    onSave: (server: String, token: String) -> Unit,
) {
    val serverState = rememberTextFieldState(initialText = currentServer)
    val tokenState = rememberTextFieldState(initialText = currentToken)
    LaunchedEffect(visible) {
        if (visible) {
            serverState.setTextAndPlaceCursorAtEnd(currentServer)
            tokenState.setTextAndPlaceCursorAtEnd(currentToken)
        }
    }
    val rawServer = serverState.text.toString().trim()
    val isServerValid = rawServer.isEmpty() || NtfyClient.validServer(rawServer)
    val hintText = stringResource(Res.string.settings_ntfy_hint)

    Dialog(
        visible = visible,
        onDismissRequest = onDismiss,
        title = stringResource(Res.string.settings_ntfy_title),
        actions = {
            Button(
                stringResource(Res.string.common_cancel),
                onClick = onDismiss,
                variant = ButtonVariant.Ghost,
                size = ButtonSize.Small,
            )
            Button(
                stringResource(Res.string.settings_ntfy_save),
                enabled = isServerValid,
                onClick = {
                    val draftServer = serverState.text.toString().trim()
                    if (draftServer.isNotEmpty() && !NtfyClient.validServer(draftServer)) {
                        return@Button
                    }
                    val normalized = NtfyClient.normalizeServer(draftServer)
                    val isPublicDefault = normalized == null || NtfyClient.isDefaultPublicServer(normalized)
                    val cleanServer = if (isPublicDefault) "" else normalized
                    val cleanToken = if (isPublicDefault) "" else tokenState.text.toString().trim()
                    onSave(cleanServer, cleanToken)
                },
                size = ButtonSize.Small,
            )
        },
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                hintText,
                style = Theme[typography][caption],
                color = Theme[colors][textTertiary],
            )
            TextField(
                state = serverState,
                placeholder = "https://ntfy.example.com",
                error = if (!isServerValid) hintText else null,
                modifier = Modifier.fillMaxWidth(),
            )
            TextField(
                state = tokenState,
                placeholder = stringResource(Res.string.settings_ntfy_token_placeholder),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
