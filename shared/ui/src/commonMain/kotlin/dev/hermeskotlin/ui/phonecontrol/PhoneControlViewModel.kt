package dev.hermeskotlin.ui.phonecontrol

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.hermeskotlin.core.vscreen.BiometricProof
import dev.hermeskotlin.core.vscreen.GuardResult
import dev.hermeskotlin.core.vscreen.VScreenConfig
import dev.hermeskotlin.core.vscreen.VScreenController
import dev.hermeskotlin.core.vscreen.VScreenRunRecord
import dev.hermeskotlin.core.vscreen.VScreenStatus
import dev.hermeskotlin.core.vscreen.VScreenWakeEvent
import dev.hermeskotlin.ui.inbox.Words
import dev.hermeskotlin.ui.inbox.words
import dev.hermeskotlin.ui.resources.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Transient UI banner and button loading states for [PhoneControlScreen]. */
data class PhoneControlUiState(
    val probing: Boolean = false,
    val arming: Boolean = false,
    val stopping: Boolean = false,
    val biometricAvailable: Boolean = false,
    val notice: Words? = null,
    val error: Words? = null,
)

/**
 * ViewModel for the Shizuku VirtualDisplay (Agent-VScreen) control & StrongBox biometric arming screen.
 */
class PhoneControlViewModel(
    private val controller: VScreenController,
) : ViewModel() {

    val endpointField = TextFieldState()
    val tokenField = TextFieldState()

    val config: StateFlow<VScreenConfig> = controller.config
    val status: StateFlow<VScreenStatus> = controller.status
    val recentRuns: StateFlow<List<VScreenRunRecord>> = controller.recentRuns
    val wakeEvents: StateFlow<List<VScreenWakeEvent>> = controller.wakeEvents
    val activeRunCount: StateFlow<Int> = controller.activeRunCount
    val lastGuardError: StateFlow<String?> = controller.lastGuardError
    val lastProof: StateFlow<BiometricProof?> = controller.lastProof

    private val _uiState = MutableStateFlow(
        PhoneControlUiState(biometricAvailable = controller.isBiometricAvailable()),
    )
    val uiState: StateFlow<PhoneControlUiState> = _uiState.asStateFlow()

    private var fieldsSeeded = false

    init {
        viewModelScope.launch {
            val loaded = controller.awaitConfigLoaded()
            seedFieldsIfNeeded(loaded)
        }
    }

    /** Refreshes biometric availability, waits for stored config to load, seeds fields, and probes Agent-VScreen. */
    fun onScreenVisible() {
        _uiState.update { it.copy(biometricAvailable = controller.isBiometricAvailable()) }
        viewModelScope.launch {
            val loaded = controller.awaitConfigLoaded()
            seedFieldsIfNeeded(loaded)
            if (!_uiState.value.probing) {
                probeStatus(silent = true)
            }
        }
    }

    private fun seedFieldsIfNeeded(cfg: VScreenConfig) {
        if (fieldsSeeded) return
        // Never overwrite text the user has already started typing before config load completed.
        if (endpointField.text.isEmpty() && cfg.endpointUrl.isNotEmpty()) {
            endpointField.setTextAndPlaceCursorAtEnd(cfg.endpointUrl)
        }
        if (tokenField.text.isEmpty() && cfg.token.isNotEmpty()) {
            tokenField.setTextAndPlaceCursorAtEnd(cfg.token)
        }
        fieldsSeeded = true
    }

    /** Persists the edited Endpoint URL + Bearer Token and probes Agent-VScreen / Shizuku readiness. */
    fun saveAndProbe() {
        if (_uiState.value.probing) return
        fieldsSeeded = true
        val endpoint = endpointField.text.toString().trim()
        val token = tokenField.text.toString().trim()
        viewModelScope.launch {
            val loaded = controller.awaitConfigLoaded()
            _uiState.update { it.copy(probing = true, notice = null, error = null) }
            controller.updateConfig(
                endpointUrl = endpoint,
                token = token,
                autoProbeLocalPorts = loaded.autoProbeLocalPorts,
            )
            val result = controller.refreshStatus()
            _uiState.update {
                it.copy(
                    probing = false,
                    notice = when {
                        result.ready && !result.appVersion.isNullOrBlank() ->
                            words(Res.string.vscreen_notice_connected_version, result.appVersion.orEmpty())
                        result.ready -> words(Res.string.vscreen_notice_connected_ready)
                        result.reachable -> words(Res.string.vscreen_notice_reachable_not_ready)
                        else -> null
                    },
                    error = if (!result.reachable) {
                        result.error?.takeIf { msg -> msg.isNotBlank() }?.let { msg -> Words.Raw(msg) }
                            ?: words(Res.string.vscreen_err_connect_hint)
                    } else {
                        null
                    },
                )
            }
        }
    }

    /** Probes current status without overwriting unsaved text fields. */
    fun probeStatus(silent: Boolean = false) {
        if (_uiState.value.probing) return
        viewModelScope.launch {
            val loaded = controller.awaitConfigLoaded()
            seedFieldsIfNeeded(loaded)
            _uiState.update {
                if (silent) it.copy(probing = true) else it.copy(probing = true, notice = null, error = null)
            }
            val result = controller.refreshStatus()
            _uiState.update {
                it.copy(
                    probing = false,
                    biometricAvailable = controller.isBiometricAvailable(),
                    notice = if (!silent && result.ready) words(Res.string.vscreen_notice_refreshed) else it.notice,
                    error = if (!silent && !result.reachable) {
                        result.error?.takeIf { msg -> msg.isNotBlank() }?.let { msg -> Words.Raw(msg) }
                            ?: words(Res.string.vscreen_err_cannot_connect)
                    } else {
                        it.error
                    },
                )
            }
        }
    }

    fun setAutoProbeLocalPorts(enabled: Boolean) {
        viewModelScope.launch {
            val loaded = controller.awaitConfigLoaded()
            seedFieldsIfNeeded(loaded)
            controller.updateConfig(
                endpointUrl = endpointField.text.toString().trim(),
                token = tokenField.text.toString().trim(),
                autoProbeLocalPorts = enabled,
            )
        }
    }

    fun setEventTargetConfigured(configured: Boolean) {
        viewModelScope.launch {
            controller.setEventTargetConfigured(configured)
        }
    }

    /**
     * Toggles biometric arming:
     * - Turning ON requires hardware-backed per-use StrongBox/TEE biometric confirmation.
     * - Turning OFF triggers [VScreenController.disarmAndStop] to cancel in-flight jobs and stop the virtual display.
     */
    fun setArmed(enabled: Boolean) {
        if (_uiState.value.arming || _uiState.value.stopping) return
        if (enabled) {
            viewModelScope.launch {
                _uiState.update { it.copy(arming = true, notice = null, error = null) }
                when (val guardResult = controller.arm()) {
                    is GuardResult.Approved -> {
                        val chip = words(
                            if (guardResult.proof.strongBoxBacked) {
                                Res.string.vscreen_chip_strongbox
                            } else {
                                Res.string.vscreen_chip_tee
                            },
                        )
                        _uiState.update {
                            it.copy(
                                arming = false,
                                notice = words(Res.string.vscreen_notice_armed, chip),
                            )
                        }
                    }
                    is GuardResult.Cancelled -> _uiState.update {
                        it.copy(arming = false, error = Words.Raw(guardResult.reason))
                    }
                    is GuardResult.Unavailable -> _uiState.update {
                        it.copy(arming = false, biometricAvailable = false, error = Words.Raw(guardResult.reason))
                    }
                    is GuardResult.Error -> _uiState.update {
                        it.copy(arming = false, error = Words.Raw(guardResult.reason))
                    }
                }
            }
        } else {
            killSwitch()
        }
    }

    /** Emergency Kill Switch: immediately disarms, cancels active jobs, and dispatches `/v2/run stop`. */
    fun killSwitch() {
        if (_uiState.value.stopping) return
        viewModelScope.launch {
            _uiState.update { it.copy(stopping = true, notice = null, error = null) }
            val result = controller.disarmAndStop()
            _uiState.update {
                it.copy(
                    stopping = false,
                    notice = if (result.ok || !result.transportError) {
                        words(Res.string.vscreen_notice_killed)
                    } else {
                        words(Res.string.vscreen_notice_killed_offline, result.code)
                    },
                )
            }
        }
    }

    fun dismissBanner() {
        _uiState.update { it.copy(notice = null, error = null) }
    }
}
