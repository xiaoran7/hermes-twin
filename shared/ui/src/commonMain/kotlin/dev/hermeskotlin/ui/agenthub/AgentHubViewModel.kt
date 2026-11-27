package dev.hermeskotlin.ui.agenthub

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.hermeskotlin.core.agenthub.AgentHubProviderFilter
import dev.hermeskotlin.core.agenthub.AgentHubRepository
import dev.hermeskotlin.core.agenthub.AgentHubSession
import dev.hermeskotlin.core.agenthub.AgentHubTranscriptState
import dev.hermeskotlin.ui.inbox.Words
import dev.hermeskotlin.ui.inbox.words
import dev.hermeskotlin.ui.resources.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * ViewModel driving the AgentHub Workstations screen and live remote session conversation view.
 * Relies on [AgentHubRepository] for single-flight snapshot polling (25s default) and incremental
 * transcript folding, and delegates gateway config/auth sheet actions to [AgentHubConfigActions].
 */
class AgentHubViewModel(
    private val repository: AgentHubRepository,
) : ViewModel() {

    val promptField = TextFieldState()

    private val _state = MutableStateFlow(AgentHubUiState())
    val state: StateFlow<AgentHubUiState> = _state.asStateFlow()

    private var isScreenActive = false
    private var snapshotPollJob: Job? = null
    private var sessionPollJob: Job? = null
    private var manualRefreshJob: Job? = null
    private var manualSessionRefreshJob: Job? = null
    private var sessionDetailJob: Job? = null
    private var transcriptCollectJob: Job? = null
    private var lastReportedSnapshotError: Words? = null

    private val configActions = AgentHubConfigActions(
        repository = repository,
        state = _state,
        scope = viewModelScope,
        onStopPolling = ::pausePollingJobs,
        onCancelManualRefreshes = ::cancelManualRefreshes,
        onCloseSession = ::closeSession,
        onRefreshAndStartPolling = {
            if (isScreenActive) {
                refreshNow()
                startPolling()
            }
        },
    )

    val gatewayUrlField: TextFieldState get() = configActions.gatewayUrlField
    val emailField: TextFieldState get() = configActions.emailField
    val passwordField: TextFieldState get() = configActions.passwordField
    val bearerTokenField: TextFieldState get() = configActions.bearerTokenField
    val cfClientIdField: TextFieldState get() = configActions.cfClientIdField
    val cfClientSecretField: TextFieldState get() = configActions.cfClientSecretField

    init {
        observeRepository()
    }

    private fun observeRepository() {
        viewModelScope.launch {
            repository.isConfigLoaded.collect { loaded ->
                _state.update { it.copy(isConfigLoaded = loaded) }
            }
        }
        viewModelScope.launch {
            repository.config.collect { cfg ->
                _state.update { it.copy(config = cfg) }
                configActions.onConfigObserved(cfg)
            }
        }
        viewModelScope.launch {
            repository.isSessionExpired.collect { expired ->
                if (expired) {
                    pausePollingJobs()
                    sessionDetailJob?.cancel()
                    sessionDetailJob = null
                    lastReportedSnapshotError = null
                    _state.update {
                        it.copy(
                            isSessionExpired = true,
                            authExpiredReason = repository.authExpiredReason.value,
                            isLoadingTranscript = false,
                            errorMessage = null,
                        )
                    }
                } else {
                    _state.update {
                        it.copy(
                            isSessionExpired = false,
                            authExpiredReason = null,
                        )
                    }
                }
            }
        }
        viewModelScope.launch {
            repository.authExpiredReason.collect { reason ->
                _state.update { it.copy(authExpiredReason = reason) }
            }
        }
        viewModelScope.launch {
            repository.snapshot.collect { snap ->
                _state.update { current ->
                    val refreshedDetail = current.selectedSessionKey?.let { key ->
                        snap.sessions.firstOrNull { it.key == key }
                    } ?: current.selectedSessionDetail
                    current.copy(
                        snapshot = snap,
                        selectedSessionDetail = refreshedDetail,
                    )
                }
            }
        }
        viewModelScope.launch {
            repository.isRefreshingSnapshot.collect { busy ->
                _state.update { it.copy(isRefreshing = busy) }
            }
        }
        viewModelScope.launch {
            repository.lastSnapshotError.collect { err ->
                if (err != null && !repository.isSessionExpired.value) {
                    val wrapped = Words.Raw(err)
                    lastReportedSnapshotError = wrapped
                    _state.update { it.copy(errorMessage = wrapped) }
                } else if (lastReportedSnapshotError != null) {
                    val stale = lastReportedSnapshotError
                    lastReportedSnapshotError = null
                    _state.update { current ->
                        if (current.errorMessage == stale) current.copy(errorMessage = null) else current
                    }
                }
            }
        }
    }

    /** Marks the Workstations screen active (foreground) and starts single-flight polling. */
    fun onScreenStarted() {
        isScreenActive = true
        startPolling()
    }

    /** Starts single-flight 25s session polling while the Workstations screen is started/foreground. */
    fun startPolling() {
        if (!isScreenActive || _state.value.isSessionExpired || repository.isSessionExpired.value) return
        if (snapshotPollJob?.isActive != true) {
            snapshotPollJob = repository.startSnapshotPolling(viewModelScope)
        }
        val active = _state.value.selectedSession
        if (active != null && sessionPollJob?.isActive != true) {
            startSessionPolling(active.runnerId, active.hubSessionId)
        }
    }

    /** Marks the screen stopped and pauses background polling and in-flight manual refreshes. */
    fun stopPolling() {
        isScreenActive = false
        pausePollingJobs()
    }

    private fun pausePollingJobs() {
        snapshotPollJob?.cancel()
        snapshotPollJob = null
        sessionPollJob?.cancel()
        sessionPollJob = null
        cancelManualRefreshes()
    }

    private fun cancelManualRefreshes() {
        manualRefreshJob?.cancel()
        manualRefreshJob = null
        manualSessionRefreshJob?.cancel()
        manualSessionRefreshJob = null
    }

    fun refreshNow() {
        if (_state.value.isSessionExpired) {
            openConfigSheetForReauth()
            return
        }
        if (!_state.value.isConfigured) {
            openConfigSheet()
            return
        }
        manualRefreshJob?.cancel()
        manualRefreshJob = viewModelScope.launch {
            val result = repository.refreshSnapshot()
            result.fold(
                onSuccess = {
                    _state.update { it.copy(errorMessage = null) }
                },
                onFailure = { err ->
                    if (!repository.isSessionExpired.value) {
                        _state.update {
                            it.copy(errorMessage = err.toAgentHubWords(Res.string.agenthub_err_refresh_failed))
                        }
                    }
                },
            )
        }
    }

    fun selectProvider(filter: AgentHubProviderFilter) {
        _state.update { it.copy(selectedProvider = filter) }
    }

    fun toggleRunnerFilter(runnerId: String) {
        _state.update { current ->
            current.copy(selectedRunnerId = if (current.selectedRunnerId == runnerId) null else runnerId)
        }
    }

    fun openSession(session: AgentHubSession) {
        sessionPollJob?.cancel()
        manualSessionRefreshJob?.cancel()
        manualSessionRefreshJob = null
        sessionDetailJob?.cancel()
        transcriptCollectJob?.cancel()
        promptField.clearText()
        val targetKey = session.key
        _state.update {
            it.copy(
                selectedSessionKey = targetKey,
                selectedSessionDetail = session,
                transcript = AgentHubTranscriptState(),
                isLoadingTranscript = isScreenActive && !it.isSessionExpired && !repository.isSessionExpired.value,
                isSendingPrompt = false,
                isInterrupting = false,
                busyInterventionIds = emptySet(),
                errorMessage = null,
                statusBanner = null,
            )
        }
        transcriptCollectJob = viewModelScope.launch {
            repository.setActiveSession(session.runnerId, session.hubSessionId)
            val flow = repository.observeTranscript(session.runnerId, session.hubSessionId, seedSession = session)
            flow.collect { folded ->
                _state.update { current ->
                    if (current.selectedSessionKey == targetKey) {
                        current.copy(transcript = folded)
                    } else {
                        current
                    }
                }
            }
        }
        sessionDetailJob = viewModelScope.launch {
            repository.fetchSessionDetail(session.runnerId, session.hubSessionId)
                .onSuccess { detail ->
                    _state.update { current ->
                        if (current.selectedSessionKey == detail.key) {
                            current.copy(selectedSessionDetail = detail)
                        } else {
                            current
                        }
                    }
                }
        }
        startSessionPolling(session.runnerId, session.hubSessionId)
    }

    fun closeSession() {
        sessionPollJob?.cancel()
        sessionPollJob = null
        manualSessionRefreshJob?.cancel()
        manualSessionRefreshJob = null
        sessionDetailJob?.cancel()
        sessionDetailJob = null
        transcriptCollectJob?.cancel()
        transcriptCollectJob = null
        promptField.clearText()
        viewModelScope.launch {
            repository.setActiveSession(null, null)
        }
        _state.update {
            it.copy(
                selectedSessionKey = null,
                selectedSessionDetail = null,
                transcript = AgentHubTranscriptState(),
                isLoadingTranscript = false,
                isSendingPrompt = false,
                isInterrupting = false,
                busyInterventionIds = emptySet(),
            )
        }
    }

    fun refreshSelectedSession() {
        if (_state.value.isSessionExpired) {
            openConfigSheetForReauth()
            return
        }
        val session = _state.value.selectedSession ?: return
        val targetKey = session.key
        _state.update { it.copy(isLoadingTranscript = true) }
        manualSessionRefreshJob?.cancel()
        manualSessionRefreshJob = viewModelScope.launch {
            repository.fetchSessionDetail(session.runnerId, session.hubSessionId)
            val result = repository.pollSessionEvents(session.runnerId, session.hubSessionId)
            _state.update { current ->
                if (current.selectedSessionKey != targetKey) return@update current
                result.fold(
                    onSuccess = {
                        current.copy(isLoadingTranscript = false, errorMessage = null)
                    },
                    onFailure = { err ->
                        current.copy(
                            isLoadingTranscript = false,
                            errorMessage = if (repository.isSessionExpired.value) {
                                null
                            } else {
                                err.message?.takeIf { msg -> msg.isNotBlank() }?.let { msg -> Words.Raw(msg) }
                                    ?: current.errorMessage
                            },
                        )
                    },
                )
            }
        }
    }

    fun openConfigSheet() = configActions.openConfigSheet()

    fun openConfigSheetForReauth() = configActions.openConfigSheet()

    fun closeConfigSheet() = configActions.closeConfigSheet()

    fun selectAuthMode(mode: AgentHubAuthMode) = configActions.selectAuthMode(mode)

    fun loginWithPassword() = configActions.loginWithPassword()

    fun loginWithPassword(
        baseUrl: String,
        email: String,
        password: String,
        cfClientId: String = "",
        cfClientSecret: String = "",
    ) = configActions.loginWithPassword(baseUrl, email, password, cfClientId, cfClientSecret)

    fun signOut() = configActions.signOut()

    fun testConfigConnection() = configActions.testConfigConnection()

    fun saveConfigAndConnect() = configActions.saveConfigAndConnect()

    fun clearConfig() = configActions.clearConfig()

    fun sendPrompt() {
        val session = _state.value.selectedSession ?: return
        val promptText = promptField.text.toString().trim()
        if (promptText.isEmpty() || _state.value.isSendingPrompt) return
        val targetKey = session.key
        val cmdId = repository.newClientCmdId()

        _state.update { it.copy(isSendingPrompt = true, errorMessage = null) }
        viewModelScope.launch {
            val result = repository.sendPrompt(
                runnerId = session.runnerId,
                hubId = session.hubSessionId,
                text = promptText,
                hostGeneration = session.hostGeneration,
                clientCmdId = cmdId,
            )
            result.fold(
                onSuccess = {
                    if (_state.value.selectedSessionKey == targetKey) {
                        promptField.clearText()
                        _state.update { current ->
                            if (current.selectedSessionKey != targetKey) return@update current
                            current.copy(isSendingPrompt = false, statusBanner = words(Res.string.agenthub_banner_prompt_sent))
                        }
                    }
                },
                onFailure = { err ->
                    _state.update { current ->
                        if (current.selectedSessionKey != targetKey) return@update current
                        current.copy(
                            isSendingPrompt = false,
                            errorMessage = if (repository.isSessionExpired.value) null
                            else err.toAgentHubWords(Res.string.agenthub_err_send_prompt_failed),
                        )
                    }
                },
            )
        }
    }

    fun respondApproval(requestId: String, decision: String) {
        val session = _state.value.selectedSession ?: return
        val cleanRequestId = requestId.trim()
        if (cleanRequestId.isEmpty() || cleanRequestId in _state.value.busyInterventionIds) return
        val targetKey = session.key
        val cmdId = repository.newClientCmdId()

        _state.update {
            it.copy(
                busyInterventionIds = it.busyInterventionIds + cleanRequestId,
                errorMessage = null,
            )
        }
        viewModelScope.launch {
            val result = repository.respondApproval(
                runnerId = session.runnerId,
                hubId = session.hubSessionId,
                requestId = cleanRequestId,
                decision = decision,
                hostGeneration = session.hostGeneration,
                clientCmdId = cmdId,
            )
            _state.update { current ->
                if (current.selectedSessionKey != targetKey) return@update current
                result.fold(
                    onSuccess = {
                        current.copy(
                            busyInterventionIds = current.busyInterventionIds - cleanRequestId,
                            statusBanner = if (decision.equals("approve", ignoreCase = true)) {
                                words(Res.string.agenthub_banner_approval_sent)
                            } else {
                                words(Res.string.agenthub_banner_request_denied)
                            },
                        )
                    },
                    onFailure = { err ->
                        current.copy(
                            busyInterventionIds = current.busyInterventionIds - cleanRequestId,
                            errorMessage = if (repository.isSessionExpired.value) null
                            else err.toAgentHubWords(Res.string.agenthub_err_decision_failed),
                        )
                    },
                )
            }
        }
    }

    fun answerQuestion(requestId: String, answer: String) {
        val session = _state.value.selectedSession ?: return
        val cleanRequestId = requestId.trim()
        val cleanAnswer = answer.trim()
        if (cleanRequestId.isEmpty() || cleanAnswer.isEmpty() || cleanRequestId in _state.value.busyInterventionIds) return
        val targetKey = session.key
        val cmdId = repository.newClientCmdId()

        _state.update {
            it.copy(
                busyInterventionIds = it.busyInterventionIds + cleanRequestId,
                errorMessage = null,
            )
        }
        viewModelScope.launch {
            val result = repository.answerQuestion(
                runnerId = session.runnerId,
                hubId = session.hubSessionId,
                requestId = cleanRequestId,
                answer = cleanAnswer,
                hostGeneration = session.hostGeneration,
                clientCmdId = cmdId,
            )
            _state.update { current ->
                if (current.selectedSessionKey != targetKey) return@update current
                result.fold(
                    onSuccess = {
                        current.copy(
                            busyInterventionIds = current.busyInterventionIds - cleanRequestId,
                            statusBanner = words(Res.string.agenthub_banner_answer_sent),
                        )
                    },
                    onFailure = { err ->
                        current.copy(
                            busyInterventionIds = current.busyInterventionIds - cleanRequestId,
                            errorMessage = if (repository.isSessionExpired.value) null
                            else err.toAgentHubWords(Res.string.agenthub_err_answer_failed),
                        )
                    },
                )
            }
        }
    }

    fun interruptActiveTurn() {
        val session = _state.value.selectedSession ?: return
        if (_state.value.isInterrupting) return
        val targetKey = session.key
        val cmdId = repository.newClientCmdId()

        _state.update { it.copy(isInterrupting = true, errorMessage = null) }
        viewModelScope.launch {
            val result = repository.interruptTurn(
                runnerId = session.runnerId,
                hubId = session.hubSessionId,
                hostGeneration = session.hostGeneration,
                clientCmdId = cmdId,
            )
            _state.update { current ->
                if (current.selectedSessionKey != targetKey) return@update current
                result.fold(
                    onSuccess = {
                        current.copy(
                            isInterrupting = false,
                            statusBanner = words(Res.string.agenthub_banner_interrupt_sent),
                        )
                    },
                    onFailure = { err ->
                        current.copy(
                            isInterrupting = false,
                            errorMessage = if (repository.isSessionExpired.value) null
                            else err.toAgentHubWords(Res.string.agenthub_err_interrupt_failed),
                        )
                    },
                )
            }
        }
    }

    fun dismissError() {
        _state.update { it.copy(errorMessage = null) }
    }

    fun dismissStatusBanner() {
        _state.update { it.copy(statusBanner = null) }
    }

    override fun onCleared() {
        configActions.clearSensitiveFields()
        stopPolling()
        sessionDetailJob?.cancel()
        transcriptCollectJob?.cancel()
        super.onCleared()
    }

    private fun startSessionPolling(runnerId: String, hubId: String) {
        sessionPollJob?.cancel()
        if (!isScreenActive || _state.value.isSessionExpired || repository.isSessionExpired.value) return
        val targetKey = "$runnerId/$hubId"
        sessionPollJob = viewModelScope.launch {
            while (currentCoroutineContext().isActive) {
                if (repository.isSessionExpired.value) break
                val result = repository.pollSessionEvents(runnerId, hubId)
                val expiredNow = repository.isSessionExpired.value
                _state.update { current ->
                    if (current.selectedSessionKey != targetKey) return@update current
                    result.fold(
                        onSuccess = {
                            current.copy(isLoadingTranscript = false, errorMessage = null)
                        },
                        onFailure = { err ->
                            current.copy(
                                isLoadingTranscript = false,
                                errorMessage = if (expiredNow) {
                                    null
                                } else {
                                    err.message?.takeIf { msg -> msg.isNotBlank() }?.let { msg -> Words.Raw(msg) }
                                        ?: current.errorMessage
                                },
                            )
                        },
                    )
                }
                if (expiredNow) break
                delay(SESSION_EVENT_POLL_INTERVAL_MS)
            }
        }
    }

    companion object {
        private const val SESSION_EVENT_POLL_INTERVAL_MS = 3_000L
    }
}
