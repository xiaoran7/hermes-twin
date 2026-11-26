package dev.hermeskotlin.ui.agenthub

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import dev.hermeskotlin.core.agenthub.AgentHubAuthExpiredReason
import dev.hermeskotlin.core.agenthub.AgentHubConfig
import dev.hermeskotlin.core.agenthub.AgentHubConnectionTestResult
import dev.hermeskotlin.core.agenthub.AgentHubRepository
import dev.hermeskotlin.core.agenthub.validateAgentHubEndpoint
import dev.hermeskotlin.ui.inbox.Words
import dev.hermeskotlin.ui.inbox.words
import dev.hermeskotlin.ui.resources.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Encapsulates AgentHub gateway configuration sheet draft fields, validation, and authentication
 * operations (Account Cookie sign-in, Bearer Token test/save, sign-out, and disconnect) so
 * [AgentHubViewModel] remains focused on workstation & remote session orchestration.
 */
internal class AgentHubConfigActions(
    private val repository: AgentHubRepository,
    private val state: MutableStateFlow<AgentHubUiState>,
    private val scope: CoroutineScope,
    private val onStopPolling: () -> Unit,
    private val onCancelManualRefreshes: () -> Unit,
    private val onCloseSession: () -> Unit,
    private val onRefreshAndStartPolling: () -> Unit,
) {
    val gatewayUrlField = TextFieldState()
    val emailField = TextFieldState()
    val passwordField = TextFieldState()
    val bearerTokenField = TextFieldState()
    val cfClientIdField = TextFieldState()
    val cfClientSecretField = TextFieldState()

    private var syncedConfigFieldsOnce = false

    fun onConfigObserved(cfg: AgentHubConfig) {
        if (!syncedConfigFieldsOnce && (cfg.isConfigured || repository.isConfigLoaded.value)) {
            // Never overwrite fields the user is actively editing in the config sheet.
            if (!state.value.showConfigSheet && !hasConfigDraftInput()) {
                populateConfigFields(cfg)
            }
            syncedConfigFieldsOnce = true
        }
    }

    fun openConfigSheet() {
        syncedConfigFieldsOnce = true
        val currentState = state.value
        val currentConfig = currentState.config
        populateConfigFields(currentConfig)
        val initialMode = when {
            currentState.authExpiredReason == AgentHubAuthExpiredReason.BearerTokenRejected ->
                AgentHubAuthMode.BearerToken
            currentState.authExpiredReason == AgentHubAuthExpiredReason.CookieSessionExpired ->
                AgentHubAuthMode.Account
            currentConfig.bearerToken.isNotBlank() && !currentConfig.hasSessionCookie ->
                AgentHubAuthMode.BearerToken
            else -> AgentHubAuthMode.Account
        }
        state.update {
            it.copy(
                showConfigSheet = true,
                authMode = initialMode,
                configUrlError = null,
                loginError = null,
                connectionTestResult = null,
                connectionTestError = null,
            )
        }
    }

    fun closeConfigSheet() {
        passwordField.clearText()
        state.update {
            it.copy(
                showConfigSheet = false,
                configUrlError = null,
                loginError = null,
            )
        }
    }

    fun selectAuthMode(mode: AgentHubAuthMode) {
        if (state.value.isConfigBusy) return
        state.update {
            it.copy(
                authMode = mode,
                configUrlError = null,
                loginError = null,
                connectionTestResult = null,
                connectionTestError = null,
            )
        }
    }

    fun loginWithPassword(
        baseUrl: String = gatewayUrlField.text.toString(),
        email: String = emailField.text.toString(),
        password: String = passwordField.text.toString(),
        cfClientId: String = cfClientIdField.text.toString(),
        cfClientSecret: String = cfClientSecretField.text.toString(),
    ) {
        if (state.value.isConfigBusy) return
        val trimmedUrl = baseUrl.trim()
        val trimmedEmail = email.trim()
        val urlError = validateAgentHubGatewayUrl(trimmedUrl)
        if (urlError != null) {
            state.update { it.copy(configUrlError = urlError, loginError = null) }
            return
        }
        if (trimmedEmail.isEmpty()) {
            state.update { it.copy(configUrlError = null, loginError = words(Res.string.agenthub_err_email_required)) }
            return
        }
        if (password.isEmpty()) {
            state.update { it.copy(configUrlError = null, loginError = words(Res.string.agenthub_err_password_required)) }
            return
        }
        val previousConfig = state.value.config
        onCancelManualRefreshes()
        state.update {
            it.copy(
                isSigningIn = true,
                configUrlError = null,
                loginError = null,
            )
        }
        scope.launch {
            val result = repository.loginWithPassword(
                baseUrl = trimmedUrl,
                email = trimmedEmail,
                password = password,
                cfClientId = cfClientId,
                cfClientSecret = cfClientSecret,
            )
            result.fold(
                onSuccess = { login ->
                    val savedConfig = repository.config.value
                    val identitySwitched = !sameGatewayUrl(previousConfig.baseUrl, savedConfig.baseUrl) ||
                        !previousConfig.accountEmail.equals(savedConfig.accountEmail, ignoreCase = true) ||
                        previousConfig.bearerToken.isNotBlank()
                    if (identitySwitched) {
                        onCloseSession()
                    }
                    passwordField.clearText()
                    gatewayUrlField.setTextAndPlaceCursorAtEnd(savedConfig.baseUrl)
                    emailField.setTextAndPlaceCursorAtEnd(login.email)
                    state.update {
                        it.copy(
                            config = savedConfig,
                            isSessionExpired = false,
                            authExpiredReason = null,
                            isSigningIn = false,
                            showConfigSheet = false,
                            configUrlError = null,
                            loginError = null,
                            errorMessage = null,
                            statusBanner = words(Res.string.agenthub_banner_signed_in, login.email),
                        )
                    }
                    onRefreshAndStartPolling()
                },
                onFailure = { err ->
                    val errWords = mapAgentHubLoginError(err)
                    val isUrlErr = isGatewayUrlError(err)
                    state.update {
                        it.copy(
                            isSigningIn = false,
                            configUrlError = if (isUrlErr) errWords else null,
                            loginError = if (isUrlErr) null else errWords,
                        )
                    }
                },
            )
        }
    }

    fun signOut() {
        if (state.value.isConfigBusy) return
        onStopPolling()
        state.update { it.copy(isSigningOut = true, loginError = null) }
        scope.launch {
            onCloseSession()
            repository.signOut()
            passwordField.clearText()
            populateConfigFields(repository.config.value)
            state.update {
                it.copy(
                    config = repository.config.value,
                    isSessionExpired = false,
                    authExpiredReason = null,
                    isSigningOut = false,
                    showConfigSheet = false,
                    configUrlError = null,
                    loginError = null,
                    connectionTestResult = null,
                    connectionTestError = null,
                    errorMessage = null,
                    statusBanner = words(Res.string.agenthub_banner_signed_out),
                )
            }
        }
    }

    fun testConfigConnection() {
        if (state.value.isConfigBusy) return
        val candidate = buildDraftConfig()
        val urlError = validateAgentHubGatewayUrl(candidate.baseUrl)
        if (urlError != null) {
            state.update {
                it.copy(
                    configUrlError = urlError,
                    connectionTestResult = null,
                    connectionTestError = null,
                )
            }
            return
        }
        if (candidate.bearerToken.isBlank()) {
            state.update {
                it.copy(
                    configUrlError = null,
                    connectionTestResult = AgentHubConnectionTestResult(ok = false),
                    connectionTestError = words(Res.string.agenthub_err_token_required),
                )
            }
            return
        }
        state.update {
            it.copy(
                isTestingConnection = true,
                configUrlError = null,
                connectionTestResult = null,
                connectionTestError = null,
            )
        }
        scope.launch {
            val result = repository.testConnection(candidate)
            state.update { current ->
                result.fold(
                    onSuccess = { ok ->
                        current.copy(
                            isTestingConnection = false,
                            connectionTestResult = ok,
                            connectionTestError = if (ok.ok) {
                                null
                            } else {
                                ok.message.takeIf { msg -> msg.isNotBlank() }?.let { msg -> Words.Raw(msg) }
                                    ?: words(Res.string.agenthub_err_connection_test_failed)
                            },
                        )
                    },
                    onFailure = { err ->
                        val errWords = err.toAgentHubWords(Res.string.agenthub_err_connection_test_failed)
                        val isUrlErr = isGatewayUrlError(err)
                        current.copy(
                            isTestingConnection = false,
                            configUrlError = if (isUrlErr) errWords else null,
                            connectionTestResult = if (isUrlErr) null else AgentHubConnectionTestResult(ok = false),
                            connectionTestError = if (isUrlErr) null else errWords,
                        )
                    },
                )
            }
        }
    }

    fun saveConfigAndConnect() {
        if (state.value.isConfigBusy) return
        val candidate = buildDraftConfig()
        val urlError = validateAgentHubGatewayUrl(candidate.baseUrl)
        if (urlError != null) {
            state.update {
                it.copy(
                    configUrlError = urlError,
                    connectionTestResult = null,
                    connectionTestError = null,
                )
            }
            return
        }
        if (candidate.bearerToken.isBlank()) {
            state.update {
                it.copy(
                    configUrlError = null,
                    connectionTestResult = AgentHubConnectionTestResult(ok = false),
                    connectionTestError = words(Res.string.agenthub_err_token_required),
                )
            }
            return
        }
        val previousConfig = state.value.config
        onCancelManualRefreshes()
        state.update {
            it.copy(
                isSavingConfig = true,
                configUrlError = null,
                connectionTestResult = null,
                connectionTestError = null,
            )
        }
        scope.launch {
            val saved = repository.saveConfig(candidate)
            val identitySwitched = !sameGatewayUrl(previousConfig.baseUrl, saved.baseUrl) ||
                previousConfig.hasSessionCookie ||
                previousConfig.bearerToken != saved.bearerToken
            if (identitySwitched) {
                onCloseSession()
            }
            passwordField.clearText()
            gatewayUrlField.setTextAndPlaceCursorAtEnd(saved.baseUrl)
            state.update {
                it.copy(
                    config = saved,
                    isSessionExpired = false,
                    authExpiredReason = null,
                    isSavingConfig = false,
                    showConfigSheet = false,
                    errorMessage = null,
                    statusBanner = words(Res.string.agenthub_banner_gateway_saved),
                )
            }
            onRefreshAndStartPolling()
        }
    }

    fun clearConfig() {
        if (state.value.isConfigBusy) return
        onStopPolling()
        state.update { it.copy(isDisconnecting = true, loginError = null) }
        scope.launch {
            onCloseSession()
            repository.clearConfig()
            passwordField.clearText()
            populateConfigFields(AgentHubConfig())
            state.update {
                it.copy(
                    config = AgentHubConfig(),
                    isSessionExpired = false,
                    authExpiredReason = null,
                    isDisconnecting = false,
                    showConfigSheet = false,
                    configUrlError = null,
                    loginError = null,
                    connectionTestResult = null,
                    connectionTestError = null,
                    errorMessage = null,
                    statusBanner = words(Res.string.agenthub_banner_disconnected),
                )
            }
        }
    }

    fun clearSensitiveFields() {
        passwordField.clearText()
    }

    private fun hasConfigDraftInput(): Boolean =
        gatewayUrlField.text.isNotEmpty() ||
            emailField.text.isNotEmpty() ||
            passwordField.text.isNotEmpty() ||
            bearerTokenField.text.isNotEmpty() ||
            cfClientIdField.text.isNotEmpty() ||
            cfClientSecretField.text.isNotEmpty()

    private fun populateConfigFields(cfg: AgentHubConfig) {
        gatewayUrlField.setTextAndPlaceCursorAtEnd(cfg.baseUrl)
        emailField.setTextAndPlaceCursorAtEnd(cfg.accountEmail)
        passwordField.clearText()
        bearerTokenField.setTextAndPlaceCursorAtEnd(cfg.bearerToken)
        cfClientIdField.setTextAndPlaceCursorAtEnd(cfg.cfClientId)
        cfClientSecretField.setTextAndPlaceCursorAtEnd(cfg.cfClientSecret)
    }

    private fun buildDraftConfig(): AgentHubConfig = AgentHubConfig(
        baseUrl = gatewayUrlField.text.toString(),
        bearerToken = bearerTokenField.text.toString(),
        cfClientId = cfClientIdField.text.toString(),
        cfClientSecret = cfClientSecretField.text.toString(),
        pollIntervalSeconds = state.value.config.pollIntervalSeconds,
        sessionCookie = "",
        accountEmail = "",
    ).sanitized()

    private fun sameGatewayUrl(a: String, b: String): Boolean {
        val normA = runCatching { validateAgentHubEndpoint(a).baseUrl }.getOrElse { a.trim().trimEnd('/') }
        val normB = runCatching { validateAgentHubEndpoint(b).baseUrl }.getOrElse { b.trim().trimEnd('/') }
        return normA.equals(normB, ignoreCase = true)
    }
}
