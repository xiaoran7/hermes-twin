package dev.hermeskotlin.ui.phonecontrol

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.composeunstyled.Text
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.vscreen.BiometricProof
import dev.hermeskotlin.core.vscreen.NativeShizukuState
import dev.hermeskotlin.core.vscreen.ShizukuDisplayMode
import dev.hermeskotlin.core.vscreen.VScreenBackendMode
import dev.hermeskotlin.core.vscreen.VScreenConfig
import dev.hermeskotlin.core.vscreen.VScreenRunRecord
import dev.hermeskotlin.core.vscreen.VScreenStatus
import dev.hermeskotlin.core.vscreen.VScreenWakeEvent
import dev.hermeskotlin.designsystem.background
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.halo
import dev.hermeskotlin.designsystem.components.plainTextClipEntry
import dev.hermeskotlin.designsystem.danger
import dev.hermeskotlin.designsystem.dangerSoft
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.success
import dev.hermeskotlin.designsystem.successSoft
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.PlatformBackHandler
import dev.hermeskotlin.ui.inbox.text
import dev.hermeskotlin.ui.resources.*
import dev.hermeskotlin.ui.sessions.SubpageHeader
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.currentKoinScope
import org.koin.compose.viewmodel.koinViewModel
import kotlin.time.Clock

/** Android supplies its system-authorized playback capture controls here. */
interface PlaybackCaptureContent {
    @Composable
    fun Content()
}

/**
 * Settings / Sidebar → Phone Control screen for managing built-in Shizuku SDK screen automation
 * (or optional external Agent-VScreen), StrongBox/TEE biometric arming, and emergency kill-switch.
 */
@Composable
fun PhoneControlScreen(
    onBack: () -> Unit,
    viewModel: PhoneControlViewModel = koinViewModel(),
) {
    val config by viewModel.config.collectAsStateWithLifecycle()
    val status by viewModel.status.collectAsStateWithLifecycle()
    val shizukuState by viewModel.shizukuState.collectAsStateWithLifecycle()
    val recentRuns by viewModel.recentRuns.collectAsStateWithLifecycle()
    val wakeEvents by viewModel.wakeEvents.collectAsStateWithLifecycle()
    val activeRunCount by viewModel.activeRunCount.collectAsStateWithLifecycle()
    val lastGuardError by viewModel.lastGuardError.collectAsStateWithLifecycle()
    val lastProof by viewModel.lastProof.collectAsStateWithLifecycle()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val koinScope = currentKoinScope()
    val playbackCapture = remember(koinScope) { koinScope.getOrNull<PlaybackCaptureContent>() }

    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copiedPackage by remember { mutableStateOf(false) }

    PlatformBackHandler(enabled = true, onBack = onBack)
    LaunchedEffect(Unit) { viewModel.onScreenVisible() }

    PhoneControlView(
        config = config,
        status = status,
        shizukuState = shizukuState,
        recentRuns = recentRuns,
        wakeEvents = wakeEvents,
        activeRunCount = activeRunCount,
        lastGuardError = lastGuardError,
        lastProof = lastProof,
        uiState = uiState,
        endpointField = viewModel.endpointField,
        tokenField = viewModel.tokenField,
        copiedPackage = copiedPackage,
        onBack = onBack,
        onBackendModeChange = viewModel::setBackendMode,
        onDisplayModeChange = viewModel::setDisplayMode,
        onRequestShizukuPermission = viewModel::requestShizukuPermission,
        onRunSelfCheck = viewModel::runSelfCheck,
        onAutoProbeChange = viewModel::setAutoProbeLocalPorts,
        onSaveAndProbe = viewModel::saveAndProbe,
        onRefreshStatus = { viewModel.probeStatus(silent = false) },
        onToggleArmed = viewModel::setArmed,
        onKillSwitch = viewModel::killSwitch,
        onCopyPackage = {
            scope.launch {
                clipboard.setClipEntry(plainTextClipEntry(VScreenConfig.EVENT_TARGET_PACKAGE))
                copiedPackage = true
                delay(2_000)
                copiedPackage = false
            }
        },
        onEventTargetConfiguredChange = viewModel::setEventTargetConfigured,
        playbackCapture = { playbackCapture?.Content() },
    )
}

