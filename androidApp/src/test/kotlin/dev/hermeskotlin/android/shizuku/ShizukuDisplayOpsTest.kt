package dev.hermeskotlin.android.shizuku

import dev.hermeskotlin.core.vscreen.ShizukuActDsl
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ShizukuDisplayOpsTest {
    @Test
    fun verifiesResumedActivityOnTheRequestedDisplay() {
        val dump = """
            Display #0 (activities from top to bottom):
              topResumedActivity=ActivityRecord{abc u0 com.example.editor/.Main t9}
            Display #17 (activities from top to bottom):
              * Task{abb #99 type=standard U=0 visible=true visibleRequested=true}
                topResumedActivity=ActivityRecord{def u0 com.example.editor/.Document t99}
                Resumed: ActivityRecord{def u0 com.example.editor/.Document t99}
        """.trimIndent()

        assertNull(ShizukuDisplayOps.displayPlacementError(dump, 17, "com.example.editor"))
        assertNull(ShizukuDisplayOps.displayPlacementError(dump, 0, "com.example.editor"))
    }

    @Test
    fun rejectsAStaleTaskAndDetectsMainDisplayLaunch() {
        val dump = """
            Display #17
              Task{abc com.example.editor/.Main}
              Resumed: ActivityRecord{def u0 com.example.editor.beta/.Main t22}
            Display #0
              mResumedActivity: ActivityRecord{ghi u0 com.example.editor/.Main t23}
        """.trimIndent()

        assertEquals("app_bounced_to_main_display", ShizukuDisplayOps.displayPlacementError(dump, 17, "com.example.editor"))
    }

    @Test
    fun ignoresDisplayIdsOutsideOfHeadersAndTheGlobalResumeSummary() {
        val dump = """
            Display: mDisplayId=0
              task.mDisplayId=17
              topResumedActivity=ActivityRecord{abc u0 com.example.editor.beta/.Main t23}
            Display #17
              * Hist #0: ActivityRecord{def u0 com.example.editor/.Main t24}
              ResumedActivity: ActivityRecord{def u0 com.example.editor/.Main t24}
        """.trimIndent()

        assertEquals("virtual_display_placement_unverified", ShizukuDisplayOps.displayPlacementError(dump, 17, "com.example.editor"))
        assertEquals("main_display_placement_unverified", ShizukuDisplayOps.displayPlacementError(dump, 0, "com.example.editor"))
    }

    @Test
    fun clipsPartiallyVisibleBoundsAndDropsOffscreenNodes() {
        assertNull(ShizukuUiTreeParser.intersectBounds(-1080, 100, 0, 300, 1080, 2400))
        assertNull(ShizukuUiTreeParser.intersectBounds(1080, 100, 2160, 300, 1080, 2400))
        assertArrayEquals(
            intArrayOf(0, 200, 140, 400),
            ShizukuUiTreeParser.intersectBounds(-300, 200, 140, 400, 1080, 2400),
        )
    }

    @Test
    fun rejectsTapElementIdAfterEarlierUiMutationInSameBatch() = runBlocking {
        val fakeOps = object : ShizukuStepOps {
            override suspend fun runInputCommand(displayId: Int, vararg subArgs: String): ShizukuExecOutput =
                ShizukuExecOutput(exitCode = 0, stdout = "", stderr = "", timedOut = false)
            override fun inputFailureCode(res: ShizukuExecOutput): String = ShizukuDisplayOps.CODE_INPUT_FAILED
            override suspend fun executeTypeText(displayId: Int, text: String): TypeTextOutcome =
                TypeTextOutcome(ok = true)
        }
        val runner = ShizukuStepRunner(fakeOps)
        val screen = ParsedUiScreen(
            packageName = "com.example.app",
            activity = ".Main",
            width = 1080,
            height = 2400,
            displayId = 0,
            mode = "main_screen",
            elements = listOf(
                ParsedUiElement(1, "Username", "", "EditText", "com.example.app", true, true, false, false, 100, 200, 900, 300),
                ParsedUiElement(2, "Submit", "", "Button", "com.example.app", true, false, false, false, 100, 400, 900, 500),
            ),
            totalElements = 2,
        )
        val logs = mutableListOf<JsonObject>()
        var mutated = false

        val first = runner.executeStep(
            step = ShizukuActDsl.Step.TapElementId(1, "tap #1"),
            stepNum = 1,
            displayId = 0,
            modeLabel = "main_screen",
            screenW = 1080,
            screenH = 2400,
            stepLogs = logs,
            cachedScreen = { screen },
            observeFreshTree = { screen },
            invalidateScreen = {},
            uiMutatedInBatch = mutated,
            onUiMutated = { mutated = true },
        )
        assertNull(first)

        val second = runner.executeStep(
            step = ShizukuActDsl.Step.TapElementId(2, "tap #2"),
            stepNum = 2,
            displayId = 0,
            modeLabel = "main_screen",
            screenW = 1080,
            screenH = 2400,
            stepLogs = logs,
            cachedScreen = { null },
            observeFreshTree = { screen },
            invalidateScreen = {},
            uiMutatedInBatch = mutated,
            onUiMutated = { mutated = true },
        )
        assertEquals(ShizukuStepRunner.CODE_STALE_ELEMENT, second?.code)
    }
}
