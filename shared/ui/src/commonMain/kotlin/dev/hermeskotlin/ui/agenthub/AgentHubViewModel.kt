package dev.hermeskotlin.ui.agenthub

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.hermeskotlin.core.agenthub.AgentHubConfig
import dev.hermeskotlin.core.agenthub.AgentHubConnectionTestResult
import dev.hermeskotlin.core.agenthub.AgentHubException
import dev.hermeskotlin.core.agenthub.AgentHubProviderFilter
import dev.hermeskotlin.core.agenthub.AgentHubRepository
import dev.hermeskotlin.core.agenthub.AgentHubSession
import dev.hermeskotlin.core.agenthub.AgentHubSnapshot
import dev.hermeskotlin.core.agenthub.AgentHubTranscriptState
import dev.hermeskotlin.core.agenthub.validateAgentHubEndpoint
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

/** Immutable UI state for the AgentHub workstations overview and live session detail view. */
data class AgentHubUiState(
    val config: AgentHubConfig = AgentHubConfig(),
    val isConfigLoaded: Boolean = false,
    val snapshot: AgentHubSnapshot = AgentHubSnapshot(),
    val selectedProvider: AgentHubProviderFilter = AgentHubProviderFilter.All,
    val selectedRunnerId: String? = null,
    val selectedSessionKey: String? = null,
    val selectedSessionDetail: AgentHubSession? = null,
    val transcript: AgentHubTranscriptState = AgentHubTranscriptState(),
    val isRefreshing: Boolean = false,
    val isLoadingTranscript: Boolean = false,
    val isSendingPrompt: Boolean = false,
    val isInterrupting: Boolean = false,
    val busyInterventionIds: Set<String> = emptySet(),
    val showConfigSheet: Boolean = false,
    val isTestingConnection: Boolean = false,
    val isSavingConfig: Boolean = false,
    val configUrlError: Words? = null,
    val connectionTestResult: AgentHubConnectionTestResult? = null,
    val connectionTestError: Words? = null,
    val errorMessage: Words? = null,
    val statusBanner: Words? = null,
) {
    val isConfigured: Boolean get() = config.isConfigured

    val onlineRunnerCount: Int get() = snapshot.runners.count { it.online }

    val selectedSession: AgentHubSession?
        get() {
            val key = selectedSessionKey ?: return null
            return selectedSessionDetail?.takeIf { it.key == key }
                ?: snapshot.sessions.firstOrNull { it.key == key }
        }

    val pendingApprovalCount: Int
        get() = snapshot.sessions.count { it.hasPendingApproval }

    val filteredSessions: List<AgentHubSession>
        get() = snapshot.sessions
            .asSequence()
            .filter { session ->
                selectedRunnerId == null || session.runnerId == selectedRunnerId
            }
            .filter { session ->
                selectedProvider.matches(session.provider)
            }
            .sortedWith(
                compareByDescending<AgentHubSession> { it.hasPendingApproval }
                    .thenByDescending { it.isRunning }
                    .thenByDescending { it.updatedAt.orEmpty() },
            )
            .toList()

    val providerCounts: Map<AgentHubProviderFilter, Int>
        get() {
            val scoped = if (selectedRunnerId == null) {
                snapshot.sessions
            } else {
                snapshot.sessions.filter { it.runnerId == selectedRunnerId }
            }
            return AgentHubProviderFilter.entries.associateWith { filter ->
                scoped.count { filter.matches(it.provider) }
            }
        }
}

/**
 * ViewModel driving the AgentHub Workstations screen and live remote session conversation view.
 * Relies on [AgentHubRepository] for single-flight snapshot polling (25s default) and incremental
 * transcript folding.
 */
