package dev.hermeskotlin.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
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
                onClick = {
                    val rawServer = serverState.text.toString().trim()
                    val cleanServer = if (rawServer.isEmpty()) "" else NtfyClient.resolveServer(rawServer)
                    onSave(cleanServer, tokenState.text.toString().trim())
                },
                size = ButtonSize.Small,
            )
        },
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                stringResource(Res.string.settings_ntfy_hint),
                style = Theme[typography][caption],
                color = Theme[colors][textTertiary],
            )
            TextField(
                state = serverState,
                placeholder = "https://ntfy.example.com",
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
