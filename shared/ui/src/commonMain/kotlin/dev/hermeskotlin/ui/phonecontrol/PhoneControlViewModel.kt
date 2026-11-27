package dev.hermeskotlin.ui.phonecontrol

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.hermeskotlin.core.phone.PhoneTool
import dev.hermeskotlin.core.phone.PhoneToolsBridge
import dev.hermeskotlin.core.phone.PhoneToolsStatus
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.vscreen.BiometricProof
import dev.hermeskotlin.core.vscreen.GuardResult
import dev.hermeskotlin.core.vscreen.NativeShizukuState
import dev.hermeskotlin.core.vscreen.ShizukuDisplayMode
import dev.hermeskotlin.core.vscreen.VScreenBackendMode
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** Result of one local Shizuku self-check (`look`) run directly from [PhoneControlScreen]. */
data class SelfCheckResult(
    val ok: Boolean,
    val elementCount: Int = 0,
    val screenshotKb: Int = 0,
    val error: String? = null,
)

/** Transient UI banner and button loading states for [PhoneControlScreen]. */
data class PhoneControlUiState(
    val probing: Boolean = false,
    val arming: Boolean = false,
    val stopping: Boolean = false,
    val selfChecking: Boolean = false,
    val biometricAvailable: Boolean = false,
    val selfCheck: SelfCheckResult? = null,
    val notice: Words? = null,
    val error: Words? = null,
)

/**
 * ViewModel for the Phone Control screen supporting both built-in Shizuku SDK automation
 * and optional external Agent-VScreen, with StrongBox/TEE biometric arming.
 */
