package dev.hermeskotlin.core.vscreen

import io.ktor.util.date.getTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch

/**
 * Coordinates built-in [NativeShizukuBridge] and optional external [VScreenClient], [VScreenConfigStore],
 * hardware [PhoneControlGuard] biometric arming, emergency kill-switch (`disarmAndStop`), bounded recent
 * run/wake timelines, and optional cloud wake relay.
 */
@OptIn(ExperimentalAtomicApi::class)
class VScreenController(
    private val client: VScreenClient,
    private val configStore: VScreenConfigStore,
    private val guard: PhoneControlGuard = UnavailablePhoneControlGuard,
    private val scope: CoroutineScope,
    private val onWakeEvent: (suspend (VScreenWakeEvent) -> Boolean)? = null,
    private val now: () -> Long = ::getTimeMillis,
    private val nativeShizuku: NativeShizukuBridge = NoOpNativeShizukuBridge,
) {
    /** Result of recording one wake event locally prior to asynchronous cloud relay. */
    data class LocalWakeRecord(
        val event: VScreenWakeEvent,
        val deduplicated: Boolean,
    )

    val config: StateFlow<VScreenConfig> = configStore.config
    val nativeShizukuState: StateFlow<NativeShizukuState> = nativeShizuku.state

    private val _status = MutableStateFlow(VScreenStatus())
    val status: StateFlow<VScreenStatus> = _status.asStateFlow()

    private val _recentRuns = MutableStateFlow<List<VScreenRunRecord>>(emptyList())
    val recentRuns: StateFlow<List<VScreenRunRecord>> = _recentRuns.asStateFlow()

    private val _wakeEvents = MutableStateFlow<List<VScreenWakeEvent>>(emptyList())
    val wakeEvents: StateFlow<List<VScreenWakeEvent>> = _wakeEvents.asStateFlow()

    private val _activeRunCount = MutableStateFlow(0)
    val activeRunCount: StateFlow<Int> = _activeRunCount.asStateFlow()

    private val _lastGuardError = MutableStateFlow<String?>(null)
    val lastGuardError: StateFlow<String?> = _lastGuardError.asStateFlow()

    private val _lastProof = MutableStateFlow<BiometricProof?>(null)
    val lastProof: StateFlow<BiometricProof?> = _lastProof.asStateFlow()

    private val jobsLock = Mutex()
    private val inFlightJobs = mutableSetOf<Job>()
    private var armEpoch = 0L
    private val wakeLock = Mutex()
    private var wakeCounter = 0L
    private val runCounter = AtomicLong(0L)

    /** True when the platform reports biometric or screen-lock credentials are ready. */
    fun isBiometricAvailable(): Boolean = guard.isAvailable()

    /** Ensures persisted [VScreenConfig] has finished loading from storage. */
    suspend fun awaitConfigLoaded(): VScreenConfig = configStore.load()

    /** Updates Agent-VScreen connection settings without changing [VScreenConfig.armed]. */
    suspend fun updateConfig(
        endpointUrl: String,
        token: String,
        autoProbeLocalPorts: Boolean,
        eventTargetConfigured: Boolean? = null,
    ): VScreenConfig = configStore.update { current ->
        current.copy(
            endpointUrl = endpointUrl.trim(),
            token = token.trim(),
            autoProbeLocalPorts = autoProbeLocalPorts,
            eventTargetConfigured = eventTargetConfigured ?: current.eventTargetConfigured,
        )
    }

    /** Marks whether Agent-VScreen `event_target = dev.tanner.hermestwin` has been configured. */
    suspend fun setEventTargetConfigured(configured: Boolean): VScreenConfig =
        configStore.update { it.copy(eventTargetConfigured = configured) }

    /** Switches between built-in Shizuku SDK and external Agent-VScreen backend. */
    suspend fun setBackendMode(mode: VScreenBackendMode): VScreenConfig {
        if (mode != VScreenBackendMode.NATIVE_SHIZUKU) {
            runCatching { nativeShizuku.releaseVirtualDisplay() }
        }
        return configStore.update { it.copy(backendMode = mode) }
    }

    /** Switches between VirtualDisplay (preferred) and Main Screen direct operation in native Shizuku mode. */
    suspend fun setDisplayMode(mode: ShizukuDisplayMode): VScreenConfig {
        if (mode != ShizukuDisplayMode.VIRTUAL_DISPLAY) {
            runCatching { nativeShizuku.releaseVirtualDisplay() }
        }
        return configStore.update { it.copy(displayMode = mode) }
    }

    /** Refreshes live Shizuku binder/permission state synchronously. */
    fun refreshShizukuState() = nativeShizuku.refreshState()

    /** Triggers the system Shizuku authorization dialog when binder is alive. */
    fun requestShizukuPermission(): Boolean = nativeShizuku.requestPermission()

    /** Probes active backend (built-in Shizuku or external Agent-VScreen) readiness and updates [status]. */
    suspend fun refreshStatus(session: String? = null): VScreenStatus {
        val loadedConfig = configStore.load()
        val next = when (loadedConfig.backendMode) {
            VScreenBackendMode.NATIVE_SHIZUKU -> {
                nativeShizuku.refreshState()
                nativeShizuku.probeStatus()
            }
            VScreenBackendMode.EXTERNAL_AGENT_VSCREEN -> {
                val effectiveSession = session?.takeIf { it.isNotBlank() } ?: loadedConfig.defaultSession
                client.status(loadedConfig, session = effectiveSession)
            }
        }
        _status.value = next
        return next
    }

    /**
     * Prompts for hardware-backed per-use biometric confirmation before arming background virtual display control.
     * Fail-closed: any cancellation, unavailability, error, or concurrent [disarmAndStop] keeps `armed = false`.
     */
    suspend fun arm(
        detail: String = "Allow Hermes Twin to control the Shizuku virtual display in the background",
        title: String? = "开启后台副屏操控",
    ): GuardResult {
        configStore.load()
        val epochBefore = jobsLock.withLock { armEpoch }
        _lastGuardError.value = null
        val result = guard.authorize(action = ACTION_ARM, detail = detail, title = title)
        when (result) {
            is GuardResult.Approved -> {
                val committed = jobsLock.withLock {
                    if (armEpoch != epochBefore) {
                        false
                    } else {
                        _lastProof.value = result.proof
                        configStore.update { it.copy(armed = true) }
                        true
                    }
                }
                if (!committed) {
                    val superseded = GuardResult.Cancelled("紧急停止已触发，本次生物识别授权已作废。")
                    _lastGuardError.value = superseded.reason
                    return superseded
                }
            }
            is GuardResult.Cancelled -> _lastGuardError.value = result.reason
            is GuardResult.Unavailable -> _lastGuardError.value = result.reason
            is GuardResult.Error -> _lastGuardError.value = result.reason
        }
        return result
    }

    /** Requests an explicit biometric signature proof for a sensitive phone-control operation. */
    suspend fun confirmSensitiveAction(
        action: String,
        detail: String,
        title: String? = null,
    ): GuardResult {
        _lastGuardError.value = null
        val result = guard.authorize(action = action, detail = detail, title = title)
        when (result) {
            is GuardResult.Approved -> _lastProof.value = result.proof
            is GuardResult.Cancelled -> _lastGuardError.value = result.reason
            is GuardResult.Unavailable -> _lastGuardError.value = result.reason
            is GuardResult.Error -> _lastGuardError.value = result.reason
        }
        return result
    }

    /**
     * Emergency kill-switch:
     * 1. Immediately increments [armEpoch], clears [_lastProof], and disarms (`armed = false`).
     * 2. Immediately cancels every in-flight VScreen command job.
     * 3. Dispatches `POST /v2/run` with `["stop"]` to halt Agent-VScreen.
     */
    suspend fun disarmAndStop(session: String? = null): VScreenRunResult =
        withContext(NonCancellable) {
            val immediateCfg = configStore.disarmImmediate()
            val snapshot = jobsLock.withLock {
                armEpoch++
                _lastProof.value = null
                _lastGuardError.value = null
                val jobs = inFlightJobs.toList()
                inFlightJobs.clear()
                _activeRunCount.value = 0
                jobs
            }
            val cause = CancellationException("Disarmed by user kill switch")
            snapshot.forEach { it.cancel(cause) }
            val updatedConfig = runCatching { configStore.update { it.copy(armed = false) } }
                .getOrElse { immediateCfg }

            val effectiveSession = session?.takeIf { it.isNotBlank() } ?: updatedConfig.defaultSession
            val startedAt = now()
            runCatching { nativeShizuku.releaseVirtualDisplay() }
            val result = when (updatedConfig.backendMode) {
                VScreenBackendMode.NATIVE_SHIZUKU -> VScreenRunResult(
                    ok = true,
                    code = "OK",
                    rawOutput = "Disarmed and released native Shizuku virtual display.",
                    session = effectiveSession,
                )
                VScreenBackendMode.EXTERNAL_AGENT_VSCREEN -> client.stop(updatedConfig, session = effectiveSession)
            }
            appendRunRecord(
                args = listOf("stop"),
                session = effectiveSession,
                result = result,
                startedAt = startedAt,
            )
            result
        }

    /** Launches [disarmAndStop] on the controller's [scope] for fire-and-forget kill-switch triggers. */
    fun disarmAndStopAsync(session: String? = null): Job =
        scope.launch { disarmAndStop(session) }

    /**
     * Executes [args] against Agent-VScreen while enforcing [requireArmed] (fail-closed)
     * and tracking the active coroutine job so [disarmAndStop] cancels it immediately without
     * leaking [CancellationException] back to callers like `PhoneToolsBridge`.
     */
    suspend fun runControlled(
        args: List<String>,
        session: String? = null,
        requestId: String? = null,
        lang: String? = null,
        fetchScreenshot: Boolean = true,
        requireArmed: Boolean = true,
    ): VScreenRunResult {
        val startedAt = now()
        val currentConfig = configStore.load()
        val effectiveSession = session?.takeIf { it.isNotBlank() } ?: currentConfig.defaultSession
        if (requireArmed && !currentConfig.armed) {
            val refused = disarmedResult(
                session = effectiveSession,
                detail = "Virtual display control is disarmed. Enable biometric arming on the phone first.",
            )
            appendRunRecord(args = args, session = effectiveSession, result = refused, startedAt = startedAt)
            return refused
        }

        val result = try {
            coroutineScope {
                val deferred = async(start = CoroutineStart.LAZY) {
                    when (currentConfig.backendMode) {
                        VScreenBackendMode.NATIVE_SHIZUKU -> nativeShizuku.run(
                            args = args,
                            session = effectiveSession,
                            displayMode = currentConfig.displayMode,
                            fetchScreenshot = fetchScreenshot,
                        )
                        VScreenBackendMode.EXTERNAL_AGENT_VSCREEN -> client.run(
                            config = currentConfig,
                            args = args,
                            session = effectiveSession,
                            requestId = requestId,
                            lang = lang,
                            fetchScreenshot = fetchScreenshot,
                        )
                    }
                }
                val registered = jobsLock.withLock {
                    if (requireArmed && !configStore.config.value.armed) {
                        false
                    } else {
                        inFlightJobs += deferred
                        _activeRunCount.value = inFlightJobs.size
                        true
                    }
                }
                if (!registered) {
                    deferred.cancel()
                    return@coroutineScope disarmedResult(
                        session = effectiveSession,
                        detail = "Virtual display control is disarmed. Enable biometric arming on the phone first.",
                    )
                }
                deferred.start()
                try {
                    deferred.await()
                } catch (e: CancellationException) {
                    if (!currentCoroutineContext().isActive) throw e
                    disarmedResult(
                        session = effectiveSession,
                        detail = "Virtual display command cancelled by emergency kill switch.",
                    )
                } finally {
                    withContext(NonCancellable) {
                        unregisterJob(deferred)
                    }
                }
            }
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            disarmedResult(
                session = effectiveSession,
                detail = "Virtual display command cancelled by emergency kill switch.",
            )
        }
        appendRunRecord(args = args, session = effectiveSession, result = result, startedAt = startedAt)
        return result
    }

    suspend fun launch(
        app: String,
        title: String? = null,
        asked: Boolean = false,
        session: String? = null,
    ): VScreenRunResult {
        val cleanApp = app.trim()
        if (cleanApp.isEmpty()) {
            return VScreenRunResult(
                ok = false,
                exitCode = 2,
                code = "INVALID_ARGS",
                transportError = true,
                rawOutput = "App name or package is required.",
                session = session ?: config.value.defaultSession,
            )
        }
        val argv = buildList {
            add("launch")
            add(cleanApp)
            if (asked) add("--asked")
            title?.trim()?.takeIf { it.isNotEmpty() }?.let {
                add("--title")
                add(it.take(40))
            }
        }
        return runControlled(argv, session = session, fetchScreenshot = true)
    }

    suspend fun act(
        steps: String = "",
        stop: String? = null,
        keep: String? = null,
        keepFor: String? = null,
        fast: Boolean = false,
        bare: Boolean = false,
        session: String? = null,
    ): VScreenRunResult {
        val argv = buildList {
            add("act")
            steps.trim().takeIf { it.isNotEmpty() }?.let { add(it) }
            if (fast) add("--fast")
            if (bare) add("--bare")
            stop?.trim()?.takeIf { it.isNotEmpty() }?.let {
                add("--stop")
                add(it)
            }
            val cleanKeep = keep?.trim()?.lowercase().orEmpty()
            if (cleanKeep == "notify" || cleanKeep == "wake") {
                add("--keep")
                add(cleanKeep)
                keepFor?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    add("--for")
                    add(it)
                }
            }
        }
        return runControlled(argv, session = session, fetchScreenshot = true)
    }

    suspend fun observe(
        action: String = "look",
        region: String? = null,
        detail: String? = null,
        session: String? = null,
    ): VScreenRunResult {
        val cleanAction = action.trim().lowercase().ifEmpty { "look" }
        val argv = when (cleanAction) {
            "look" -> buildList {
                add("look")
                region?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
                detail?.trim()?.lowercase()?.takeIf { it in setOf("low", "normal", "high") }?.let {
                    add("--detail")
                    add(it)
                }
            }
            "status", "apps", "events", "keep" -> listOf(cleanAction)
            else -> return VScreenRunResult(
                ok = false,
                exitCode = 2,
                code = "INVALID_ARGS",
                transportError = true,
                rawOutput = "Unsupported observe action: $cleanAction",
                session = session ?: config.value.defaultSession,
            )
        }
        return runControlled(argv, session = session, fetchScreenshot = cleanAction == "look")
    }

    suspend fun handoff(
        direction: String,
        app: String? = null,
        session: String? = null,
    ): VScreenRunResult {
        val cleanDir = direction.trim().lowercase()
        if (cleanDir !in setOf("in", "out", "park", "unpark")) {
            return VScreenRunResult(
                ok = false,
                exitCode = 2,
                code = "INVALID_ARGS",
                transportError = true,
                rawOutput = "Unsupported handoff direction: $direction",
                session = session ?: config.value.defaultSession,
            )
        }
        val argv = buildList {
            add("handoff")
            add(cleanDir)
            app?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
        }
        return runControlled(argv, session = session, fetchScreenshot = true)
    }

    /**
     * Records one `--keep wake` / handback event locally under [wakeLock], atomically deduplicating
     * by `(session, seq)` when `seq > 0` and assigning a unique [VScreenWakeEvent.localId].
     * Only marks [VScreenConfig.eventTargetConfigured] = true when [verified] is true.
     */
    suspend fun recordWakeEventLocal(
        event: VScreenWakeEvent,
        verified: Boolean = false,
    ): LocalWakeRecord {
        val loadedConfig = configStore.load()
        val receivedAt = event.receivedAtMillis.takeIf { it > 0L } ?: now()
        val at = event.atMillis.takeIf { it > 0L } ?: receivedAt
        val cleanSession = VScreenClient.sanitizeSession(event.session, loadedConfig.defaultSession)
        val cleanKind = sanitizeKind(event.kind)

        val record = wakeLock.withLock {
            if (event.seq > 0L) {
                val existing = _wakeEvents.value.firstOrNull {
                    it.session == cleanSession && it.seq == event.seq
                }
                if (existing != null) {
                    return@withLock LocalWakeRecord(existing, deduplicated = true)
                }
            }
            val localId = ++wakeCounter
            val normalized = event.copy(
                seq = event.seq.coerceAtLeast(0L),
                session = cleanSession,
                kind = cleanKind,
                atMillis = at,
                receivedAtMillis = receivedAt,
                localId = localId,
            )
            _wakeEvents.update { (listOf(normalized) + it).take(MAX_WAKE_EVENTS) }
            LocalWakeRecord(normalized, deduplicated = false)
        }

        if (!record.deduplicated && verified && !loadedConfig.eventTargetConfigured) {
            configStore.update { it.copy(eventTargetConfigured = true) }
        }
        return record
    }

    /** Fires cloud wake relay asynchronously on [scope], decoupled from `BroadcastReceiver.goAsync()`. */
    fun relayWakeEventAsync(event: VScreenWakeEvent): Job? {
        if (onWakeEvent == null) return null
        return scope.launch {
            relayWakeEvent(event)
        }
    }

    /** Relays a locally recorded [event] to Cloud Hermes and updates its matching entry by [VScreenWakeEvent.localId]. */
    suspend fun relayWakeEvent(event: VScreenWakeEvent): VScreenWakeEvent {
        val relay = onWakeEvent ?: return event
        val (relayed, relayErr) = try {
            val ok = relay(event)
            ok to if (ok) null else "Cloud relay returned false."
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false to (e.message ?: e::class.simpleName ?: "Cloud relay failed.")
        }
        val updated = event.copy(relayed = relayed, relayError = relayErr)
        wakeLock.withLock {
            _wakeEvents.update { list ->
                list.map { item ->
                    val matches = if (event.localId > 0L) {
                        item.localId == event.localId
                    } else {
                        item.receivedAtMillis == event.receivedAtMillis &&
                            item.seq == event.seq &&
                            item.session == event.session
                    }
                    if (matches) updated else item
                }
            }
        }
        return updated
    }

    /**
     * Records one `--keep wake` / handback broadcast event in [wakeEvents], deduplicating by
     * `(session, seq)` when `seq > 0`, and optionally relays it to Cloud Hermes via [onWakeEvent].
     */
    suspend fun recordWakeEvent(
        event: VScreenWakeEvent,
        verified: Boolean = false,
    ): VScreenWakeEvent {
        val local = recordWakeEventLocal(event, verified = verified)
        if (local.deduplicated) return local.event
        return relayWakeEvent(local.event)
    }

    /** Clears in-memory recent run & wake event timelines. */
    fun clearHistory() {
        _recentRuns.value = emptyList()
        _wakeEvents.value = emptyList()
    }

    private suspend fun unregisterJob(job: Job) = jobsLock.withLock {
        inFlightJobs -= job
        _activeRunCount.value = inFlightJobs.size
    }

    private fun disarmedResult(session: String, detail: String): VScreenRunResult =
        VScreenRunResult(
            ok = false,
            recoverable = false,
            exitCode = 1,
            code = CODE_DISARMED,
            transportError = true,
            rawOutput = detail,
            session = session,
        )

    private fun appendRunRecord(
        args: List<String>,
        session: String,
        result: VScreenRunResult,
        startedAt: Long,
    ) {
        val finishedAt = now()
        val id = "vr-$finishedAt-${runCounter.incrementAndFetch()}"
        val summary = result.rawOutput
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?.take(MAX_SUMMARY_CHARS)
            .orEmpty()
        val record = VScreenRunRecord(
            id = id,
            args = args,
            session = session,
            ok = result.ok,
            recoverable = result.recoverable,
            transportError = result.transportError,
            code = result.code,
            summary = summary,
            atMillis = finishedAt,
            durationMs = (finishedAt - startedAt).coerceAtLeast(0L),
        )
        _recentRuns.update { (listOf(record) + it).take(MAX_RECENT_RUNS) }
    }

    companion object {
        const val ACTION_ARM = "vscreen.arm"
        const val CODE_DISARMED = "DISARMED"
        const val MAX_RECENT_RUNS = 50
        const val MAX_WAKE_EVENTS = 50
        private const val MAX_SUMMARY_CHARS = 180
        private val KIND_REGEX = Regex("^[A-Za-z0-9_.-]{1,32}$")

        private fun sanitizeKind(raw: String): String {
            val clean = raw.trim().lowercase()
            return if (KIND_REGEX.matches(clean)) clean else "wake"
        }
    }
}
