package dev.hermeskotlin.ui.schedule

import dev.hermeskotlin.core.schedule.CaptureMode
import dev.hermeskotlin.core.schedule.NoOpScheduleCloudTransport
import dev.hermeskotlin.core.schedule.NotificationTriageEngine
import dev.hermeskotlin.core.schedule.ScheduleCalendarMath
import dev.hermeskotlin.core.schedule.ScheduleDrainSummary
import dev.hermeskotlin.core.schedule.ScheduleEvent
import dev.hermeskotlin.core.schedule.ScheduleRepository
import dev.hermeskotlin.core.schedule.ScheduleSpoolDrainer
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

    @Test
    fun syncNowSurfacesCloudFailureBannerHonestlyAndRefreshesClock() = runTest(dispatcher) {
        var now = ScheduleCalendarMath.toEpochMs(2026, 11, 27, 23, 50, tzOffsetMinutes = 480)
        val repo = ScheduleRepository(InMemoryKeyValueStore(), clock = { now })
        repo.updatePolicy { it.copy(cloudTriageEnabled = true) }

        // 1. Direct NoOpScheduleSpoolDrainer + offline NoOpScheduleCloudTransport -> must report sync_failed, not false success.
        val vmOffline = ScheduleViewModel(
            repository = repo,
            triageEngine = NotificationTriageEngine(repo, NoOpScheduleCloudTransport, clock = { now }),
            nowMillis = { now },
            tzOffsetProvider = { 480 },
        )
        now += 15 * ScheduleCalendarMath.MILLIS_PER_MINUTE // Crosses midnight to 2026-11-28 00:05
        vmOffline.syncNow()

        assertEquals(now, vmOffline.uiState.value.nowEpochMs, "syncNow must refresh nowEpochMs")
        val failedBanner = assertIs<Words.Of>(vmOffline.uiState.value.bannerMessage)
        assertEquals(Res.string.schedule_banner_sync_failed, failedBanner.res)

        // 2. Spool drainer reporting failed cloud sync also surfaces schedule_banner_sync_failed.
        val failingDrainer = object : ScheduleSpoolDrainer {
            override suspend fun drainNow(triggerCloudSync: Boolean?, tzOffsetMinutes: Int): Int = 2
            override suspend fun drainAndSyncNow(
                triggerCloudSync: Boolean?,
                tzOffsetMinutes: Int,
            ): ScheduleDrainSummary = ScheduleDrainSummary(
                drainedFiles = 2,
                cloudSyncAttempted = true,
                cloudSyncSucceeded = false,
                cloudSyncError = "gateway timeout",
            )
        }
        val vmDrainer = ScheduleViewModel(
            repository = repo,
            triageEngine = NotificationTriageEngine(repo, NoOpScheduleCloudTransport, clock = { now }),
            spoolDrainer = failingDrainer,
            nowMillis = { now },
            tzOffsetProvider = { 480 },
        )
        vmDrainer.syncNow()
        val drainerBanner = assertIs<Words.Of>(vmDrainer.uiState.value.bannerMessage)
        assertEquals(Res.string.schedule_banner_sync_failed, drainerBanner.res)
        assertEquals(listOf("gateway timeout"), drainerBanner.args)
    }

    @Test
    fun activeEventsKeepsOngoingCrossMidnightEventUntilEndEpochMsPassesCutoff() = runTest(dispatcher) {
        val tz = 480
        var now = ScheduleCalendarMath.toEpochMs(2026, 11, 27, 23, 30, tzOffsetMinutes = tz)
        val repo = ScheduleRepository(InMemoryKeyValueStore(), clock = { now })
        val overnight = ScheduleEvent(
            id = "evt-overnight",
            title = "跨午夜航班",
            startEpochMs = ScheduleCalendarMath.toEpochMs(2026, 11, 27, 23, 0, tzOffsetMinutes = tz),
            endEpochMs = ScheduleCalendarMath.toEpochMs(2026, 11, 28, 1, 30, tzOffsetMinutes = tz),
        )
        val finishedYesterday = ScheduleEvent(
            id = "evt-yesterday",
            title = "昨日会议",
            startEpochMs = ScheduleCalendarMath.toEpochMs(2026, 11, 27, 15, 0, tzOffsetMinutes = tz),
            endEpochMs = ScheduleCalendarMath.toEpochMs(2026, 11, 27, 16, 0, tzOffsetMinutes = tz),
        )
        repo.upsertEvent(overnight, nowEpochMs = now)
        repo.upsertEvent(finishedYesterday, nowEpochMs = now)

        val vm = ScheduleViewModel(
            repository = repo,
            triageEngine = NotificationTriageEngine(repo, clock = { now }),
            nowMillis = { now },
            tzOffsetProvider = { tz },
        )
        assertEquals(listOf("evt-yesterday", "evt-overnight"), vm.uiState.value.activeEvents.map { it.id })

        // Roll past midnight to 2026-11-28 00:15 -> overnight event (ends 01:30 today) MUST stay visible!
        now = ScheduleCalendarMath.toEpochMs(2026, 11, 28, 0, 15, tzOffsetMinutes = tz)
        vm.refreshClock()
        assertEquals(listOf("evt-overnight"), vm.uiState.value.activeEvents.map { it.id })
    }
}
