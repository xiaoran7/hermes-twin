package dev.hermeskotlin.android.shizuku

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ShizukuDisplayOpsTest {
    @Test
    fun verifiesExactPackageFocusOnTheRequestedDisplay() {
        val dump = """
            Display: mDisplayId=0
              mCurrentFocus=Window{abc u0 com.example.editor/.Main}
            Display: mDisplayId=17 (organized)
              mCurrentFocus=null
              mFocusedApp=ActivityRecord{def u0 com.example.editor/.Document t99}
        """.trimIndent()

        assertNull(ShizukuDisplayOps.displayPlacementError(dump, 17, "com.example.editor"))
        assertNull(ShizukuDisplayOps.displayPlacementError(dump, 0, "com.example.editor"))
    }

    @Test
    fun rejectsAStaleTaskAndFocusOnTheMainDisplay() {
        val dump = """
            Display #17
              Task{abc com.example.editor/.Main}
              mCurrentFocus=Window{def u0 com.example.editor.beta/.Main}
              mFocusedApp=null
            Display #0
              mCurrentFocus=Window{ghi u0 com.example.editor/.Main}
        """.trimIndent()

        assertEquals("app_bounced_to_main_display", ShizukuDisplayOps.displayPlacementError(dump, 17, "com.example.editor"))
    }

    @Test
    fun ignoresDisplayIdsOutsideOfHeaders() {
        val dump = """
            Display: mDisplayId=0
              task.mDisplayId=17
              mCurrentFocus=Window{abc u0 com.example.editor.beta/.Main}
              mFocusedApp=null
        """.trimIndent()

        assertEquals("virtual_display_placement_unverified", ShizukuDisplayOps.displayPlacementError(dump, 17, "com.example.editor"))
        assertEquals("main_display_placement_unverified", ShizukuDisplayOps.displayPlacementError(dump, 0, "com.example.editor"))
    }
}
