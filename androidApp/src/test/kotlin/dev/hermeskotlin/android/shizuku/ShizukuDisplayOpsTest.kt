package dev.hermeskotlin.android.shizuku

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
}