class PhoneControlViewModel(
    private val controller: VScreenController,
    private val settingsStore: SettingsStore? = null,
    private val phoneToolsBridge: PhoneToolsBridge? = null,
) : ViewModel() {

    val endpointField = TextFieldState()
    val tokenField = TextFieldState()

    val config: StateFlow<VScreenConfig> = controller.config
    val status: StateFlow<VScreenStatus> = controller.status
    val shizukuState: StateFlow<NativeShizukuState> = controller.nativeShizukuState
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

    /** Refreshes biometric & Shizuku state, seeds fields, and probes the active backend. */
    fun onScreenVisible() {
        controller.refreshShizukuState()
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

    /** Switches between built-in Shizuku SDK and external Agent-VScreen backend. */
    fun setBackendMode(mode: VScreenBackendMode) {
        if (config.value.backendMode == mode) return
        viewModelScope.launch {
            controller.setBackendMode(mode)
            _uiState.update { it.copy(notice = null, error = null, selfCheck = null) }
            probeStatus(silent = true)
        }
    }

    /** Switches between background VirtualDisplay (preferred) and main screen direct operation. */
    fun setDisplayMode(mode: ShizukuDisplayMode) {
        if (config.value.displayMode == mode) return
        viewModelScope.launch {
            controller.setDisplayMode(mode)
        }
    }

    /** Triggers the system Shizuku authorization dialog when Shizuku is running. */
    fun requestShizukuPermission() {
        controller.refreshShizukuState()
        val before = shizukuState.value
        if (!before.binderAlive) {
            _uiState.update { it.copy(notice = null, error = words(Res.string.shizuku_err_not_running)) }
            return
        }
        if (before.permissionGranted) {
            _uiState.update { it.copy(error = null, notice = words(Res.string.shizuku_notice_already_granted)) }
            probeStatus(silent = true)
            return
        }
        val dispatched = controller.requestShizukuPermission()
        _uiState.update {
            if (dispatched) {
                it.copy(error = null, notice = words(Res.string.shizuku_notice_permission_requested))
            } else {
                val msg = shizukuState.value.lastError?.takeIf(String::isNotBlank)?.let(Words::Raw)
                    ?: words(Res.string.shizuku_err_not_running)
                it.copy(notice = null, error = msg)
            }
        }
    }

    /** Executes a local `look` self-check via Shizuku to verify UI dump and screenshot capture. */
    fun runSelfCheck() {
        if (_uiState.value.selfChecking) return
        viewModelScope.launch {
            _uiState.update { it.copy(selfChecking = true, notice = null, error = null) }
            val result = controller.runControlled(
                args = listOf("look"),
                fetchScreenshot = true,
                requireArmed = false,
            )
            if (result.ok) {
                val elements = ((result.screen as? JsonObject)?.get("elements") as? JsonArray)?.size ?: 0
                val rawBytes = ((result.screenshotBase64?.length ?: 0) * 3) / 4
                val shotKb = if (rawBytes > 0) (rawBytes / 1024).coerceAtLeast(1) else 0
                val summary = SelfCheckResult(ok = true, elementCount = elements, screenshotKb = shotKb)
                val notice = if (shotKb > 0) {
                    words(Res.string.shizuku_self_check_pass, elements, shotKb)
                } else {
                    words(Res.string.shizuku_self_check_pass_no_shot, elements)
                }
                _uiState.update { it.copy(selfChecking = false, selfCheck = summary, notice = notice, error = null) }
            } else {
                val reason = result.rawOutput.ifBlank { result.code }
                _uiState.update {
                    it.copy(
                        selfChecking = false,
                        selfCheck = SelfCheckResult(ok = false, error = reason),
                        notice = null,
                        error = words(Res.string.shizuku_self_check_fail, reason),
                    )
                }
            }
        }
    }

    /** Persists the edited Endpoint URL + Bearer Token and probes external Agent-VScreen readiness. */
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

    /** Probes active backend status without overwriting unsaved text fields. */
    fun probeStatus(silent: Boolean = false) {
        if (_uiState.value.probing) return
        viewModelScope.launch {
            val loaded = controller.awaitConfigLoaded()
            seedFieldsIfNeeded(loaded)
            _uiState.update {
                if (silent) it.copy(probing = true) else it.copy(probing = true, notice = null, error = null)
            }
            val result = controller.refreshStatus()
            val isNative = loaded.backendMode == VScreenBackendMode.NATIVE_SHIZUKU
            _uiState.update {
                it.copy(
                    probing = false,
                    biometricAvailable = controller.isBiometricAvailable(),
                    notice = when {
                        silent -> it.notice
                        result.ready && isNative -> words(Res.string.shizuku_notice_ready)
                        result.ready -> words(Res.string.vscreen_notice_refreshed)
                        else -> it.notice
                    },
                    error = when {
                        silent -> it.error
                        !result.reachable && isNative ->
                            result.error?.takeIf(String::isNotBlank)?.let(Words::Raw)
                                ?: words(Res.string.shizuku_err_not_running)
                        !result.reachable ->
                            result.error?.takeIf(String::isNotBlank)?.let(Words::Raw)
                                ?: words(Res.string.vscreen_err_cannot_connect)
                        else -> it.error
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
     * - Turning ON requires hardware-backed per-use StrongBox/TEE biometric confirmation and automatically
     *   enables `phoneTools` + `phone_vscreen_run` so the gateway advertises phone screen control immediately.
     * - Turning OFF triggers [VScreenController.disarmAndStop] to cancel in-flight jobs and release the display.
     */
    fun setArmed(enabled: Boolean) {
        if (enabled) armWithBiometric() else killSwitch()
    }

    /** Requests hardware biometric verification, arms cloud control, and enables `phone_vscreen_run`. */
    fun armWithBiometric() {
        if (_uiState.value.arming || _uiState.value.stopping) return
        viewModelScope.launch {
            _uiState.update { it.copy(arming = true, notice = null, error = null) }
            when (val guardResult = controller.arm()) {
                is GuardResult.Approved -> {
                    if (!controller.config.value.armed) {
                        _uiState.update { it.copy(arming = false) }
                        return@launch
                    }
                    var wasPhoneToolsOn = false
                    settingsStore?.update { current ->
                        wasPhoneToolsOn = current.phoneTools
                        // Never silently re-enable unrelated previously-checked tools (e.g. location/contacts)
                        // when master phoneTools was OFF.
                        val nextToolsOn = if (!current.phoneTools) {
                            listOf(PhoneTool.VScreenRun.id)
                        } else {
                            (current.phoneToolsOn + PhoneTool.VScreenRun.id).distinct()
                        }
                        current.copy(
                            phoneTools = true,
                            phoneToolsOn = nextToolsOn,
                        )
                    }
                    if (!controller.config.value.armed) {
                        settingsStore?.update { current ->
                            current.copy(phoneToolsOn = current.phoneToolsOn.filterNot { it == PhoneTool.VScreenRun.id })
                        }
                        _uiState.update { it.copy(arming = false) }
                        return@launch
                    }
                    if (phoneToolsBridge != null && (!wasPhoneToolsOn || phoneToolsBridge.status.value.state != PhoneToolsStatus.State.On)) {
                        phoneToolsBridge.setUp()
                    }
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
                            notice = words(Res.string.shizuku_notice_armed_auto_tool, chip),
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
    }

    /** Emergency Kill Switch: immediately stops advertising `phone_vscreen_run`, disarms, cancels active jobs, and stops/releases the display. */
    fun killSwitch() {
        if (_uiState.value.stopping) return
        viewModelScope.launch {
            _uiState.update { it.copy(stopping = true, arming = false, notice = null, error = null) }
            val result = controller.disarmAndStop()
            settingsStore?.update { current ->
                current.copy(
                    phoneToolsOn = current.phoneToolsOn.filterNot { it == PhoneTool.VScreenRun.id },
                )
            }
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
