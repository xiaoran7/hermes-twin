package dev.hermeskotlin.android.shizuku

import dev.hermeskotlin.core.vscreen.ShizukuActDsl
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.roundToInt

/** Structured failure from executing a single [ShizukuActDsl.Step]. */
internal data class ShizukuStepFailure(
    val code: String,
    val message: String,
)

/** Minimal interface over [ShizukuDisplayOps] so [ShizukuStepRunner] is cleanly unit-testable on JVM. */
internal interface ShizukuStepOps {
    suspend fun runInputCommand(displayId: Int, vararg subArgs: String): ShizukuExecOutput
    fun inputFailureCode(res: ShizukuExecOutput): String
    suspend fun executeTypeText(displayId: Int, text: String): TypeTextOutcome
}

/**
 * Executes individual parsed [ShizukuActDsl.Step] commands via [ShizukuStepOps],
 * enforcing `displayId`-scoped UI tree cache lookups, invalidating cached UI state
 * after every UI-mutating step (`tap`, `swipe`, `scroll`, `type`, `key`), and failing
 * fast with `STALE_ELEMENT` if a subsequent step in the same batch uses `tap #N`.
 */
internal class ShizukuStepRunner(
    private val ops: ShizukuStepOps,
) {
    suspend fun executeStep(
        step: ShizukuActDsl.Step,
        stepNum: Int,
        displayId: Int,
        modeLabel: String,
        screenW: Int,
        screenH: Int,
        stepLogs: MutableList<JsonObject>,
        cachedScreen: () -> ParsedUiScreen?,
        observeFreshTree: suspend () -> ParsedUiScreen,
        invalidateScreen: () -> Unit,
        uiMutatedInBatch: Boolean = false,
        onUiMutated: () -> Unit = {},
    ): ShizukuStepFailure? = when (step) {
        is ShizukuActDsl.Step.TapPoint -> {
            val res = ops.runInputCommand(displayId, "tap", step.x.toString(), step.y.toString())
            invalidateScreen()
            onUiMutated()
            val failCode = if (res.ok) null else ops.inputFailureCode(res)
            recordStep(stepLogs, stepNum, step.raw, res.ok, x = step.x, y = step.y, code = failCode)
            if (res.ok) null else ShizukuStepFailure(failCode ?: ShizukuDisplayOps.CODE_INPUT_FAILED, "tap failed: ${res.stderr.ifBlank { res.stdout }}")
        }
        is ShizukuActDsl.Step.TapElementId -> {
            if (uiMutatedInBatch) {
                recordStep(stepLogs, stepNum, step.raw, ok = false, code = CODE_STALE_ELEMENT)
                ShizukuStepFailure(
                    CODE_STALE_ELEMENT,
                    "Screen changed after an earlier action in this batch; observe again or tap by visible label.",
                )
            } else {
                val current = cachedScreen() ?: observeFreshTree()
                val target = current.findById(step.elementId)
                if (target == null) {
                    recordStep(stepLogs, stepNum, step.raw, ok = false, code = "NOT_FOUND")
                    val hint = if (displayId != 0) " (virtual display is visual-only; use tap x y)" else ""
                    ShizukuStepFailure("NOT_FOUND", "Element #${step.elementId} not found on display #$displayId ($modeLabel)$hint.")
                } else {
                    val res = ops.runInputCommand(displayId, "tap", target.centerX.toString(), target.centerY.toString())
                    invalidateScreen()
                    onUiMutated()
                    val failCode = if (res.ok) null else ops.inputFailureCode(res)
                    recordStep(stepLogs, stepNum, step.raw, res.ok, x = target.centerX, y = target.centerY, code = failCode)
                    if (res.ok) null else ShizukuStepFailure(failCode ?: ShizukuDisplayOps.CODE_INPUT_FAILED, "tap #${step.elementId} failed: ${res.stderr}")
                }
            }
        }
        is ShizukuActDsl.Step.TapText -> {
            val target = cachedScreen()?.findByText(step.query)
                ?: observeFreshTree().findByText(step.query)
            if (target == null) {
                recordStep(stepLogs, stepNum, step.raw, ok = false, code = "NOT_FOUND")
                val hint = if (displayId != 0) " (virtual display is visual-only; use tap x y)" else ""
                ShizukuStepFailure("NOT_FOUND", "UI element matching \"${step.query}\" was not found on display #$displayId ($modeLabel)$hint.")
            } else {
                val res = ops.runInputCommand(displayId, "tap", target.centerX.toString(), target.centerY.toString())
                invalidateScreen()
                onUiMutated()
                val failCode = if (res.ok) null else ops.inputFailureCode(res)
                recordStep(stepLogs, stepNum, step.raw, res.ok, x = target.centerX, y = target.centerY, code = failCode)
                if (res.ok) null else ShizukuStepFailure(failCode ?: ShizukuDisplayOps.CODE_INPUT_FAILED, "tap \"${step.query}\" failed: ${res.stderr}")
            }
        }
        is ShizukuActDsl.Step.Swipe -> {
            val res = ops.runInputCommand(
                displayId, "swipe",
                step.x1.toString(), step.y1.toString(),
                step.x2.toString(), step.y2.toString(),
                step.durationMs.toString(),
            )
            invalidateScreen()
            onUiMutated()
            val failCode = if (res.ok) null else ops.inputFailureCode(res)
            recordStep(stepLogs, stepNum, step.raw, res.ok, code = failCode)
            if (res.ok) null else ShizukuStepFailure(failCode ?: ShizukuDisplayOps.CODE_INPUT_FAILED, "swipe failed: ${res.stderr}")
        }
        is ShizukuActDsl.Step.Scroll -> {
            val (x1, y1, x2, y2) = when (step.direction) {
                ShizukuActDsl.ScrollDirection.DOWN -> listOf(screenW / 2, (screenH * 0.75f).roundToInt(), screenW / 2, (screenH * 0.25f).roundToInt())
                ShizukuActDsl.ScrollDirection.UP -> listOf(screenW / 2, (screenH * 0.25f).roundToInt(), screenW / 2, (screenH * 0.75f).roundToInt())
                ShizukuActDsl.ScrollDirection.LEFT -> listOf((screenW * 0.80f).roundToInt(), screenH / 2, (screenW * 0.20f).roundToInt(), screenH / 2)
                ShizukuActDsl.ScrollDirection.RIGHT -> listOf((screenW * 0.20f).roundToInt(), screenH / 2, (screenW * 0.80f).roundToInt(), screenH / 2)
            }
            val res = ops.runInputCommand(displayId, "swipe", x1.toString(), y1.toString(), x2.toString(), y2.toString(), "340")
            invalidateScreen()
            onUiMutated()
            val failCode = if (res.ok) null else ops.inputFailureCode(res)
            recordStep(stepLogs, stepNum, step.raw, res.ok, code = failCode)
            if (res.ok) null else ShizukuStepFailure(failCode ?: ShizukuDisplayOps.CODE_INPUT_FAILED, "scroll ${step.direction} failed: ${res.stderr}")
        }
        is ShizukuActDsl.Step.TypeText -> {
            val outcome = ops.executeTypeText(displayId, step.text)
            invalidateScreen()
            onUiMutated()
            recordStep(stepLogs, stepNum, step.raw, outcome.ok, code = outcome.code)
            if (outcome.ok) null else ShizukuStepFailure(outcome.code ?: ShizukuDisplayOps.CODE_INPUT_FAILED, outcome.message)
        }
        is ShizukuActDsl.Step.Key -> {
            val res = ops.runInputCommand(displayId, "keyevent", step.keyCode.toString())
            invalidateScreen()
            onUiMutated()
            val failCode = if (res.ok) null else ops.inputFailureCode(res)
            recordStep(stepLogs, stepNum, step.raw, res.ok, code = failCode)
            if (res.ok) null else ShizukuStepFailure(failCode ?: ShizukuDisplayOps.CODE_INPUT_FAILED, "key ${step.name} failed: ${res.stderr}")
        }
        is ShizukuActDsl.Step.Wait -> {
            delay(step.durationMs)
            recordStep(stepLogs, stepNum, step.raw, ok = true)
            null
        }
    }

    companion object {
        const val CODE_STALE_ELEMENT = "STALE_ELEMENT"
    }

    private fun recordStep(
        logs: MutableList<JsonObject>,
        stepNum: Int,
        rawStep: String,
        ok: Boolean,
        x: Int? = null,
        y: Int? = null,
        code: String? = null,
    ) {
        logs.add(buildJsonObject {
            put("n", stepNum)
            put("step", rawStep)
            put("status", if (ok) "ok" else "failed")
            if (x != null) put("x", x)
            if (y != null) put("y", y)
            if (code != null) put("code", code)
        })
    }
}
