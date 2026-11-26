package dev.hermeskotlin.ui.permissions

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppPermissionsTest {

    @Test
    fun allGrantedSnapshotNeedsNoOnboarding() {
        val snap = AppPermissionsSnapshot(
            postNotifications = true,
            notificationListener = true,
            storageMedia = true,
            exactAlarm = true,
            batteryUnrestricted = true,
        )
        assertTrue(snap.allEssentialGranted)
        assertFalse(snap.missingRuntimeAny)
        assertEquals(0, snap.missingCount)
        assertFalse(snap.shouldPromptOnboarding)
    }

    @Test
    fun missingNotificationsOrStoragePromptsRuntimeRequest() {
        val noNotif = AppPermissionsSnapshot(postNotifications = false)
        assertFalse(noNotif.allEssentialGranted)
        assertTrue(noNotif.missingRuntimeAny)
        assertEquals(1, noNotif.missingCount)
        assertTrue(noNotif.shouldPromptOnboarding)

        val noStorage = AppPermissionsSnapshot(storageMedia = false)
        assertFalse(noStorage.allEssentialGranted)
        assertTrue(noStorage.missingRuntimeAny)
        assertTrue(noStorage.shouldPromptOnboarding)
    }

    @Test
    fun missingListenerOrBatteryPromptsOnboardingWithoutRuntimeFlag() {
        val noListener = AppPermissionsSnapshot(notificationListener = false)
        assertFalse(noListener.allEssentialGranted)
        assertFalse(noListener.missingRuntimeAny)
        assertEquals(1, noListener.missingCount)
        assertTrue(noListener.shouldPromptOnboarding)

        val restrictedBattery = AppPermissionsSnapshot(batteryUnrestricted = false)
        assertTrue(restrictedBattery.allEssentialGranted)
        assertFalse(restrictedBattery.missingRuntimeAny)
        assertTrue(restrictedBattery.shouldPromptOnboarding)
    }
}
