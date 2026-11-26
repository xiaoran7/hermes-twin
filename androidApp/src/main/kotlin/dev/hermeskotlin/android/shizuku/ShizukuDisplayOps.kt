package dev.hermeskotlin.android.shizuku

import android.os.Build
import android.util.Log
import dev.hermeskotlin.core.vscreen.ShizukuActDsl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/** Result of capturing both the UI hierarchy snapshot and optional bounded JPEG screenshot. */
internal data class ShizukuObservation(
    val parsed: ParsedUiScreen,
    val screenJson: JsonObject,
    val screenshotBase64: String?,
)

/** Outcome of attempting to launch an activity onto the managed [ShizukuVirtualDisplay]. */
internal sealed interface VirtualDisplayLaunchResult {
    data class Success(val displayId: Int) : VirtualDisplayLaunchResult
    data class Failed(val reason: String) : VirtualDisplayLaunchResult
}

/** Outcome of entering text via direct ASCII `input text` or verified clipboard paste. */
internal data class TypeTextOutcome(
    val ok: Boolean,
    val code: String? = null,
    val message: String = "",
)

/**
 * Display-scoped privileged automation operations used by [ShizukuScreenExecutor]:
 * - Shared `am start` error/warning parsing for both Main Screen and VirtualDisplay launches.
 * - VirtualDisplay launch with `-W --activity-multiple-task --display <id>` and placement verification.
 * - Strict display-isolated `input` injection (NEVER silently falls back VirtualDisplay coordinates onto Display 0).
 * - Privileged Unicode/CJK typing via verified `setClipboardText` readback + best-effort snapshot/restore.
 * - Display-0 gzipped UI tree capture vs honest visual-only VirtualDisplay observation.
 */
