package dev.hermeskotlin.android.shizuku

import android.content.Context
import dev.hermeskotlin.android.BuildConfig
import dev.hermeskotlin.core.vscreen.NativeShizukuBridge
import dev.hermeskotlin.core.vscreen.NativeShizukuState
import dev.hermeskotlin.core.vscreen.NoOpNativeShizukuBridge
import dev.hermeskotlin.core.vscreen.ShizukuActDsl
import dev.hermeskotlin.core.vscreen.ShizukuDisplayMode
import dev.hermeskotlin.core.vscreen.VScreenController
import dev.hermeskotlin.core.vscreen.VScreenRunResult
import dev.hermeskotlin.core.vscreen.VScreenStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicLong

/**
 * Built-in Android screen automation engine backed by [ShizukuManager], [ShizukuVirtualDisplay],
 * [ShizukuDisplayOps], [ShizukuStepRunner], [ShizukuUiTreeParser], and [ShizukuDeviceHelper].
 *
 * Implements [NativeShizukuBridge] to execute all commands sent by Hermes Cloud (`phone_screen_launch`,
 * `phone_screen_act`, `phone_screen_observe`) directly inside Hermes Twin without external apps.
 */
class ShizukuScreenExecutor(
    context: Context,
    private val manager: ShizukuManager,
    private val virtualDisplay: ShizukuVirtualDisplay = ShizukuVirtualDisplay(context),
    private val clockMs: () -> Long = System::currentTimeMillis,
) : NativeShizukuBridge {

    private data class CachedUiScreen(
        val screen: ParsedUiScreen,
        val capturedAtMs: Long,
    )

    private val device = ShizukuDeviceHelper(context)
    private val ops = ShizukuDisplayOps(manager, virtualDisplay, device)
    private val stepRunner = ShizukuStepRunner(ops)

    override val state: StateFlow<NativeShizukuState> = manager.state

    private val execMutex = Mutex()
    private val generation = AtomicLong(0L)

    @Volatile
    private var activeDisplayId: Int? = null

    @Volatile
    private var activePackage: String = ""

    @Volatile
    private var activeComponent: String = ""

    @Volatile
    private var lastScreen: CachedUiScreen? = null

    override fun refreshState() {
        manager.refreshState()
        manager.setVirtualDisplayId(virtualDisplay.currentDisplayId())
    }

    override fun requestPermission(): Boolean = manager.requestPermission()

    override suspend fun probeStatus(): VScreenStatus {
        val checkedAt = clockMs()
        val st = manager.refreshState()
        val displayId = virtualDisplay.currentDisplayId()
        manager.setVirtualDisplayId(displayId)

        if (!st.binderAlive) {
            return VScreenStatus(
                reachable = false,
                ready = false,
                endpointUrl = NoOpNativeShizukuBridge.NATIVE_ENDPOINT,
                appVersion = BuildConfig.VERSION_NAME,
                privilege = "NONE",
                connection = "SHIZUKU_NOT_RUNNING",
                blockingReasons = listOf("Shizuku service is not running"),
                error = st.lastError,
                checkedAtMillis = checkedAt,
            )
        }
        if (!st.permissionGranted) {
            return VScreenStatus(
                reachable = true,
                ready = false,
                endpointUrl = NoOpNativeShizukuBridge.NATIVE_ENDPOINT,
                appVersion = BuildConfig.VERSION_NAME,
                privilege = privilegeLabel(st.shizukuUid),
                connection = "PERMISSION_REQUIRED",
                blockingReasons = listOf("Shizuku permission not granted"),
                error = st.lastError,
                checkedAtMillis = checkedAt,
            )
        }
        // Passive probe when not bound yet: avoid eagerly spawning a privileged uid=2000 process on idle status checks.
        if (!st.serviceBound) {
            return VScreenStatus(
                reachable = true,
                ready = true,
                endpointUrl = NoOpNativeShizukuBridge.NATIVE_ENDPOINT,
                appVersion = BuildConfig.VERSION_NAME,
                privilege = privilegeLabel(st.shizukuUid),
                connection = "SHIZUKU_STANDBY",
                accessibilityConnected = false,
                displayId = displayId,
                currentApp = activePackage.takeIf { it.isNotBlank() },
                blockingReasons = emptyList(),
                error = null,
                checkedAtMillis = checkedAt,
            )
        }

        val bound = manager.getService() != null
        val fresh = manager.state.value
        return VScreenStatus(
            reachable = true,
            ready = bound,
            endpointUrl = NoOpNativeShizukuBridge.NATIVE_ENDPOINT,
            appVersion = BuildConfig.VERSION_NAME,
            privilege = privilegeLabel(fresh.shizukuUid),
            connection = if (bound) "SHIZUKU_NATIVE_READY" else "SERVICE_BIND_FAILED",
            accessibilityConnected = false,
            displayId = displayId,
            currentApp = activePackage.takeIf { it.isNotBlank() },
            blockingReasons = if (bound) emptyList() else listOf(fresh.lastError ?: "UserService bind failed"),
            error = if (bound) null else fresh.lastError,
            checkedAtMillis = checkedAt,
        )
    }

    /**
     * Disarm / mode-switch / kill-switch entry point: bumps [generation], clears cached screen & session state,
     * releases [virtualDisplay], and unconditionally unbinds `:shizuku_shell` so no idle uid=2000 process leaks.
     */
    override suspend fun releaseVirtualDisplay() {
        resetLocalStateAndVirtualDisplay()
        manager.forceUnbindOnKill()
    }

    override suspend fun run(
        args: List<String>,
        session: String,
        displayMode: ShizukuDisplayMode,
        fetchScreenshot: Boolean,
    ): VScreenRunResult = execMutex.withLock {
        val verb = args.firstOrNull()?.trim()?.lowercase().orEmpty()
        if (verb.isEmpty()) {
            return@withLock fatalResult("INVALID_ARGS", "Command args must not be empty.", session)
        }

        when (verb) {
            "status" -> handleStatus(session)
            "apps" -> handleApps(session)
            "stop", "done", "release" -> handleStop(session)
            "events", "keep" -> handleEmptyWatchers(verb, session)
            "ask" -> handleAsk(args, session)
            "sound" -> handleSound(session)
            "launch" -> handleLaunch(args, session, displayMode, fetchScreenshot)
            "look" -> handleLook(session, displayMode, fetchScreenshot)
            "act" -> handleAct(args, session, displayMode, fetchScreenshot)
            "handoff" -> handleHandoff(args, session, fetchScreenshot)
            else -> fatalResult("INVALID_ARGS", "Unsupported native Shizuku command: $verb", session)
        }
    }

    private fun resetLocalStateAndVirtualDisplay() {
        generation.incrementAndGet()
        lastScreen = null
        activeDisplayId = null
        activePackage = ""
        activeComponent = ""
        virtualDisplay.release()
        manager.setVirtualDisplayId(null)
    }

    private suspend fun handleStatus(session: String): VScreenRunResult {
        val status = probeStatus()
        val payload = buildJsonObject {
            put("ready", status.ready)
            put("privilege", status.privilege ?: "NONE")
            put("connection", status.connection ?: "UNKNOWN")
            put("host", "native-shizuku")
            status.displayId?.let { put("display_id", it) }
            status.currentApp?.let { put("current_app", it) }
            if (status.blockingReasons.isNotEmpty()) {
                put("blocking_reasons", JsonArray(status.blockingReasons.map(::JsonPrimitive)))
            }
            status.error?.let { put("error", it) }
        }
        val summary = if (status.ready) {
            "Native Shizuku ready (${status.privilege})."
        } else {
            status.error ?: status.blockingReasons.firstOrNull() ?: "Native Shizuku is not ready."
        }
        return VScreenRunResult(
            ok = true,
            recoverable = false,
            exitCode = 0,
            code = "OK",
            transportError = false,
            rawOutput = summary,
            session = session,
            rawPayload = payload,
        )
    }

    private suspend fun handleApps(session: String): VScreenRunResult = withContext(Dispatchers.IO) {
        val installed = device.listLaunchableApps().take(MAX_APPS_RETURNED)
        val appsJson = JsonArray(
            installed.map { app ->
                buildJsonObject {
                    put("name", app.label)
                    put("package", app.packageName)
                }
            },
        )
        VScreenRunResult(
            ok = true,
            code = "OK",
            rawOutput = "Found ${installed.size} launchable apps.",
            session = session,
            rawPayload = buildJsonObject { put("apps", appsJson) },
        )
    }

    private fun handleStop(session: String): VScreenRunResult {
        resetLocalStateAndVirtualDisplay()
        return VScreenRunResult(
            ok = true,
            code = "OK",
            rawOutput = "Screen automation session stopped and virtual display released.",
            session = session,
        )
    }

    private fun handleEmptyWatchers(verb: String, session: String): VScreenRunResult {
        val payload = buildJsonObject {
            put("events", JsonArray(emptyList()))
            put("keeps", JsonArray(emptyList()))
        }
        return VScreenRunResult(
            ok = true,
            code = "OK",
            rawOutput = if (verb == "events") "No pending wake events." else "No active background watchers.",
            session = session,
            rawPayload = payload,
        )
    }

    private fun handleAsk(args: List<String>, session: String): VScreenRunResult {
        val prompt = args.drop(1).joinToString(" ").trim()
            .ifBlank { "User input or confirmation is required to continue." }
        return VScreenRunResult(
            ok = true,
            recoverable = false,
            code = "OK",
            next = "ask_user",
            rawOutput = prompt,
            session = session,
            rawPayload = buildJsonObject {
                put("handoff", "ask_user")
                put("message", prompt)
            },
        )
    }

    private fun handleSound(session: String): VScreenRunResult =
        VScreenRunResult(
            ok = false,
            recoverable = true,
            exitCode = 1,
            code = "UNSUPPORTED_ACTION",
            next = "look",
            rawOutput = "Action 'sound' is not supported by the built-in Shizuku engine.",
            session = session,
        )

    private suspend fun handleLaunch(
        args: List<String>,
        session: String,
        displayMode: ShizukuDisplayMode,
        fetchScreenshot: Boolean,
    ): VScreenRunResult {
        ensureShizukuReady(session)?.let { return it }
        val appQuery = extractPositionalArg(args)
        if (appQuery.isNullOrBlank()) {
            return fatalResult("INVALID_ARGS", "App name or package is required for launch.", session)
        }

        val resolved = withContext(Dispatchers.IO) { device.resolveApp(appQuery) }
            ?: return VScreenRunResult(
                ok = false,
                recoverable = true,
                exitCode = 1,
                code = "NOT_FOUND",
                next = "look",
                rawOutput = "Installed app matching '$appQuery' was not found. Call observe(action='apps') to list apps.",
                session = session,
            )

        val component = "${resolved.packageName}/${resolved.activityName}"
        if (!COMPONENT_REGEX.matches(component)) {
            return fatalResult("INVALID_ARGS", "Resolved component name failed validation.", session)
        }

        val startGen = generation.get()
        lastScreen = null

        val (targetDisplayId, usedMode) = if (displayMode == ShizukuDisplayMode.VIRTUAL_DISPLAY) {
            activeDisplayId = null
            when (val vdOutcome = ops.launchOnVirtualDisplay(resolved.packageName, component)) {
                is VirtualDisplayLaunchResult.Success -> vdOutcome.displayId to MODE_VIRTUAL_DISPLAY
                is VirtualDisplayLaunchResult.Failed -> return launchFailedResult(resolved.label, vdOutcome.reason, session)
            }
        } else {
            val handoffPackage = resolved.packageName.takeIf { virtualDisplay.currentDisplayId() != null }
            val mainErr = ops.launchOnMainDisplay(component, handoffPackage)
            if (mainErr != null) {
                return launchFailedResult(resolved.label, mainErr, session)
            }
            virtualDisplay.release()
            manager.setVirtualDisplayId(null)
            0 to MODE_MAIN_SCREEN
        }

        if (generation.get() != startGen) return disarmedRecoverableResult(session)

        activeDisplayId = targetDisplayId.takeIf { it > 0 }
        activePackage = resolved.packageName
        activeComponent = component

        delay(LAUNCH_SETTLE_MS)
        if (generation.get() != startGen) return disarmedRecoverableResult(session)

        val obs = observeAndCache(targetDisplayId, usedMode, fetchScreenshot, startGen)
        if (generation.get() != startGen) return disarmedRecoverableResult(session)
        if (!isAvailable(targetDisplayId)) return virtualDisplayUnavailable(session)
        return VScreenRunResult(
            ok = true,
            code = "OK",
            screen = obs.screenJson,
            screenshotBase64 = obs.screenshotBase64,
            screenshotMime = obs.screenshotBase64?.let { MIME_JPEG },
            rawOutput = "Launched ${resolved.label} (${resolved.packageName}) on display #$targetDisplayId ($usedMode).",
            session = session,
            rawPayload = buildJsonObject { put("screen", obs.screenJson) },
        )
    }

    private suspend fun handleLook(
        session: String,
        displayMode: ShizukuDisplayMode,
        fetchScreenshot: Boolean,
    ): VScreenRunResult {
        ensureShizukuReady(session)?.let { return it }
        val startGen = generation.get()
        val (displayId, modeLabel) = resolveEffectiveDisplay(displayMode) ?: return virtualDisplayUnavailable(session)
        val obs = observeAndCache(displayId, modeLabel, fetchScreenshot, startGen)
        if (generation.get() != startGen) return disarmedRecoverableResult(session)
        if (!isAvailable(displayId)) return virtualDisplayUnavailable(session)
        if (displayId > 0 && fetchScreenshot && obs.screenshotBase64 == null) {
            return VScreenRunResult(
                ok = false,
                recoverable = true,
                exitCode = 1,
                code = "VIRTUAL_DISPLAY_FRAME_UNAVAILABLE",
                next = "look",
                screen = obs.screenJson,
                rawOutput = "The virtual display has not provided a frame yet. Observe it again.",
                session = session,
            )
        }
        return VScreenRunResult(
            ok = true,
            code = "OK",
            screen = obs.screenJson,
            screenshotBase64 = obs.screenshotBase64,
            screenshotMime = obs.screenshotBase64?.let { MIME_JPEG },
            rawOutput = "Captured display #$displayId (${obs.parsed.elements.size} UI elements).",
            session = session,
            rawPayload = buildJsonObject { put("screen", obs.screenJson) },
        )
    }

    private suspend fun handleAct(
        args: List<String>,
        session: String,
        displayMode: ShizukuDisplayMode,
        fetchScreenshot: Boolean,
    ): VScreenRunResult {
        ensureShizukuReady(session)?.let { return it }
        val startGen = generation.get()
        val fast = args.any { it == "--fast" }
        val parsedDsl = ShizukuActDsl.parse(extractPositionalArg(args).orEmpty())
        val (displayId, modeLabel) = resolveEffectiveDisplay(displayMode) ?: return virtualDisplayUnavailable(session)

        if (parsedDsl is ShizukuActDsl.ParseResult.Error) {
            val obs = observeAndCache(displayId, modeLabel, fetchScreenshot, startGen)
            if (generation.get() != startGen) return disarmedRecoverableResult(session)
            if (!isAvailable(displayId)) return virtualDisplayUnavailable(session)
            return VScreenRunResult(
                ok = false,
                recoverable = true,
                exitCode = 1,
                code = "STEP_MISSED",
                next = "look",
                screen = obs.screenJson,
                screenshotBase64 = obs.screenshotBase64,
                screenshotMime = obs.screenshotBase64?.let { MIME_JPEG },
                rawOutput = "Invalid act DSL at step ${parsedDsl.lineNumber}: ${parsedDsl.message}",
                session = session,
                rawPayload = buildJsonObject { put("screen", obs.screenJson) },
            )
        }

        val steps = (parsedDsl as ShizukuActDsl.ParseResult.Ok).steps
        val stepLogs = mutableListOf<JsonObject>()
        val (screenW, screenH) = device.displayDimensions(displayId, virtualDisplay)

        for ((index, step) in steps.withIndex()) {
            if (generation.get() != startGen) {
                return disarmedRecoverableResult(session)
            }
            val failure = stepRunner.executeStep(
                step = step,
                stepNum = index + 1,
                displayId = displayId,
                modeLabel = modeLabel,
                screenW = screenW,
                screenH = screenH,
                stepLogs = stepLogs,
                cachedScreen = { cachedScreenFor(displayId) },
                observeFreshTree = { observeTreeAndCache(displayId, modeLabel, startGen) },
                invalidateScreen = { lastScreen = null },
            )
            if (generation.get() != startGen) {
                return disarmedRecoverableResult(session)
            }
            if (failure != null) {
                val obs = observeAndCache(displayId, modeLabel, fetchScreenshot, startGen)
                if (generation.get() != startGen) return disarmedRecoverableResult(session)
                val payload = buildJsonObject {
                    put("screen", obs.screenJson)
                    put("steps", JsonArray(stepLogs))
                }
                return VScreenRunResult(
                    ok = false,
                    recoverable = true,
                    exitCode = 1,
                    code = failure.code,
                    next = "look",
                    screen = obs.screenJson,
                    screenshotBase64 = obs.screenshotBase64,
                    screenshotMime = obs.screenshotBase64?.let { MIME_JPEG },
                    rawOutput = failure.message,
                    session = session,
                    rawPayload = payload,
                )
            }
        }

        delay(if (fast) ACT_FAST_SETTLE_MS else ACT_SETTLE_MS)
        if (generation.get() != startGen) {
            return disarmedRecoverableResult(session)
        }
        val obs = observeAndCache(displayId, modeLabel, fetchScreenshot, startGen)
        if (generation.get() != startGen) return disarmedRecoverableResult(session)
        if (!isAvailable(displayId)) return virtualDisplayUnavailable(session)
        val payload = buildJsonObject {
            put("screen", obs.screenJson)
            put("steps", JsonArray(stepLogs))
        }
        return VScreenRunResult(
            ok = true,
            code = "OK",
            screen = obs.screenJson,
            screenshotBase64 = obs.screenshotBase64,
            screenshotMime = obs.screenshotBase64?.let { MIME_JPEG },
            rawOutput = "Completed ${steps.size} step(s) on display #$displayId.",
            session = session,
            rawPayload = payload,
        )
    }

    private suspend fun handleHandoff(
        args: List<String>,
        session: String,
        fetchScreenshot: Boolean,
    ): VScreenRunResult {
        ensureShizukuReady(session)?.let { return it }
        val direction = args.getOrNull(1)?.trim()?.lowercase().orEmpty().ifBlank { "out" }
        lastScreen = null

        return when (direction) {
            "in" -> handleHandoffIn(args, session, fetchScreenshot)
            "out" -> handleHandoffOut(session, fetchScreenshot)
            else -> VScreenRunResult(
                ok = false,
                recoverable = true,
                exitCode = 1,
                code = "HANDOFF_UNSUPPORTED",
                next = "look",
                rawOutput = "Handoff direction '$direction' is not supported by built-in Shizuku.",
                session = session,
                rawPayload = buildJsonObject { put("handoff", direction) },
            )
        }
    }

    private suspend fun handleHandoffIn(
        args: List<String>,
        session: String,
        fetchScreenshot: Boolean,
    ): VScreenRunResult {
        val startGen = generation.get()
        val requestedApp = args.getOrNull(2)?.trim()?.takeIf(String::isNotEmpty)
        val existingVd = virtualDisplay.currentDisplayId()
        if (requestedApp == null && existingVd != null && existingVd > 0 && activeDisplayId == existingVd) {
            val obs = observeAndCache(existingVd, MODE_VIRTUAL_DISPLAY, fetchScreenshot, startGen)
            if (generation.get() != startGen) return disarmedRecoverableResult(session)
            if (!isAvailable(existingVd)) return virtualDisplayUnavailable(session)
            return VScreenRunResult(
                ok = true,
                code = "OK",
                screen = obs.screenJson,
                screenshotBase64 = obs.screenshotBase64,
                screenshotMime = obs.screenshotBase64?.let { MIME_JPEG },
                rawOutput = "Session is already active on virtual display #$existingVd.",
                session = session,
                rawPayload = buildJsonObject {
                    put("screen", obs.screenJson)
                    put("handoff", "in")
                },
            )
        }

        val targetQuery = requestedApp ?: activePackage.takeIf { it.isNotBlank() }
        val resolved = targetQuery?.let { withContext(Dispatchers.IO) { device.resolveApp(it) } }
        val targetPkg = resolved?.packageName ?: activePackage.takeIf { requestedApp == null }.orEmpty()
        val targetComp = resolved?.let { "${it.packageName}/${it.activityName}" }
            ?: activeComponent.takeIf { requestedApp == null }.orEmpty()
        if (targetPkg.isBlank() || targetComp.isBlank() || !COMPONENT_REGEX.matches(targetComp)) {
            return VScreenRunResult(
                ok = false,
                recoverable = true,
                exitCode = 1,
                code = "HANDOFF_UNSUPPORTED",
                next = "look",
                rawOutput = "No launchable app was found for the virtual display handoff.",
                session = session,
                rawPayload = buildJsonObject { put("handoff", "in") },
            )
        }

        return when (val vdOutcome = ops.launchOnVirtualDisplay(targetPkg, targetComp)) {
            is VirtualDisplayLaunchResult.Success -> {
                if (generation.get() != startGen) return disarmedRecoverableResult(session)
                activeDisplayId = vdOutcome.displayId
                activePackage = targetPkg
                activeComponent = targetComp
                delay(ACT_SETTLE_MS)
                if (generation.get() != startGen) return disarmedRecoverableResult(session)
                val obs = observeAndCache(vdOutcome.displayId, MODE_VIRTUAL_DISPLAY, fetchScreenshot, startGen)
                if (generation.get() != startGen) return disarmedRecoverableResult(session)
                if (!isAvailable(vdOutcome.displayId)) return virtualDisplayUnavailable(session)
                VScreenRunResult(
                    ok = true,
                    code = "OK",
                    screen = obs.screenJson,
                    screenshotBase64 = obs.screenshotBase64,
                    screenshotMime = obs.screenshotBase64?.let { MIME_JPEG },
                    rawOutput = "Opened $targetPkg on virtual display #${vdOutcome.displayId}.",
                    session = session,
                    rawPayload = buildJsonObject {
                        put("screen", obs.screenJson)
                        put("handoff", "in")
                    },
                )
            }
            is VirtualDisplayLaunchResult.Failed -> VScreenRunResult(
                ok = false,
                recoverable = true,
                exitCode = 1,
                code = "HANDOFF_UNSUPPORTED",
                next = "launch",
                rawOutput = "Virtual display could not host $targetPkg (${vdOutcome.reason}).",
                session = session,
                rawPayload = buildJsonObject {
                    put("handoff", "in")
                    put("fallback_reason", vdOutcome.reason)
                },
            )
        }
    }

    private suspend fun handleHandoffOut(
        session: String,
        fetchScreenshot: Boolean,
    ): VScreenRunResult {
        val startGen = generation.get()
        val component = activeComponent
        val packageName = activePackage
        val error = if (component.isBlank() || packageName.isBlank()) {
            "No active app to open on the main screen."
        } else {
            ops.launchOnMainDisplay(component, packageName)
        }
        if (generation.get() != startGen) return disarmedRecoverableResult(session)
        if (error != null) {
            return VScreenRunResult(
                ok = false,
                recoverable = true,
                exitCode = 1,
                code = "HANDOFF_UNSUPPORTED",
                next = "look",
                rawOutput = error,
                session = session,
            )
        }
        virtualDisplay.release()
        manager.setVirtualDisplayId(null)
        activeDisplayId = null
        delay(ACT_SETTLE_MS)
        if (generation.get() != startGen) return disarmedRecoverableResult(session)
        val obs = observeAndCache(0, MODE_MAIN_SCREEN, fetchScreenshot, startGen)
        if (generation.get() != startGen) return disarmedRecoverableResult(session)
        return VScreenRunResult(
            ok = true,
            code = "OK",
            screen = obs.screenJson,
            screenshotBase64 = obs.screenshotBase64,
            screenshotMime = obs.screenshotBase64?.let { MIME_JPEG },
            rawOutput = "Handed off to main display and released virtual display.",
            session = session,
            rawPayload = buildJsonObject {
                put("screen", obs.screenJson)
                put("handoff", "out")
            },
        )
    }

    private fun cachedScreenFor(displayId: Int): ParsedUiScreen? =
        lastScreen?.takeIf {
            it.screen.displayId == displayId && (clockMs() - it.capturedAtMs) in 0L..SCREEN_CACHE_TTL_MS
        }?.screen

    private suspend fun observeTreeAndCache(displayId: Int, modeLabel: String, expectedGen: Long): ParsedUiScreen {
        val parsed = ops.observeTree(displayId, modeLabel, activePackage, activeComponent)
        if (generation.get() == expectedGen) {
            lastScreen = CachedUiScreen(parsed, clockMs())
        }
        return parsed
    }

    private suspend fun observeAndCache(
        displayId: Int,
        modeLabel: String,
        fetchScreenshot: Boolean,
        expectedGen: Long,
    ): ShizukuObservation {
        val obs = ops.captureObservation(displayId, modeLabel, activePackage, activeComponent, fetchScreenshot)
        if (generation.get() == expectedGen) {
            lastScreen = CachedUiScreen(obs.parsed, clockMs())
        }
        return obs
    }

    private fun resolveEffectiveDisplay(displayMode: ShizukuDisplayMode): Pair<Int, String>? =
        when (displayMode) {
            ShizukuDisplayMode.MAIN_SCREEN -> 0 to MODE_MAIN_SCREEN
            ShizukuDisplayMode.VIRTUAL_DISPLAY -> {
                val target = activeDisplayId
                if (target != null && target > 0 && isAvailable(target)) target to MODE_VIRTUAL_DISPLAY else null
            }
        }

    private fun isAvailable(displayId: Int): Boolean = displayId == 0 || virtualDisplay.currentDisplayId() == displayId

    private fun virtualDisplayUnavailable(session: String): VScreenRunResult =
        VScreenRunResult(
            ok = false,
            recoverable = true,
            exitCode = 1,
            code = "VIRTUAL_DISPLAY_UNAVAILABLE",
            next = "launch",
            rawOutput = "The virtual display is unavailable. Launch an app to open it.",
            session = session,
        )

    private suspend fun ensureShizukuReady(session: String): VScreenRunResult? {
        val st = manager.refreshState()
        if (!st.binderAlive) {
            return fatalResult("NOT_CONNECTED", st.lastError ?: "Shizuku service is not running.", session)
        }
        if (!st.permissionGranted) {
            return fatalResult("UNAUTHORIZED", st.lastError ?: "Shizuku permission has not been granted.", session)
        }
        if (manager.getService() == null) {
            return fatalResult("NOT_READY", manager.state.value.lastError ?: "Failed to bind Shizuku UserService.", session)
        }
        return null
    }

    private fun launchFailedResult(appLabel: String, error: String, session: String): VScreenRunResult =
        VScreenRunResult(
            ok = false,
            recoverable = true,
            exitCode = 1,
            code = "LAUNCH_FAILED",
            next = "look",
            rawOutput = "Failed to launch $appLabel: $error",
            session = session,
        )

    private fun disarmedRecoverableResult(session: String): VScreenRunResult =
        VScreenRunResult(
            ok = false,
            recoverable = true,
            exitCode = 1,
            code = VScreenController.CODE_DISARMED,
            next = "ask_user",
            rawOutput = "Action aborted because phone screen control was disarmed.",
            session = session,
        )

    private fun extractPositionalArg(args: List<String>): String? {
        var i = 1
        while (i < args.size) {
            val token = args[i]
            if (token in VALUE_FLAGS) {
                i += 2
                continue
            }
            if (token.startsWith("--")) {
                i++
                continue
            }
            return token
        }
        return null
    }

    private fun fatalResult(code: String, detail: String, session: String): VScreenRunResult =
        VScreenRunResult(
            ok = false,
            recoverable = false,
            exitCode = 1,
            code = code,
            transportError = true,
            rawOutput = detail,
            session = session,
        )

    private fun privilegeLabel(uid: Int): String = when (uid) {
        0 -> "SHIZUKU_ROOT"
        2000 -> "SHIZUKU_ADB"
        else -> if (uid >= 0) "SHIZUKU_UID_$uid" else "SHIZUKU"
    }

    companion object {
        private const val MODE_VIRTUAL_DISPLAY = "virtual_display"
        private const val MODE_MAIN_SCREEN = "main_screen"
        private const val MIME_JPEG = "image/jpeg"
        private const val MAX_APPS_RETURNED = 120
        private const val LAUNCH_SETTLE_MS = 1_200L
        private const val ACT_SETTLE_MS = 500L
        private const val ACT_FAST_SETTLE_MS = 150L
        private const val SCREEN_CACHE_TTL_MS = 15_000L

        private val COMPONENT_REGEX = Regex("^[A-Za-z0-9_.$]+/[A-Za-z0-9_.$]+$")
        private val VALUE_FLAGS = setOf("--title", "--stop", "--keep", "--for", "--detail", "--last", "--wait")
    }
}
