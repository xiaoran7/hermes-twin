package dev.hermeskotlin.ui.schedule

import dev.hermeskotlin.core.schedule.CaptureMode
import dev.hermeskotlin.core.schedule.NotificationTriageEngine
import dev.hermeskotlin.core.schedule.ScheduleRepository
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.storage.KeyValueStore
import dev.hermeskotlin.ui.inbox.Words
import dev.hermeskotlin.ui.resources.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ScheduleViewModelTest {

    private val dispatcher = UnconfinedTestDispatcher()

    @BeforeTest
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun matchCommonNotificationPackagesMatchesOnlyKnownPresetsAndTrimsWhitespace() {
        val installed = listOf(
            AppConsentCandidate("  com.tencent.mm  ", "WeChat"),
            AppConsentCandidate("com.ss.android.lark", "Lark"),
            AppConsentCandidate("com.example.unknown.game", "Unknown Game"),
            AppConsentCandidate("com.tencent.mm", "WeChat Dup"),
            AppConsentCandidate("   ", "Blank"),
        )

        val matched = matchCommonNotificationPackages(installed)

        assertEquals(setOf("com.tencent.mm", "com.ss.android.lark"), matched)
        assertTrue(matched.all { it in COMMON_NOTIFICATION_PRESET_PACKAGES })
    }

    @Test
    fun uiStateIsLoadedStartsFalseUntilInitialRepositoryLoadCompletes() = runTest(dispatcher) {
        val loadGate = CompletableDeferred<Unit>()
        val gatedStore = object : KeyValueStore {
            private val backing = InMemoryKeyValueStore()
            override suspend fun get(key: String): String? {
                loadGate.await()
                return backing.get(key)
            }
            override suspend fun put(key: String, value: String) = backing.put(key, value)
            override suspend fun remove(key: String) = backing.remove(key)
        }
        val repo = ScheduleRepository(gatedStore, clock = { 1_764_135_000_000L })
        val vm = ScheduleViewModel(
            repository = repo,
            triageEngine = NotificationTriageEngine(repo),
            nowMillis = { 1_764_135_000_000L },
            tzOffsetProvider = { 480 },
        )

        assertFalse(vm.uiState.value.isLoaded, "isLoaded must remain false while initial repository.load() is pending.")
        loadGate.complete(Unit)
        assertTrue(vm.uiState.value.isLoaded, "isLoaded must flip to true once repository.load() finishes.")
    }

    @Test
    fun selectCommonAppsOnlyAddsReadPackagesInAllowlistModeAndNeverMutatesAutoOrCloud() = runTest(dispatcher) {
        val repo = ScheduleRepository(InMemoryKeyValueStore(), clock = { 1_764_135_000_000L })
        val vm = ScheduleViewModel(
            repository = repo,
            triageEngine = NotificationTriageEngine(repo),
            nowMillis = { 1_764_135_000_000L },
            tzOffsetProvider = { 480 },
        )
        val installed = listOf(
            AppConsentCandidate("com.tencent.mm", "WeChat"),
            AppConsentCandidate("com.alibaba.android.rimet", "DingTalk"),
            AppConsentCandidate("com.example.noise", "Noise"),
        )

        vm.openSettings()
        vm.selectCommonApps(installed)

        val policyAfterFirst = vm.uiState.value.schedule.policy
        assertEquals(CaptureMode.Allowlist, policyAfterFirst.captureMode)
        assertEquals(setOf("com.tencent.mm", "com.alibaba.android.rimet"), policyAfterFirst.allowedPackages)
        assertTrue(policyAfterFirst.autoEventPackages.isEmpty(), "Preset selection must NEVER enable autoEventPackages.")
        assertFalse(policyAfterFirst.cloudTriageEnabled, "Preset selection must NEVER enable cloudTriageEnabled.")
        val firstNotice = assertIs<Words.Of>(vm.uiState.value.settingsNoticeMessage)
        assertEquals(Res.string.schedule_banner_common_apps_selected, firstNotice.res)
        assertEquals(listOf(2), firstNotice.args)
        assertNull(vm.uiState.value.bannerMessage, "Settings sheet feedback must stay isolated from main screen banner.")

        // Re-running with same apps reports already-selected without mutating split consent.
        vm.selectCommonApps(installed)
        val secondNotice = assertIs<Words.Of>(vm.uiState.value.settingsNoticeMessage)
        assertEquals(Res.string.schedule_banner_common_apps_already_selected, secondNotice.res)
        assertEquals(listOf(2), secondNotice.args)
        assertTrue(vm.uiState.value.schedule.policy.autoEventPackages.isEmpty())
    }

    @Test
    fun selectCommonAppsIsNoOpInCaptureModeAllAndReportsWhenNoneInstalledInAllowlist() = runTest(dispatcher) {
        val repo = ScheduleRepository(InMemoryKeyValueStore(), clock = { 1_764_135_000_000L })
        val vm = ScheduleViewModel(
            repository = repo,
            triageEngine = NotificationTriageEngine(repo),
            nowMillis = { 1_764_135_000_000L },
            tzOffsetProvider = { 480 },
        )

        // In Allowlist with no common apps installed -> reports no-common-apps notice.
        vm.openSettings()
        vm.selectCommonApps(listOf(AppConsentCandidate("com.example.other", "Other")))
        val noneNotice = assertIs<Words.Of>(vm.uiState.value.settingsNoticeMessage)
        assertEquals(Res.string.schedule_banner_no_common_apps, noneNotice.res)
        assertTrue(vm.uiState.value.schedule.policy.allowedPackages.isEmpty())

        // Switch to CaptureMode.All -> selectCommonApps must be a complete no-op.
        vm.dismissSettingsNotice()
        vm.setCaptureMode(CaptureMode.All)
        vm.selectCommonApps(listOf(AppConsentCandidate("com.tencent.mm", "WeChat")))

        val policy = vm.uiState.value.schedule.policy
        assertEquals(CaptureMode.All, policy.captureMode)
        assertTrue(policy.allowedPackages.isEmpty(), "selectCommonApps must not mutate allowedPackages when CaptureMode.All.")
        assertTrue(policy.autoEventPackages.isEmpty())
        assertFalse(policy.cloudTriageEnabled)
        assertNull(vm.uiState.value.settingsNoticeMessage)
    }
}