internal class ShizukuDisplayOps(
    private val manager: ShizukuManager,
    private val virtualDisplay: ShizukuVirtualDisplay,
    private val device: ShizukuDeviceHelper,
) {
    /** Launches [component] on the main display (Display 0); returns an error message or null on success. */
    suspend fun launchOnMainDisplay(component: String): String? {
        val exec = manager.exec(
            argv = listOf("am", "start", "-W", "-n", component),
            timeoutMs = AM_START_TIMEOUT_MS,
            idempotent = false,
        )
        if (exec.binderError != null) {
            return exec.stderr.ifBlank { exec.binderError }
        }
        if (exec.timedOut) {
            return "Timed out launching activity on main display."
        }
        return isAmStartError(
            stdout = exec.stdout,
            stderr = exec.stderr,
            exitCode = exec.exitCode,
            rejectActivityNotStartedWarning = false,
        )
    }

    /**
     * Launches [component] onto the managed [VirtualDisplay] with `-W --activity-multiple-task --display <id>`
     * and verifies placement via `dumpsys window displays` (plus frame check). Tears down the VirtualDisplay
     * cleanly whenever launch or placement fails so callers can fall back honestly to Display 0.
     */
    suspend fun launchOnVirtualDisplay(
        packageName: String,
        component: String,
    ): VirtualDisplayLaunchResult {
        val vdId = virtualDisplay.ensureDisplay()
        if (vdId == null || vdId <= 0) {
            manager.setVirtualDisplayId(null)
            return VirtualDisplayLaunchResult.Failed("virtual_display_creation_failed")
        }
        manager.setVirtualDisplayId(vdId)

        val exec = manager.exec(
            argv = listOf(
                "am",
                "start",
                "-W",
                "--activity-multiple-task",
                "--display",
                vdId.toString(),
                "-n",
                component,
            ),
            timeoutMs = AM_START_TIMEOUT_MS,
            idempotent = false,
        )
        val launchError = when {
            exec.binderError != null -> exec.stderr.ifBlank { exec.binderError }
            exec.timedOut -> "am_start_timeout"
            else -> isAmStartError(
                stdout = exec.stdout,
                stderr = exec.stderr,
                exitCode = exec.exitCode,
                rejectActivityNotStartedWarning = true,
            )
        }
        if (launchError != null) {
            safeLogInfo("VirtualDisplay launch rejected ($launchError); tearing down display #$vdId")
            teardownVirtualDisplay()
            return VirtualDisplayLaunchResult.Failed(launchError)
        }

        delay(VD_PLACEMENT_VERIFY_MS)
        val placementError = verifyVirtualDisplayPlacement(vdId, packageName)
        if (placementError != null) {
            safeLogInfo("VirtualDisplay placement check failed ($placementError); tearing down display #$vdId")
            teardownVirtualDisplay()
            return VirtualDisplayLaunchResult.Failed(placementError)
        }
        return VirtualDisplayLaunchResult.Success(vdId)
    }

    /**
     * Injects an `input` subcommand on [displayId].
     * NEVER silently falls back a non-zero VirtualDisplay command onto Display 0: if `input -d <vdId>`
     * fails or is unsupported, returns a structured failure with `binderError = VIRTUAL_DISPLAY_INPUT_FAILED`.
     */
    suspend fun runInputCommand(displayId: Int, vararg subArgs: String): ShizukuExecOutput {
        if (displayId > 0) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                return ShizukuExecOutput(
                    exitCode = -1,
                    stderr = "Android 10+ (API 29) is required for input injection on virtual display #$displayId.",
                    binderError = CODE_VD_INPUT_FAILED,
                )
            }
            val argv = buildList(subArgs.size + 3) {
                add("input")
                add("-d")
                add(displayId.toString())
                addAll(subArgs)
            }
            val res = manager.exec(argv, timeoutMs = INPUT_TIMEOUT_MS, idempotent = false)
            if (res.ok) return res
            val detail = res.stderr.ifBlank { res.stdout }.ifBlank { "input -d $displayId failed (exit=${res.exitCode})." }
            return ShizukuExecOutput(
                exitCode = res.exitCode,
                stdout = res.stdout,
                stderr = detail,
                timedOut = res.timedOut,
                binderError = CODE_VD_INPUT_FAILED,
            )
        }
        val argv = buildList(subArgs.size + 1) {
            add("input")
            addAll(subArgs)
        }
        return manager.exec(argv, timeoutMs = INPUT_TIMEOUT_MS, idempotent = false)
    }

    /** Maps a failed [runInputCommand] result to the exact error code (`VIRTUAL_DISPLAY_INPUT_FAILED` vs `INPUT_FAILED`). */
    fun inputFailureCode(res: ShizukuExecOutput): String =
        if (res.binderError == CODE_VD_INPUT_FAILED) CODE_VD_INPUT_FAILED else CODE_INPUT_FAILED

    /**
     * Enters [text] on [displayId]:
     * - Safe plain ASCII uses `input text` directly.
     * - Unicode/CJK/whitespace text snapshots previous clipboard (best-effort), writes via privileged
     *   [ShizukuManager.setClipboardText] (or verified [ShizukuDeviceHelper.setClipboardText] fallback),
     *   refuses to fire `KEYCODE_PASTE` unless readback verified, and restores previous clipboard after 250ms.
     */
    suspend fun executeTypeText(displayId: Int, text: String): TypeTextOutcome {
        if (ShizukuActDsl.isDirectAsciiInputSafe(text)) {
            val res = runInputCommand(displayId, "text", text)
            return if (res.ok) {
                TypeTextOutcome(ok = true)
            } else {
                TypeTextOutcome(
                    ok = false,
                    code = inputFailureCode(res),
                    message = "Direct text input failed: ${res.stderr.ifBlank { res.stdout }}",
                )
            }
        }

        val previousClipboard = device.getClipboardText()
        val stagedPrivileged = manager.setClipboardText(text)
        val stagedVerified = stagedPrivileged || device.setClipboardText(text)
        if (!stagedVerified) {
            return TypeTextOutcome(
                ok = false,
                code = CODE_INPUT_FAILED,
                message = "Could not verify clipboard write for Unicode/CJK text (OEM clipboard restriction); paste skipped to avoid pasting stale clipboard content.",
            )
        }

        delay(CLIPBOARD_SETTLE_MS)
        val pasteRes = runInputCommand(displayId, "keyevent", KEYCODE_PASTE.toString())
        if (pasteRes.ok) {
            delay(CLIPBOARD_RESTORE_DELAY_MS)
            if (previousClipboard != null) {
                runCatching {
                    if (!manager.setClipboardText(previousClipboard)) {
                        device.setClipboardText(previousClipboard)
                    }
                }
            }
            return TypeTextOutcome(ok = true)
        }
        return TypeTextOutcome(
            ok = false,
            code = inputFailureCode(pasteRes),
            message = "Paste keyevent failed after clipboard staging: ${pasteRes.stderr.ifBlank { pasteRes.stdout }}",
        )
    }

    /**
     * Reads UI hierarchy metadata for [displayId]:
     * - Display 0: calls PID-scoped gzipped [ShizukuManager.dumpUiXml].
     * - Non-zero VirtualDisplay: NEVER runs Display-0 `uiautomator dump`; returns honest visual-only metadata.
     */
    suspend fun observeTree(
        displayId: Int,
        modeLabel: String,
        activePackage: String,
        activeComponent: String,
    ): ParsedUiScreen {
        val (w, h) = device.displayDimensions(displayId, virtualDisplay)
        if (displayId != 0) {
            return ParsedUiScreen(
                packageName = activePackage,
                activity = activeComponent,
                width = w,
                height = h,
                displayId = displayId,
                mode = modeLabel,
                elements = emptyList(),
                totalElements = 0,
                uiTreeNote = NOTE_VD_VISUAL_ONLY,
            )
        }

        val dump = manager.dumpUiXml(0)
        if (!dump.ok) {
            return ParsedUiScreen(
                packageName = activePackage,
                activity = activeComponent,
                width = w,
                height = h,
                displayId = 0,
                mode = modeLabel,
                elements = emptyList(),
                totalElements = 0,
                uiTreeNote = "ui_dump_error:${dump.error ?: "unknown"}",
            )
        }
        return ShizukuUiTreeParser.parse(
            xml = dump.xml,
            width = w,
            height = h,
            displayId = 0,
            mode = modeLabel,
            fallbackPackage = activePackage,
            fallbackActivity = activeComponent,
        )
    }

    /**
     * Captures a bounded Base64 JPEG screenshot for [displayId]:
     * - VirtualDisplay (`displayId > 0`): reads ONLY from [ShizukuVirtualDisplay.captureJpeg] (with static-frame
     *   cache) and NEVER falls back to `manager.screencap(vdId)`.
     * - Main Display (`displayId == 0`): reads from [ShizukuManager.screencap].
     */
    suspend fun captureScreenshotBase64(displayId: Int): String? = withContext(Dispatchers.IO) {
        val rawBytes = if (displayId > 0) {
            virtualDisplay.captureJpeg(
                quality = ShizukuDeviceHelper.DEFAULT_JPEG_QUALITY,
                maxEdge = ShizukuDeviceHelper.MAX_SHOT_EDGE_PX,
            ) ?: return@withContext null
        } else {
            manager.screencap(0)
        }
        device.encodeBoundedScreenshot(rawBytes)
    }

    /** Captures both [observeTree] and optional [captureScreenshotBase64]. */
    suspend fun captureObservation(
        displayId: Int,
        modeLabel: String,
        activePackage: String,
        activeComponent: String,
        fetchScreenshot: Boolean,
    ): ShizukuObservation {
        val parsed = observeTree(displayId, modeLabel, activePackage, activeComponent)
        val shotB64 = if (fetchScreenshot) captureScreenshotBase64(displayId) else null
        return ShizukuObservation(parsed = parsed, screenJson = parsed.toJson(), screenshotBase64 = shotB64)
    }

    private suspend fun verifyVirtualDisplayPlacement(vdId: Int, packageName: String): String? {
        val dumpsys = manager.exec(
            argv = listOf("dumpsys", "window", "displays"),
            timeoutMs = DUMPSYS_TIMEOUT_MS,
            idempotent = true,
        )
        if (dumpsys.ok && dumpsys.stdout.isNotBlank()) {
            val vdSection = extractDisplaySection(dumpsys.stdout, vdId)
            val mainSection = extractDisplaySection(dumpsys.stdout, 0)
            if (vdSection.contains(packageName)) {
                return null
            }
            val focusedOnMain = mainSection.lineSequence().any { line ->
                (line.contains("mCurrentFocus") || line.contains("mFocusedApp")) &&
                    line.contains(packageName)
            }
            if (focusedOnMain) {
                return "app_bounced_to_main_display"
            }
            if (vdSection.isNotBlank()) {
                return "virtual_display_placement_unverified"
            }
        }
        // Fallback check when OEM dumpsys format omits standard headers: verify the VD rendered a frame.
        val hasFrame = withContext(Dispatchers.IO) {
            virtualDisplay.captureJpeg(
                quality = ShizukuDeviceHelper.DEFAULT_JPEG_QUALITY,
                maxEdge = ShizukuDeviceHelper.MAX_SHOT_EDGE_PX,
            ) != null
        }
        return if (hasFrame) null else "virtual_display_no_frame"
    }

    private fun extractDisplaySection(dumpsysOutput: String, targetDisplayId: Int): String {
        val lines = dumpsysOutput.lines()
        val startPattern = Regex("""\b(?:mDisplayId=$targetDisplayId|Display\s*#$targetDisplayId)\b""")
        val anyDisplayPattern = Regex("""^\s*Display(?:\s*#\d+|\s*:\s*mDisplayId=\d+)""")
        val out = StringBuilder()
        var collecting = false
        for (line in lines) {
            if (!collecting) {
                if (startPattern.containsMatchIn(line)) {
                    collecting = true
                    out.append(line).append('\n')
                }
            } else {
                if (anyDisplayPattern.containsMatchIn(line) && !startPattern.containsMatchIn(line)) {
                    break
                }
                out.append(line).append('\n')
            }
        }
        return out.toString()
    }

    private fun teardownVirtualDisplay() {
        virtualDisplay.release()
        manager.setVirtualDisplayId(null)
    }

    private fun safeLogInfo(message: String) {
        runCatching { Log.i(TAG, message) }
    }

    companion object {
        private const val TAG = "ShizukuDisplayOps"
        const val NOTE_VD_VISUAL_ONLY = "virtual_display_visual_only"
        const val CODE_VD_INPUT_FAILED = "VIRTUAL_DISPLAY_INPUT_FAILED"
        const val CODE_INPUT_FAILED = "INPUT_FAILED"
        const val AM_START_TIMEOUT_MS = 12_000L
        private const val INPUT_TIMEOUT_MS = 10_000L
        private const val DUMPSYS_TIMEOUT_MS = 6_000L
        private const val VD_PLACEMENT_VERIFY_MS = 400L
        private const val CLIPBOARD_SETTLE_MS = 120L
        private const val CLIPBOARD_RESTORE_DELAY_MS = 250L
        private const val KEYCODE_PASTE = 279

        /**
         * Shared parser for `am start` stdout/stderr/exitCode.
         * Detects non-zero exit codes as well as AOSP `Error:`, `Exception`, `Permission Denial`,
         * `unable to resolve`, `does not exist`, and (optionally on VirtualDisplay) `Warning: Activity not started`.
         */
        fun isAmStartError(
            stdout: String,
            stderr: String,
            exitCode: Int,
            rejectActivityNotStartedWarning: Boolean = false,
        ): String? {
            if (exitCode != 0) {
                return stderr.ifBlank { stdout }.trim().take(240)
                    .ifBlank { "am start exited with code $exitCode" }
            }
            val combined = buildString {
                if (stderr.isNotBlank()) append(stderr).append('\n')
                if (stdout.isNotBlank()) append(stdout)
            }
            val patterns = if (rejectActivityNotStartedWarning) {
                AM_ERROR_PATTERNS + AM_NOT_STARTED_WARNING
            } else {
                AM_ERROR_PATTERNS
            }
            for (pattern in patterns) {
                if (combined.contains(pattern, ignoreCase = true)) {
                    return combined.lineSequence()
                        .firstOrNull { it.contains(pattern, ignoreCase = true) }
                        ?.trim()
                        ?.take(240)
                        ?: pattern
                }
            }
            return null
        }

        private const val AM_NOT_STARTED_WARNING = "Warning: Activity not started"
        private val AM_ERROR_PATTERNS = listOf(
            "Error:",
            "Error type",
            "Exception",
            "Permission Denial",
            "unable to resolve",
            "does not exist",
        )
    }
}