class AgentHubViewModel(
    private val repository: AgentHubRepository,
) : ViewModel() {

    val gatewayUrlField = TextFieldState()
    val bearerTokenField = TextFieldState()
    val cfClientIdField = TextFieldState()
    val cfClientSecretField = TextFieldState()
    val promptField = TextFieldState()

    private val _state = MutableStateFlow(AgentHubUiState())
    val state: StateFlow<AgentHubUiState> = _state.asStateFlow()

    private var snapshotPollJob: Job? = null
    private var sessionPollJob: Job? = null
    private var sessionDetailJob: Job? = null
    private var transcriptCollectJob: Job? = null
    private var syncedConfigFieldsOnce = false
    private var lastReportedSnapshotError: Words? = null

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
                if (!syncedConfigFieldsOnce && (cfg.isConfigured || repository.isConfigLoaded.value)) {
                    // Never overwrite fields the user is actively editing in the config sheet.
                    if (!_state.value.showConfigSheet && !hasConfigDraftInput()) {
                        populateConfigFields(cfg)
                    }
                    syncedConfigFieldsOnce = true
                }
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
                if (err != null) {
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

    /** Starts single-flight 25s session polling while the Workstations screen is started/foreground. */
    fun startPolling() {
        if (snapshotPollJob?.isActive != true) {
            snapshotPollJob = repository.startSnapshotPolling(viewModelScope)
        }
        val active = _state.value.selectedSession
        if (active != null && sessionPollJob?.isActive != true) {
            startSessionEventPolling(active.runnerId, active.hubSessionId)
        }
    }

    /** Pauses background polling when leaving the Workstations screen or backgrounding the app. */
    fun stopPolling() {
        snapshotPollJob?.cancel()
        snapshotPollJob = null
        sessionPollJob?.cancel()
        sessionPollJob = null
    }

    fun refreshNow() {
        if (!_state.value.isConfigured) {
            openConfigSheet()
            return
        }
        viewModelScope.launch {
            val result = repository.refreshSnapshot()
            result.fold(
                onSuccess = {
                    _state.update { it.copy(errorMessage = null) }
                },
                onFailure = { err ->
                    _state.update {
                        it.copy(
                            errorMessage = err.message?.takeIf { msg -> msg.isNotBlank() }?.let { msg -> Words.Raw(msg) }
                                ?: words(Res.string.agenthub_err_refresh_failed),
                        )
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
        sessionDetailJob?.cancel()
        transcriptCollectJob?.cancel()
        promptField.clearText()
        val targetKey = session.key
        _state.update {
            it.copy(
                selectedSessionKey = targetKey,
                selectedSessionDetail = session,
                transcript = AgentHubTranscriptState(),
                isLoadingTranscript = true,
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
        startSessionEventPolling(session.runnerId, session.hubSessionId)
    }

    fun closeSession() {
        sessionPollJob?.cancel()
        sessionPollJob = null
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
        val session = _state.value.selectedSession ?: return
        val targetKey = session.key
        _state.update { it.copy(isLoadingTranscript = true) }
        viewModelScope.launch {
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
                            errorMessage = err.message?.takeIf { msg -> msg.isNotBlank() }?.let { msg -> Words.Raw(msg) }
                                ?: current.errorMessage,
                        )
                    },
                )
            }
        }
    }

    fun openConfigSheet() {
        syncedConfigFieldsOnce = true
        populateConfigFields(_state.value.config)
        _state.update {
            it.copy(
                showConfigSheet = true,
                configUrlError = null,
                connectionTestResult = null,
                connectionTestError = null,
            )
        }
    }

    fun closeConfigSheet() {
        _state.update {
            it.copy(
                showConfigSheet = false,
                configUrlError = null,
            )
        }
    }

    fun testConfigConnection() {
        if (_state.value.isTestingConnection) return
        val candidate = buildDraftConfig()
        val urlValidationError = validateDraftConfig(candidate)
        if (urlValidationError != null) {
            _state.update {
                it.copy(
                    configUrlError = urlValidationError,
                    connectionTestResult = AgentHubConnectionTestResult(ok = false),
                    connectionTestError = urlValidationError,
                )
            }
            return
        }
        _state.update {
            it.copy(
                isTestingConnection = true,
                configUrlError = null,
                connectionTestResult = null,
                connectionTestError = null,
            )
        }
        viewModelScope.launch {
            val result = repository.testConnection(candidate)
            _state.update { current ->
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
                        val errWords = err.message?.takeIf { msg -> msg.isNotBlank() }?.let { msg -> Words.Raw(msg) }
                            ?: words(Res.string.agenthub_err_connection_test_failed)
                        current.copy(
                            isTestingConnection = false,
                            configUrlError = if (err is AgentHubException.InvalidUrl || err is AgentHubException.InsecureTransport) errWords else null,
                            connectionTestResult = AgentHubConnectionTestResult(ok = false),
                            connectionTestError = errWords,
                        )
                    },
                )
            }
        }
    }

    fun saveConfigAndConnect() {
        if (_state.value.isSavingConfig) return
        val candidate = buildDraftConfig()
        val urlValidationError = validateDraftConfig(candidate)
        if (urlValidationError != null) {
            _state.update { it.copy(configUrlError = urlValidationError) }
            return
        }
        _state.update { it.copy(isSavingConfig = true, configUrlError = null) }
        viewModelScope.launch {
            repository.saveConfig(candidate)
            _state.update {
                it.copy(
                    isSavingConfig = false,
                    showConfigSheet = false,
                    errorMessage = null,
                    statusBanner = words(Res.string.agenthub_banner_gateway_saved),
                )
            }
            repository.refreshSnapshot()
            startPolling()
        }
    }

    fun clearConfig() {
        viewModelScope.launch {
            stopPolling()
            closeSession()
            repository.clearConfig()
            populateConfigFields(AgentHubConfig())
            _state.update {
                it.copy(
                    showConfigSheet = false,
                    connectionTestResult = null,
                    connectionTestError = null,
                    errorMessage = null,
                    statusBanner = words(Res.string.agenthub_banner_disconnected),
                )
            }
        }
    }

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
                            errorMessage = err.message?.takeIf { msg -> msg.isNotBlank() }?.let { msg -> Words.Raw(msg) }
                                ?: words(Res.string.agenthub_err_send_prompt_failed),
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
                            errorMessage = err.message?.takeIf { msg -> msg.isNotBlank() }?.let { msg -> Words.Raw(msg) }
                                ?: words(Res.string.agenthub_err_decision_failed),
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
                            errorMessage = err.message?.takeIf { msg -> msg.isNotBlank() }?.let { msg -> Words.Raw(msg) }
                                ?: words(Res.string.agenthub_err_answer_failed),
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
                            errorMessage = err.message?.takeIf { msg -> msg.isNotBlank() }?.let { msg -> Words.Raw(msg) }
                                ?: words(Res.string.agenthub_err_interrupt_failed),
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
        stopPolling()
        sessionDetailJob?.cancel()
        transcriptCollectJob?.cancel()
        super.onCleared()
    }

    private fun startSessionEventPolling(runnerId: String, hubId: String) {
        sessionPollJob?.cancel()
        val targetKey = "$runnerId/$hubId"
        sessionPollJob = viewModelScope.launch {
            while (currentCoroutineContext().isActive) {
                val result = repository.pollSessionEvents(runnerId, hubId)
                _state.update { current ->
                    if (current.selectedSessionKey != targetKey) return@update current
                    result.fold(
                        onSuccess = {
                            current.copy(isLoadingTranscript = false, errorMessage = null)
                        },
                        onFailure = { err ->
                            current.copy(
                                isLoadingTranscript = false,
                                errorMessage = err.message?.takeIf { msg -> msg.isNotBlank() }?.let { msg -> Words.Raw(msg) }
                                    ?: current.errorMessage,
                            )
                        },
                    )
                }
                delay(SESSION_EVENT_POLL_INTERVAL_MS)
            }
        }
    }

    private fun hasConfigDraftInput(): Boolean =
        gatewayUrlField.text.isNotEmpty() ||
            bearerTokenField.text.isNotEmpty() ||
            cfClientIdField.text.isNotEmpty() ||
            cfClientSecretField.text.isNotEmpty()

    private fun populateConfigFields(cfg: AgentHubConfig) {
        gatewayUrlField.setTextAndPlaceCursorAtEnd(cfg.baseUrl)
        bearerTokenField.setTextAndPlaceCursorAtEnd(cfg.bearerToken)
        cfClientIdField.setTextAndPlaceCursorAtEnd(cfg.cfClientId)
        cfClientSecretField.setTextAndPlaceCursorAtEnd(cfg.cfClientSecret)
    }

    private fun buildDraftConfig(): AgentHubConfig = AgentHubConfig(
        baseUrl = gatewayUrlField.text.toString(),
        bearerToken = bearerTokenField.text.toString(),
        cfClientId = cfClientIdField.text.toString(),
        cfClientSecret = cfClientSecretField.text.toString(),
        pollIntervalSeconds = _state.value.config.pollIntervalSeconds,
    ).sanitized()

    private fun validateDraftConfig(candidate: AgentHubConfig): Words? {
        if (candidate.baseUrl.isBlank()) return words(Res.string.agenthub_err_url_required)
        if (candidate.bearerToken.isBlank()) return words(Res.string.agenthub_err_token_required)
        return try {
            validateAgentHubEndpoint(candidate.baseUrl)
            null
        } catch (e: AgentHubException) {
            e.message?.takeIf { it.isNotBlank() }?.let { Words.Raw(it) }
                ?: words(Res.string.agenthub_err_invalid_url)
        }
    }

    companion object {
        private const val SESSION_EVENT_POLL_INTERVAL_MS = 3_000L
    }
}
