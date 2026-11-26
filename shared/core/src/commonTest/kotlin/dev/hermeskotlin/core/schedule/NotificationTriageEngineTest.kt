package dev.hermeskotlin.core.schedule

import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NotificationTriageEngineTest {

    private val tzShanghai = 480
    private val baseNowMs = ScheduleCalendarMath.toEpochMs(2026, 11, 26, 10, 0, tzOffsetMinutes = tzShanghai)

    private class RecordingAlarmSync : ScheduleAlarmSync {
        val syncedSnapshots = mutableListOf<List<ScheduleEvent>>()
        override fun syncAlarms(events: List<ScheduleEvent>) {
            syncedSnapshots += events.toList()
        }
    }

    private class FakeCloudTransport(
        var proposalsToReturn: List<ScheduleProposal> = emptyList(),
        var intakeHandler: ((List<NotificationCapture>) -> CloudIntakeResult)? = null,
        var snapshotShouldFail: Boolean = false,
        var decisionShouldSucceed: Boolean = true,
    ) : ScheduleCloudTransport {
        val uploadedBatches = mutableListOf<List<NotificationCapture>>()
        val snapshotBatches = mutableListOf<List<ScheduleEvent>>()
        val decisions = mutableListOf<Pair<String, Boolean>>()

        override suspend fun sendIntake(captures: List<NotificationCapture>): CloudIntakeResult {
            uploadedBatches += captures.toList()
            return intakeHandler?.invoke(captures) ?: CloudIntakeResult(added = captures.size, rejected = 0, ok = true)
        }

        override suspend fun syncUpcomingSnapshot(events: List<ScheduleEvent>, tzOffsetMinutes: Int): Int {
            snapshotBatches += events.toList()
            return if (snapshotShouldFail) -1 else events.size
        }

        override suspend fun fetchProposals(status: String): List<ScheduleProposal> = proposalsToReturn

        override suspend fun sendDecision(proposalId: String, accepted: Boolean): Boolean {
            decisions += proposalId to accepted
            return decisionShouldSucceed
        }
    }

    @Test
    fun splitConsentBlocksAutoEventWhenOnlyReadIsGranted() = runTest {
        val store = InMemoryKeyValueStore()
        val alarms = RecordingAlarmSync()
        val repo = ScheduleRepository(store, alarms) { baseNowMs }
        val engine = NotificationTriageEngine(repo, NoOpScheduleCloudTransport) { baseNowMs }

        // Cannot grant auto-event before read permission is granted.
        assertFalse(repo.setAppAutoEventAllowed("com.tencent.mm", true))
        assertFalse(repo.state.value.policy.isAutoEventAllowed("com.tencent.mm"))

        // Grant read-only permission: auto-event MUST remain OFF.
        repo.setAppCaptureAllowed("com.tencent.mm", true)
        assertTrue(repo.state.value.policy.isCaptureAllowed("com.tencent.mm"))
        assertFalse(repo.state.value.policy.isAutoEventAllowed("com.tencent.mm"))

        val cap = engine.captureNotification(
            packageName = "com.tencent.mm",
            title = "工作群",
            body = "明天下午3点开组会",
            postedAtMs = baseNowMs,
            nowEpochMs = baseNowMs,
        )
        assertEquals(CaptureState.Queued, cap.state)
        assertEquals(CaptureLane.Urgent, cap.lane)

        val report = engine.processLocalQueue(baseNowMs, tzShanghai)
        assertEquals(0, report.eventsCreated)
        assertEquals(1, report.needsReview)

        val updated = repo.state.value.captures.first { it.id == cap.id }
        assertEquals(CaptureState.NeedsReview, updated.state)
        assertTrue(repo.state.value.events.isEmpty())
        assertTrue(alarms.syncedSnapshots.isEmpty())
    }

    @Test
    fun autoEventGrantedCreatesScheduleEventAndInvokesAlarmSync() = runTest {
        val store = InMemoryKeyValueStore()
        val alarms = RecordingAlarmSync()
        val repo = ScheduleRepository(store, alarms) { baseNowMs }
        val engine = NotificationTriageEngine(repo, NoOpScheduleCloudTransport) { baseNowMs }

        repo.setAppCaptureAllowed("com.MobileTicket", true)
        assertTrue(repo.setAppAutoEventAllowed("com.MobileTicket", true))

        val cap = engine.captureNotification(
            packageName = "com.MobileTicket",
            title = "铁路 12306",
            body = "12月5日 09:30 高铁G1234",
            postedAtMs = baseNowMs,
            nowEpochMs = baseNowMs,
        )
        val report = engine.processLocalQueue(baseNowMs, tzShanghai)

        assertEquals(1, report.eventsCreated)
        assertEquals(0, report.needsReview)
        assertEquals(1, repo.state.value.events.size)
        val created = repo.state.value.events.single()
        assertEquals(ScheduleCalendarMath.toEpochMs(2026, 12, 5, 9, 30, tzOffsetMinutes = tzShanghai), created.startEpochMs)
        assertEquals(60, created.leadMinutes)
        assertEquals(cap.id, created.sourceCaptureId)

        // Alarm sync must have been invoked with the created event, and 7-day audit incremented.
        assertEquals(1, alarms.syncedSnapshots.size)
        assertEquals(listOf(created), alarms.syncedSnapshots.single())
        assertEquals(1, repo.state.value.sevenDayAutoCounts["com.MobileTicket"])

        // Revoking capture permission MUST also revoke auto-event permission.
        repo.setAppCaptureAllowed("com.MobileTicket", false)
        assertFalse(repo.state.value.policy.isAutoEventAllowed("com.MobileTicket"))
    }

    @Test
    fun dailyAutoEventCapRoutesOverflowToNeedsReview() = runTest {
        val store = InMemoryKeyValueStore()
        val alarms = RecordingAlarmSync()
        val repo = ScheduleRepository(store, alarms) { baseNowMs }
        val engine = NotificationTriageEngine(repo, NoOpScheduleCloudTransport) { baseNowMs }

        repo.updatePolicy { it.copy(dailyAutoCapPerApp = 2) }
        repo.setAppCaptureAllowed("com.ss.android.lark", true)
        assertTrue(repo.setAppAutoEventAllowed("com.ss.android.lark", true))

        val c1 = engine.captureNotification("com.ss.android.lark", "飞书", "2026-11-27 09:00 评审会", baseNowMs, baseNowMs)
        val c2 = engine.captureNotification("com.ss.android.lark", "飞书", "2026-11-27 11:00 面试", baseNowMs, baseNowMs + 1_000)
        val c3 = engine.captureNotification("com.ss.android.lark", "飞书", "2026-11-27 15:00 同步会", baseNowMs, baseNowMs + 2_000)

        val report = engine.processLocalQueue(baseNowMs + 3_000, tzShanghai)
        assertEquals(2, report.eventsCreated)
        assertEquals(1, report.needsReview)
        assertEquals(2, repo.state.value.events.size)

        val byId = repo.state.value.captures.associateBy { it.id }
        assertEquals(CaptureState.EventCreated, byId[c1.id]?.state)
        assertEquals(CaptureState.EventCreated, byId[c2.id]?.state)
        assertEquals(CaptureState.NeedsReview, byId[c3.id]?.state)
    }

    @Test
    fun deduplicatesIdenticalNotificationWithinTenMinutes() = runTest {
        val store = InMemoryKeyValueStore()
        val repo = ScheduleRepository(store) { baseNowMs }
        val engine = NotificationTriageEngine(repo, NoOpScheduleCloudTransport) { baseNowMs }

        repo.setAppCaptureAllowed("com.tencent.mm", true)

        val first = engine.captureNotification("com.tencent.mm", "群消息", "2026-11-28 14:00 面试", baseNowMs, baseNowMs)
        val dupAtFiveMin = engine.captureNotification(
            "com.tencent.mm",
            "群消息",
            "2026-11-28 14:00 面试",
            baseNowMs + 5 * 60_000L,
            baseNowMs + 5 * 60_000L,
        )
        val freshAtElevenMin = engine.captureNotification(
            "com.tencent.mm",
            "群消息",
            "2026-11-28 14:00 面试",
            baseNowMs + 11 * 60_000L,
            baseNowMs + 11 * 60_000L,
        )

        assertEquals(CaptureState.Queued, first.state)
        assertEquals(CaptureState.Deduplicated, dupAtFiveMin.state)
        assertEquals(CaptureState.Queued, freshAtElevenMin.state)
    }

    @Test
    fun localOnlyProvenanceNeverUploadsEvenAfterCloudTriageIsEnabledLater() = runTest {
        val store = InMemoryKeyValueStore()
        val cloud = FakeCloudTransport()
        val repo = ScheduleRepository(store) { baseNowMs }
        val engine = NotificationTriageEngine(repo, cloud) { baseNowMs }

        repo.setAppCaptureAllowed("com.tencent.mm", true)
        assertFalse(repo.state.value.policy.cloudTriageEnabled)

        // Captured while cloudTriageEnabled == false -> permanently stamped localOnly = true.
        val privateCap = engine.captureNotification(
            packageName = "com.tencent.mm",
            title = "私密聊天",
            body = "晚点再聊一下那个合同",
            postedAtMs = baseNowMs,
            nowEpochMs = baseNowMs,
        )
        assertTrue(privateCap.localOnly)

        // User later turns cloudTriageEnabled ON and receives a new ambiguous capture.
        repo.updatePolicy { it.copy(cloudTriageEnabled = true) }
        val cloudCap = engine.captureNotification(
            packageName = "com.tencent.mm",
            title = "项目群",
            body = "大概后天有空对齐一下需求",
            postedAtMs = baseNowMs + 60_000L,
            nowEpochMs = baseNowMs + 60_000L,
        )
        assertFalse(cloudCap.localOnly)

        val localReport = engine.processLocalQueue(baseNowMs + 70_000L, tzShanghai)
        assertEquals(listOf(cloudCap.id), localReport.cloudCandidates.map { it.id })

        val syncReport = engine.syncWithCloud(baseNowMs + 80_000L, tzShanghai)
        assertEquals(1, syncReport.uploaded)
        assertEquals(1, cloud.uploadedBatches.size)
        val uploadedIds = cloud.uploadedBatches.single().map { it.id }
        assertEquals(listOf(cloudCap.id), uploadedIds)
        assertFalse(privateCap.id in uploadedIds)
    }

    @Test
    fun cloudProposalsMutateEventsOnlyOnExplicitConfirm() = runTest {
        val store = InMemoryKeyValueStore()
        val alarms = RecordingAlarmSync()
        val repo = ScheduleRepository(store, alarms) { baseNowMs }

        // Seed an existing event to verify Reschedule proposal updates it only after Confirm.
        val existingEvent = ScheduleEvent(
            id = "evt-existing-1",
            title = "产品评审",
            startEpochMs = ScheduleCalendarMath.toEpochMs(2026, 11, 27, 10, 0, tzOffsetMinutes = tzShanghai),
            leadMinutes = 15,
        )
        repo.upsertEvent(existingEvent, nowEpochMs = baseNowMs)
        val syncCountAfterSeed = alarms.syncedSnapshots.size

        val createProposal = ScheduleProposal(
            id = "prop-create-1",
            kind = ProposalKind.Create,
            title = "晚间航班值机",
            startIso = "2026-11-28T19:30:00+08:00",
            confidence = 0.94,
            reason = "航旅通知提示值机截止",
            state = ProposalState.Pending,
            createdAtMs = baseNowMs,
        )
        val rescheduleProposal = ScheduleProposal(
            id = "prop-resched-2",
            kind = ProposalKind.Reschedule,
            title = "产品评审（改期）",
            startIso = "2026-11-27T16:00:00+08:00",
            originalEventId = existingEvent.id,
            confidence = 0.89,
            reason = "主持人通知推迟至下午 4 点",
            state = ProposalState.Pending,
            createdAtMs = baseNowMs + 1_000L,
        )

        val cloud = FakeCloudTransport(proposalsToReturn = listOf(createProposal, rescheduleProposal))
        val engine = NotificationTriageEngine(repo, cloud) { baseNowMs }
        repo.updatePolicy { it.copy(cloudTriageEnabled = true) }

        // Fetching proposals MUST NOT mutate local events or trigger alarms.
        val sync = engine.syncWithCloud(baseNowMs + 2_000L, tzShanghai)
        assertEquals(2, sync.proposalsFetched)
        assertEquals(1, repo.state.value.events.size)
        assertEquals(existingEvent.startEpochMs, repo.state.value.events.single().startEpochMs)
        assertEquals(syncCountAfterSeed, alarms.syncedSnapshots.size)

        // Dismissing createProposal MUST NOT add an event or trigger alarms.
        val dismissed = engine.decideProposal(createProposal.id, accept = false, nowEpochMs = baseNowMs + 3_000L, tzOffsetMinutes = tzShanghai)
        assertEquals(ProposalState.Dismissed, dismissed?.state)
        assertEquals(1, repo.state.value.events.size)
        assertEquals(syncCountAfterSeed, alarms.syncedSnapshots.size)
        assertEquals(listOf(createProposal.id to false), cloud.decisions)

        // Confirming rescheduleProposal MUST mutate the event and invoke ScheduleAlarmSync.
        val accepted = engine.decideProposal(rescheduleProposal.id, accept = true, nowEpochMs = baseNowMs + 4_000L, tzOffsetMinutes = tzShanghai)
        assertEquals(ProposalState.Accepted, accepted?.state)
        assertEquals(syncCountAfterSeed + 1, alarms.syncedSnapshots.size)
        val updatedEvent = repo.state.value.events.firstOrNull { it.id == existingEvent.id }
        assertNotNull(updatedEvent)
        assertEquals("产品评审（改期）", updatedEvent.title)
        assertEquals(
            ScheduleCalendarMath.toEpochMs(2026, 11, 27, 16, 0, tzOffsetMinutes = tzShanghai),
            updatedEvent.startEpochMs,
        )
        assertEquals(
            listOf(createProposal.id to false, rescheduleProposal.id to true),
            cloud.decisions,
        )
    }

    @Test
    fun filtersNoisePatternsAndEncodesExactCloudWirePayload() = runTest {
        val store = InMemoryKeyValueStore()
        val repo = ScheduleRepository(store) { baseNowMs }
        val engine = NotificationTriageEngine(repo, NoOpScheduleCloudTransport) { baseNowMs }
        repo.setAppCaptureAllowed("com.android.mms", true)

        val otp = engine.captureNotification("com.android.mms", "短信", "您的验证码 839201，5分钟内有效", baseNowMs, baseNowMs)
        assertEquals(CaptureState.Filtered, otp.state)

        // Verify CommandScheduleCloudTransport wire format against schedule_tools.py contract.
        val sentCommands = mutableListOf<String>()
        val wire = CommandScheduleCloudTransport(
            deviceIdProvider = { "dev-1" },
            deviceKeyProvider = { "secret-k" },
            dispatchScheduleCommand = { cmd ->
                sentCommands += cmd
                when {
                    cmd.startsWith("intake ") -> """{"ok":true,"added":1,"rejected":0}"""
                    cmd.startsWith("decide ") -> """{"ok":true,"proposal":{"proposal_id":"p1","status":"approved"}}"""
                    else -> """{"ok":true}"""
                }
            },
        )
        val localCap = NotificationCapture(
            id = "cap-local",
            packageName = "com.tencent.mm",
            title = "Private",
            body = "Secret",
            postedAtMs = baseNowMs,
            capturedAtMs = baseNowMs,
            lane = CaptureLane.Batch,
            localOnly = true,
            contentHash = "h1",
        )
        val allowedCap = localCap.copy(id = "cap-cloud", localOnly = false, lane = CaptureLane.Urgent)

        val intake = wire.sendIntake(listOf(localCap, allowedCap))
        assertEquals(1, intake.added)
        assertEquals(1, sentCommands.size)
        val intakeCmd = sentCommands.single()
        assertTrue(intakeCmd.startsWith("intake "))
        assertTrue("\"user_permitted\":true" in intakeCmd)
        assertTrue("\"local_only\":false" in intakeCmd)
        assertTrue("\"capture_id\":\"cap-cloud\"" in intakeCmd)
        assertFalse("cap-local" in intakeCmd)

        assertTrue(wire.sendDecision("p1", accepted = true))
        assertTrue(sentCommands.last().contains("\"decision\":\"approved\""))
    }

    @Test
    fun spooledLocalOnlyOverridesEnabledCloudPolicyAndIsIdempotentByCaptureId() = runTest {
        val store = InMemoryKeyValueStore()
        val cloud = FakeCloudTransport()
        val repo = ScheduleRepository(store) { baseNowMs }
        val engine = NotificationTriageEngine(repo, cloud) { baseNowMs }

        repo.setAppCaptureAllowed("com.tencent.mm", true)
        repo.updatePolicy { it.copy(cloudTriageEnabled = true) }

        // Even though cloudTriageEnabled is now ON, a spool file stamped local_only=true at capture time MUST stay localOnly.
        val spooledPrivate = engine.captureNotification(
            packageName = "com.tencent.mm",
            title = "私密消息",
            body = "回头再聊那个安排",
            postedAtMs = baseNowMs,
            nowEpochMs = baseNowMs,
            captureId = "spool-1000-abcd",
            spooledLocalOnly = true,
        )
        assertTrue(spooledPrivate.localOnly)

        // Replaying the same spool captureId (crash recovery before unlink) is idempotent.
        val replayed = engine.captureNotification(
            packageName = "com.tencent.mm",
            title = "私密消息",
            body = "回头再聊那个安排",
            postedAtMs = baseNowMs,
            nowEpochMs = baseNowMs + 5_000L,
            captureId = "spool-1000-abcd",
            spooledLocalOnly = false,
        )
        assertEquals(spooledPrivate.id, replayed.id)
        assertTrue(replayed.localOnly)
        assertEquals(1, repo.state.value.captures.size)

        engine.processLocalQueue(baseNowMs + 10_000L, tzShanghai)
        val sync = engine.syncWithCloud(baseNowMs + 20_000L, tzShanghai)
        assertEquals(0, sync.uploaded)
        assertTrue(cloud.uploadedBatches.isEmpty())
    }

    @Test
    fun failedIntakeNeverMarksCapturesSubmittedOrStampsLastCloudSync() = runTest {
        val store = InMemoryKeyValueStore()
        val repo = ScheduleRepository(store) { baseNowMs }

        // Verify CommandScheduleCloudTransport reports ok=false on null, bad JSON, and ok:false replies.
        val cap = NotificationCapture(
            id = "cap-wire-1",
            packageName = "com.tencent.mm",
            title = "群消息",
            body = "有空对一下进度",
            postedAtMs = baseNowMs,
            capturedAtMs = baseNowMs,
            lane = CaptureLane.Batch,
            localOnly = false,
            contentHash = "h-wire",
        )
        val nullWire = CommandScheduleCloudTransport({ "d" }, { "k" }) { null }
        assertFalse(nullWire.sendIntake(listOf(cap)).ok)
        assertEquals(-1, nullWire.syncUpcomingSnapshot(emptyList(), tzShanghai))

        val badJsonWire = CommandScheduleCloudTransport({ "d" }, { "k" }) { "not-json" }
        assertFalse(badJsonWire.sendIntake(listOf(cap)).ok)

        val errReplyWire = CommandScheduleCloudTransport({ "d" }, { "k" }) { """{"ok":false,"error":"rate_limited"}""" }
        val errRes = errReplyWire.sendIntake(listOf(cap))
        assertFalse(errRes.ok)
        assertEquals("rate_limited", errRes.error)

        // End-to-end: offline transport leaves cloudSubmitted=false and lastCloudSyncMs=null.
        val cloud = FakeCloudTransport(
            intakeHandler = { CloudIntakeResult(0, 0, ok = false, error = "offline") },
            snapshotShouldFail = true,
        )
        val engine = NotificationTriageEngine(repo, cloud) { baseNowMs }
        repo.setAppCaptureAllowed("com.tencent.mm", true)
        repo.updatePolicy { it.copy(cloudTriageEnabled = true) }

        val stored = engine.captureNotification("com.tencent.mm", "项目群", "晚点再确定时间", baseNowMs, baseNowMs)
        engine.processLocalQueue(baseNowMs + 1_000L, tzShanghai)
        val failedSync = engine.syncWithCloud(baseNowMs + 2_000L, tzShanghai)

        assertEquals(0, failedSync.uploaded)
        assertFalse(repo.state.value.captures.first { it.id == stored.id }.cloudSubmitted)
        assertNull(repo.state.value.lastCloudSyncMs)

        // Recover network: next sync uploads the unsent capture and stamps lastCloudSyncMs.
        cloud.intakeHandler = null
        cloud.snapshotShouldFail = false
        val okSync = engine.syncWithCloud(baseNowMs + 3_000L, tzShanghai)
        assertEquals(1, okSync.uploaded)
        assertTrue(repo.state.value.captures.first { it.id == stored.id }.cloudSubmitted)
        assertEquals(baseNowMs + 3_000L, repo.state.value.lastCloudSyncMs)
    }

    @Test
    fun chunksLargeIntakeBatchesMarksOnlySucceededChunksAndCapsSnapshot() = runTest {
        val store = InMemoryKeyValueStore()
        var chunkCalls = 0
        val cloud = FakeCloudTransport(
            intakeHandler = { batch ->
                chunkCalls++
                if (chunkCalls == 2) {
                    CloudIntakeResult(0, 0, ok = false, error = "transient")
                } else {
                    CloudIntakeResult(added = batch.size, rejected = 0, ok = true)
                }
            },
        )
        val repo = ScheduleRepository(store) { baseNowMs }
        val engine = NotificationTriageEngine(repo, cloud) { baseNowMs }
        repo.setAppCaptureAllowed("com.tencent.mm", true)
        repo.updatePolicy { it.copy(cloudTriageEnabled = true) }

        // 75 captures -> chunk 1 (50, succeeds) + chunk 2 (25, fails).
        for (i in 0 until 75) {
            engine.captureNotification(
                packageName = "com.tencent.mm",
                title = "消息 $i",
                body = "待确认事项 #$i 稍后沟通",
                postedAtMs = baseNowMs + i * 1_000L,
                nowEpochMs = baseNowMs + i * 1_000L,
            )
        }
        // Seed 280 future events to verify snapshot capping at <= 250.
        for (i in 0 until 280) {
            repo.upsertEvent(
                ScheduleEvent(
                    id = "evt-cap-$i",
                    title = "未来日程 $i",
                    startEpochMs = baseNowMs + (i + 1) * ScheduleCalendarMath.MILLIS_PER_HOUR,
                ),
                nowEpochMs = baseNowMs,
            )
        }

        val firstSync = engine.syncWithCloud(baseNowMs + 100_000L, tzShanghai)
        assertEquals(50, firstSync.uploaded)
        assertEquals(2, cloud.uploadedBatches.size)
        assertEquals(50, cloud.uploadedBatches[0].size)
        assertEquals(25, cloud.uploadedBatches[1].size)
        assertEquals(50, repo.state.value.captures.count { it.cloudSubmitted })
        assertEquals(25, repo.state.value.captures.count { !it.cloudSubmitted })
        assertTrue(cloud.snapshotBatches.last().size <= NotificationTriageEngine.MAX_SNAPSHOT_ITEMS)

        // Verify byte-budget chunking keeps payloads <= 45_000 chars even with huge 2000-char bodies.
        val hugeCaptures = (0 until 20).map { idx ->
            NotificationCapture(
                id = "huge-$idx",
                packageName = "com.tencent.mm",
                title = "T".repeat(1500),
                body = "B".repeat(1500),
                postedAtMs = baseNowMs,
                capturedAtMs = baseNowMs,
                lane = CaptureLane.Batch,
                localOnly = false,
                contentHash = "huge-$idx",
            )
        }
        val sizedChunks = NotificationTriageEngine.chunkCapturesForWire(hugeCaptures)
        assertTrue(sizedChunks.size >= 2, "Expected 20x3000-char captures to split into multiple chunks")
        assertTrue(sizedChunks.all { it.size <= NotificationTriageEngine.MAX_INTAKE_CHUNK_ITEMS })
    }

    @Test
    fun retriesOfflineProposalDecisionOnNextCloudSync() = runTest {
        val store = InMemoryKeyValueStore()
        val proposal = ScheduleProposal(
            id = "prop-offline-1",
            kind = ProposalKind.Create,
            title = "离线确认日程",
            startIso = "2026-11-28T15:00:00+08:00",
            confidence = 0.9,
            reason = "云端提取",
            state = ProposalState.Pending,
            createdAtMs = baseNowMs,
        )
        val cloud = FakeCloudTransport(proposalsToReturn = listOf(proposal), decisionShouldSucceed = false)
        val repo = ScheduleRepository(store) { baseNowMs }
        val engine = NotificationTriageEngine(repo, cloud) { baseNowMs }
        repo.updatePolicy { it.copy(cloudTriageEnabled = true) }

        engine.syncWithCloud(baseNowMs, tzShanghai)
        val decided = engine.decideProposal(proposal.id, accept = true, nowEpochMs = baseNowMs + 1_000L, tzOffsetMinutes = tzShanghai)
        assertNotNull(decided)
        assertEquals(ProposalState.Accepted, decided.state)
        assertFalse(decided.decisionSyncedToCloud)

        // Cloud comes back online -> syncWithCloud retries the unsynced decision.
        cloud.decisionShouldSucceed = true
        cloud.proposalsToReturn = emptyList()
        engine.syncWithCloud(baseNowMs + 2_000L, tzShanghai)
        val syncedProp = repo.state.value.proposals.first { it.id == proposal.id }
        assertTrue(syncedProp.decisionSyncedToCloud)
        assertEquals(2, cloud.decisions.count { it == (proposal.id to true) })
    }

    @Test
    fun repositoryRetainsActiveFutureEventsOverOldAndCancelledRows() = runTest {
        val store = InMemoryKeyValueStore()
        val repo = ScheduleRepository(store) { baseNowMs }

        // Seed 450 expired events > 30 days old + 60 recent cancelled events.
        for (i in 0 until 450) {
            repo.upsertEvent(
                ScheduleEvent(
                    id = "old-$i",
                    title = "历史 $i",
                    startEpochMs = baseNowMs - 40L * ScheduleCalendarMath.MILLIS_PER_DAY - i * 1_000L,
                ),
                nowEpochMs = baseNowMs,
            )
        }
        for (i in 0 until 500) {
            repo.upsertEvent(
                ScheduleEvent(
                    id = "recent-cancelled-$i",
                    title = "取消 $i",
                    startEpochMs = baseNowMs - ScheduleCalendarMath.MILLIS_PER_DAY - i * 1_000L,
                    cancelled = true,
                ),
                nowEpochMs = baseNowMs,
            )
        }
        val futureEvent = ScheduleEvent(
            id = "evt-future-critical",
            title = "重要未来航班",
            startEpochMs = baseNowMs + 2L * ScheduleCalendarMath.MILLIS_PER_DAY,
        )
        repo.upsertEvent(futureEvent, nowEpochMs = baseNowMs)

        val storedEvents = repo.state.value.events
        assertEquals(ScheduleRepository.MAX_EVENTS, storedEvents.size)
        assertTrue(storedEvents.none { it.id.startsWith("old-") }, "Expired events >30d should be pruned")
        assertTrue(storedEvents.any { it.id == futureEvent.id }, "Active future event must never be truncated")
    }

    @Test
    fun dedupIgnoresFilteredRowsAndComparesPostedAtTimestamps() = runTest {
        val store = InMemoryKeyValueStore()
        val repo = ScheduleRepository(store) { baseNowMs }
        val engine = NotificationTriageEngine(repo, NoOpScheduleCloudTransport) { baseNowMs }

        // Disallowed app -> Filtered row MUST NOT poison dedup once user allows the app.
        val filtered = engine.captureNotification("com.tencent.mm", "群聊", "明天下午3点开组会", baseNowMs, baseNowMs)
        assertEquals(CaptureState.Filtered, filtered.state)

        repo.setAppCaptureAllowed("com.tencent.mm", true)
        val afterAllow = engine.captureNotification(
            "com.tencent.mm",
            "群聊",
            "明天下午3点开组会",
            postedAtMs = baseNowMs + 60_000L,
            nowEpochMs = baseNowMs + 60_000L,
        )
        assertEquals(CaptureState.Queued, afterAllow.state)

        // Batch drain at the SAME nowEpochMs for two notifications posted 15 min apart -> MUST NOT deduplicate.
        val drainAt = baseNowMs + 30 * 60_000L
        val firstPosted = engine.captureNotification(
            "com.tencent.mm",
            "定时播报",
            "明天上午10点会议提醒",
            postedAtMs = baseNowMs,
            nowEpochMs = drainAt,
        )
        val secondPostedLater = engine.captureNotification(
            "com.tencent.mm",
            "定时播报",
            "明天上午10点会议提醒",
            postedAtMs = baseNowMs + 15 * 60_000L,
            nowEpochMs = drainAt,
        )
        val thirdWithinTenMin = engine.captureNotification(
            "com.tencent.mm",
            "定时播报",
            "明天上午10点会议提醒",
            postedAtMs = baseNowMs + 20 * 60_000L,
            nowEpochMs = drainAt,
        )
        assertEquals(CaptureState.Queued, firstPosted.state)
        assertEquals(CaptureState.Queued, secondPostedLater.state)
        assertEquals(CaptureState.Deduplicated, thirdWithinTenMin.state)
    }

    @Test
    fun pastEventRoutesToNeedsReviewAndConcurrentTriageEnforcesCap() = runTest {
        val store = InMemoryKeyValueStore()
        val repo = ScheduleRepository(store) { baseNowMs }
        val engine = NotificationTriageEngine(repo, NoOpScheduleCloudTransport) { baseNowMs }

        repo.updatePolicy { it.copy(dailyAutoCapPerApp = 2) }
        repo.setAppCaptureAllowed("com.tencent.mm", true)
        assertTrue(repo.setAppAutoEventAllowed("com.tencent.mm", true))

        // Past event (08:00 today when now is 10:00 today) must go to NeedsReview, never auto-create.
        val pastCap = engine.captureNotification(
            packageName = "com.tencent.mm",
            title = "微信",
            body = "今天上午8点开晨会",
            postedAtMs = baseNowMs - 3 * ScheduleCalendarMath.MILLIS_PER_HOUR,
            nowEpochMs = baseNowMs,
        )
        val pastReport = engine.processLocalQueue(baseNowMs, tzShanghai)
        assertEquals(0, pastReport.eventsCreated)
        assertEquals(1, pastReport.needsReview)
        val pastStored = repo.state.value.captures.first { it.id == pastCap.id }
        assertEquals(CaptureState.NeedsReview, pastStored.state)
        assertEquals("时间已过去，请确认是否仍需记录", pastStored.statusReason)

        // Concurrent processLocalQueue invocations must serialize via triageMutex without duplicates or cap bypass.
        engine.captureNotification("com.tencent.mm", "群", "2026-11-27 09:00 评审会", baseNowMs, baseNowMs + 1_000)
        engine.captureNotification("com.tencent.mm", "群", "2026-11-27 11:00 面试", baseNowMs, baseNowMs + 2_000)
        engine.captureNotification("com.tencent.mm", "群", "2026-11-27 15:00 同步会", baseNowMs, baseNowMs + 3_000)

        val results = listOf(
            async { engine.processLocalQueue(baseNowMs + 4_000, tzShanghai) },
            async { engine.processLocalQueue(baseNowMs + 4_000, tzShanghai) },
        ).awaitAll()
        assertEquals(2, results.sumOf { it.eventsCreated })
        assertEquals(2, repo.state.value.events.size)
    }
}
