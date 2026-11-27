package dev.hermeskotlin.core.schedule

import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SchedulePrivacyAndSyncTest {

    private val tzShanghai = 480
    private val baseNowMs = ScheduleCalendarMath.toEpochMs(2026, 11, 27, 10, 0, tzOffsetMinutes = tzShanghai)

    @Test
    fun localOnlyEventsFromAutoCreatePromoteRescheduleAndLegacyCapturesNeverUploadInSnapshot() = runTest {
        val sentSnapshots = mutableListOf<String>()
        val wire = CommandScheduleCloudTransport(
            deviceIdProvider = { "dev-1" },
            deviceKeyProvider = { "key-1" },
            dispatchScheduleCommand = { cmd ->
                when {
                    cmd.startsWith("snapshot ") -> {
                        sentSnapshots += cmd
                        """{"ok":true,"count":1}"""
                    }
                    cmd.startsWith("proposals ") -> """{"ok":true,"proposals":[]}"""
                    cmd.startsWith("intake ") -> """{"ok":true,"added":1,"rejected":0}"""
                    else -> """{"ok":true}"""
                }
            },
        )
        val repo = ScheduleRepository(InMemoryKeyValueStore()) { baseNowMs }
        val engine = NotificationTriageEngine(repo, wire) { baseNowMs }

        // 1. Capture while cloudTriageEnabled == false -> auto-created & promoted events are stamped localOnly = true.
        repo.setAppCaptureAllowed("com.tencent.mm", true)
        assertTrue(repo.setAppAutoEventAllowed("com.tencent.mm", true))

        val autoPrivateCap = engine.captureNotification(
            packageName = "com.tencent.mm",
            title = "私密日程",
            body = "2026-11-28 14:00 私人看诊",
            postedAtMs = baseNowMs,
            nowEpochMs = baseNowMs,
        )
        val manualPrivateCap = engine.captureNotification(
            packageName = "com.tencent.mm",
            title = "私密备忘",
            body = "抽空办一下证件",
            postedAtMs = baseNowMs + 1_000L,
            nowEpochMs = baseNowMs + 1_000L,
        )
        engine.processLocalQueue(baseNowMs + 2_000L, tzShanghai)
        val promotedPrivate = engine.promoteCaptureToEvent(manualPrivateCap.id, baseNowMs + 3_000L, tzShanghai)
        assertNotNull(promotedPrivate)
        assertTrue(promotedPrivate.localOnly)

        val autoEvent = repo.state.value.events.first { it.sourceCaptureId == autoPrivateCap.id }
        assertTrue(autoEvent.localOnly)

        // 2. Monotonic upsertEvent: attempting to overwrite an existing localOnly event with localOnly=false stays true.
        val upserted = repo.upsertEvent(autoEvent.copy(title = "私密看诊更新", localOnly = false), nowEpochMs = baseNowMs + 4_000L)
        assertTrue(upserted.localOnly)

        // 3. Legacy event with localOnly=false whose sourceCaptureId points to a localOnly capture is also protected.
        val legacyCap = engine.captureNotification(
            packageName = "com.tencent.mm",
            title = "历史私密",
            body = "回头处理",
            postedAtMs = baseNowMs + 5_000L,
            nowEpochMs = baseNowMs + 5_000L,
        )
        assertTrue(legacyCap.localOnly)
        val legacyEvent = repo.upsertEvent(
            ScheduleEvent(
                id = "evt-legacy-local",
                title = "历史私密日程",
                startEpochMs = baseNowMs + 3 * ScheduleCalendarMath.MILLIS_PER_HOUR,
                sourceCaptureId = legacyCap.id,
                localOnly = false,
            ),
            nowEpochMs = baseNowMs + 6_000L,
        )
        assertTrue(legacyEvent.localOnly, "Event linked to a localOnly capture must inherit localOnly=true")

        // 4. Enable cloud triage later, add one consenting cloud event, and reschedule the private event via proposal.
        repo.updatePolicy { it.copy(cloudTriageEnabled = true) }
        val publicEvent = repo.upsertEvent(
            ScheduleEvent(
                id = "evt-public-1",
                title = "公开团队周会",
                startEpochMs = baseNowMs + 4 * ScheduleCalendarMath.MILLIS_PER_HOUR,
                localOnly = false,
            ),
            nowEpochMs = baseNowMs + 7_000L,
        )
        assertFalse(publicEvent.localOnly)

        repo.upsertProposals(
            listOf(
                ScheduleProposal(
                    id = "prop-resched-private",
                    kind = ProposalKind.Reschedule,
                    title = "私密看诊改期",
                    startIso = "2026-11-28T16:00:00+08:00",
                    originalEventId = autoEvent.id,
                    confidence = 0.9,
                    reason = "改到下午",
                    createdAtMs = baseNowMs + 8_000L,
                ),
            ),
            nowEpochMs = baseNowMs + 8_000L,
        )
        engine.decideProposal("prop-resched-private", accept = true, nowEpochMs = baseNowMs + 9_000L, tzOffsetMinutes = tzShanghai)
        val rescheduledPrivate = repo.state.value.events.first { it.id == autoEvent.id }
        assertTrue(rescheduledPrivate.localOnly, "Rescheduling a localOnly event must preserve localOnly=true")

        // 5. Sync with cloud: ONLY evt-public-1 may appear in the snapshot payload.
        val report = engine.syncWithCloud(baseNowMs + 10_000L, tzShanghai)
        assertTrue(report.ok)
        assertEquals(1, sentSnapshots.size)
        val wireSnapshot = sentSnapshots.single()
        assertTrue("evt-public-1" in wireSnapshot)
        assertTrue("公开团队周会" in wireSnapshot)
        assertFalse(autoEvent.id in wireSnapshot)
        assertFalse("私密" in wireSnapshot, "Pre-consent local_only titles/notes must NEVER be sent to cloud")
        assertFalse(promotedPrivate.id in wireSnapshot)
        assertFalse(legacyEvent.id in wireSnapshot)

        // Direct wire transport call also strips any localOnly=true event.
        sentSnapshots.clear()
        wire.syncUpcomingSnapshot(listOf(rescheduledPrivate, publicEvent), tzShanghai)
        assertTrue("evt-public-1" in sentSnapshots.single())
        assertFalse(rescheduledPrivate.id in sentSnapshots.single())
    }
}
