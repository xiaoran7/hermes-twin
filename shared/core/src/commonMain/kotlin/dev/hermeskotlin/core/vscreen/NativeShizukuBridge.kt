package dev.hermeskotlin.core.vscreen

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable

/**
 * Live state snapshot of the built-in Shizuku SDK binder, authorization, privileged UserService,
 * and managed Android VirtualDisplay.
 */
@Serializable
data class NativeShizukuState(
    val available: Boolean = false,
    val binderAlive: Boolean = false,
    val permissionGranted: Boolean = false,
    val serviceBound: Boolean = false,
    val shizukuVersion: Int = 0,
    val shizukuUid: Int = -1,
    val virtualDisplayId: Int? = null,
    val lastError: String? = null,
) {
    val ready: Boolean
        get() = binderAlive && permissionGranted
}

/**
 * Platform bridge for built-in Shizuku privileged screen automation.
 * Implemented on Android by `ShizukuScreenExecutor`; defaults to [NoOpNativeShizukuBridge] elsewhere.
 */
interface NativeShizukuBridge {
    val state: StateFlow<NativeShizukuState>

    /** Refreshes Shizuku package availability, binder liveness, and permission status synchronously. */
    fun refreshState()

    /** Triggers the system Shizuku permission dialog if binder is alive; returns true when already granted or dispatched. */
    fun requestPermission(): Boolean

    /** Probes Shizuku + UserService readiness and converts it to a unified [VScreenStatus] snapshot. */
    suspend fun probeStatus(): VScreenStatus

    /** Executes a screen automation command (`status`, `apps`, `launch`, `look`, `act`, `stop`, `done`, `release`, `handoff`, `events`, `keep`). */
    suspend fun run(
        args: List<String>,
        session: String,
        displayMode: ShizukuDisplayMode,
        fetchScreenshot: Boolean,
    ): VScreenRunResult

    /** Releases any active Android VirtualDisplay immediately (used by stop/done/release and emergency kill switch). */
    suspend fun releaseVirtualDisplay()
}

/** Fail-closed default bridge for non-Android hosts and JVM unit tests. */
object NoOpNativeShizukuBridge : NativeShizukuBridge {
    private val _state = MutableStateFlow(
        NativeShizukuState(lastError = "Native Shizuku is only available on Android."),
    )
    override val state: StateFlow<NativeShizukuState> = _state.asStateFlow()

    override fun refreshState() = Unit

    override fun requestPermission(): Boolean = false

    override suspend fun probeStatus(): VScreenStatus = VScreenStatus(
        reachable = false,
        ready = false,
        endpointUrl = NATIVE_ENDPOINT,
        privilege = "NONE",
        connection = "UNAVAILABLE",
        error = "Native Shizuku is only available on Android.",
    )

    override suspend fun run(
        args: List<String>,
        session: String,
        displayMode: ShizukuDisplayMode,
        fetchScreenshot: Boolean,
    ): VScreenRunResult = VScreenRunResult(
        ok = false,
        recoverable = false,
        exitCode = 1,
        code = "NOT_READY",
        transportError = true,
        rawOutput = "Native Shizuku is only available on Android.",
        session = session,
    )

    override suspend fun releaseVirtualDisplay() = Unit

    const val NATIVE_ENDPOINT = "shizuku://native"
}