/** Stateless Phone Control view for clean previews and layout tests. */
@Composable
internal fun PhoneControlView(
    config: VScreenConfig,
    status: VScreenStatus,
    shizukuState: NativeShizukuState,
    recentRuns: List<VScreenRunRecord>,
    wakeEvents: List<VScreenWakeEvent>,
    activeRunCount: Int,
    lastGuardError: String?,
    lastProof: BiometricProof?,
    uiState: PhoneControlUiState,
    endpointField: TextFieldState,
    tokenField: TextFieldState,
    copiedPackage: Boolean,
    onBack: () -> Unit,
    onBackendModeChange: (VScreenBackendMode) -> Unit,
    onDisplayModeChange: (ShizukuDisplayMode) -> Unit,
    onRequestShizukuPermission: () -> Unit,
    onRunSelfCheck: () -> Unit,
    onAutoProbeChange: (Boolean) -> Unit,
    onSaveAndProbe: () -> Unit,
    onRefreshStatus: () -> Unit,
    onToggleArmed: (Boolean) -> Unit,
    onKillSwitch: () -> Unit,
    onCopyPackage: () -> Unit,
    onEventTargetConfiguredChange: (Boolean) -> Unit,
    nowMillis: Long = Clock.System.now().toEpochMilliseconds(),
    playbackCapture: @Composable () -> Unit = {},
) {
    Box(
        Modifier
            .fillMaxSize()
            .background(Theme[colors][background])
            .halo()
            .windowInsetsPadding(WindowInsets.safeDrawing),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(Modifier.widthIn(max = 640.dp).fillMaxSize()) {
            SubpageHeader(
                title = stringResource(Res.string.vscreen_title),
                subtitle = stringResource(Res.string.vscreen_subtitle),
                onBack = onBack,
            )
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 14.dp, end = 14.dp, bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(22.dp),
            ) {
                Text(
                    stringResource(
                        if (config.backendMode == VScreenBackendMode.NATIVE_SHIZUKU) {
                            Res.string.shizuku_intro_native
                        } else {
                            Res.string.vscreen_intro
                        },
                    ),
                    style = Theme[typography][bodySmall],
                    color = Theme[colors][textTertiary],
                    modifier = Modifier.padding(horizontal = 6.dp),
                )

                val errorText = uiState.error?.text()
                val noticeText = uiState.notice?.text()
                val bannerMessage = errorText ?: noticeText
                if (!bannerMessage.isNullOrBlank()) {
                    StatusBanner(
                        message = bannerMessage,
                        isError = !errorText.isNullOrBlank(),
                    )
                }

                playbackCapture()

                BackendModeSelectorCard(
                    selected = config.backendMode,
                    onSelect = onBackendModeChange,
                )

                when (config.backendMode) {
                    VScreenBackendMode.NATIVE_SHIZUKU -> {
                        NativeShizukuCard(
                            config = config,
                            shizukuState = shizukuState,
                            uiState = uiState,
                            onRequestPermission = onRequestShizukuPermission,
                            onRefreshStatus = onRefreshStatus,
                            onDisplayModeChange = onDisplayModeChange,
                            onRunSelfCheck = onRunSelfCheck,
                        )
                    }
                    VScreenBackendMode.EXTERNAL_AGENT_VSCREEN -> {
                        VScreenConnectionCard(
                            config = config,
                            status = status,
                            uiState = uiState,
                            endpointField = endpointField,
                            tokenField = tokenField,
                            onAutoProbeChange = onAutoProbeChange,
                            onSaveAndProbe = onSaveAndProbe,
                            onRefreshStatus = onRefreshStatus,
                        )
                    }
                }

                SecurityControlCard(
                    config = config,
                    uiState = uiState,
                    activeRunCount = activeRunCount,
                    lastProof = lastProof,
                    lastGuardError = lastGuardError,
                    onToggleArmed = onToggleArmed,
                    onKillSwitch = onKillSwitch,
                )

                if (config.backendMode == VScreenBackendMode.EXTERNAL_AGENT_VSCREEN) {
                    EventTargetSetupCard(
                        configured = config.eventTargetConfigured,
                        copied = copiedPackage,
                        onCopyPackage = onCopyPackage,
                        onConfiguredChange = onEventTargetConfiguredChange,
                    )
                }

                RecentActivityCards(
                    recentRuns = recentRuns,
                    wakeEvents = wakeEvents,
                    nowMillis = nowMillis,
                )
            }
        }
    }
}

@Composable
private fun StatusBanner(message: String, isError: Boolean) {
    val fg = if (isError) Theme[colors][danger] else Theme[colors][success]
    val bg = if (isError) Theme[colors][dangerSoft] else Theme[colors][successSoft]
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    Row(
        Modifier
            .fillMaxWidth()
            .background(bg, shape)
            .border(1.dp, fg.copy(alpha = 0.25f), shape)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            message,
            style = Theme[typography][bodySmall],
            color = fg,
        )
    }
}
