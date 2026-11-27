package dev.hermeskotlin.ui.schedule

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.hermeskotlin.core.schedule.CaptureMode
import dev.hermeskotlin.core.schedule.CaptureState
import dev.hermeskotlin.core.schedule.NoOpScheduleSpoolDrainer
import dev.hermeskotlin.core.schedule.NotificationTriageEngine
import dev.hermeskotlin.core.schedule.ProposalState
import dev.hermeskotlin.core.schedule.ScheduleCalendarMath
import dev.hermeskotlin.core.schedule.ScheduleEvent
import dev.hermeskotlin.core.schedule.ScheduleProposal
import dev.hermeskotlin.core.schedule.ScheduleRepository
import dev.hermeskotlin.core.schedule.ScheduleSpoolDrainer
import dev.hermeskotlin.core.schedule.ScheduleState
import dev.hermeskotlin.ui.components.localMoment
import dev.hermeskotlin.ui.inbox.Words
import dev.hermeskotlin.ui.inbox.words
import dev.hermeskotlin.ui.resources.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.time.Clock

/** The three primary surfaces of the Solum notification & schedule screen. */
enum class ScheduleTab {
    Upcoming,
    Proposals,
    Ledger,
}

/** Filter chips on the Notification Ledger tab. */
enum class LedgerFilter {
    All,
    NeedsReview,
    EventCreated,
    Filtered,
}

/** App entry displayed in the split-consent settings sheet. */
data class AppConsentCandidate(
    val packageName: String,
    val label: String,
)

/** Immutable UI state rendered by [ScheduleScreen]. */
data class ScheduleUiState(
    val schedule: ScheduleState = ScheduleState(),
    val isLoaded: Boolean = false,
    val selectedTab: ScheduleTab = ScheduleTab.Upcoming,
    val ledgerFilter: LedgerFilter = LedgerFilter.All,
    val settingsOpen: Boolean = false,
    val syncing: Boolean = false,
    val bannerMessage: Words? = null,
    val settingsNoticeMessage: Words? = null,
    val nowEpochMs: Long = 0L,
    val tzOffsetMinutes: Int = 480,
) {
    val activeEvents: List<ScheduleEvent>
        get() {
            val today = ScheduleCalendarMath.toCivil(nowEpochMs, tzOffsetMinutes)
            val cutoff = ScheduleCalendarMath.toEpochMs(
                year = today.year,
                month = today.month,
                day = today.day,
                hour = 0,
                minute = 0,
                second = 0,
                tzOffsetMinutes = tzOffsetMinutes,
            )
            return schedule.events
                .filter { !it.cancelled && (it.endEpochMs ?: it.startEpochMs) >= cutoff }
                .sortedBy { it.startEpochMs }
        }

    val pendingProposals: List<ScheduleProposal>
        get() = schedule.proposals.filter { it.state == ProposalState.Pending }

    val decidedProposals: List<ScheduleProposal>
        get() = schedule.proposals.filter { it.state != ProposalState.Pending }

    val needsReviewCount: Int
        get() = schedule.captures.count { it.state == CaptureState.NeedsReview || it.state == CaptureState.Queued }
}

/**
 * Coordinates [ScheduleRepository], [NotificationTriageEngine], and [ScheduleSpoolDrainer]
 * for [ScheduleScreen] and [ScheduleSettingsSheet].
 */
class ScheduleViewModel(
    private val repository: ScheduleRepository,
    private val triageEngine: NotificationTriageEngine,
    private val spoolDrainer: ScheduleSpoolDrainer = NoOpScheduleSpoolDrainer,
    private val nowMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val tzOffsetProvider: (Long) -> Int = ::deviceTzOffsetMinutes,
) : ViewModel() {

    private val _uiState = MutableStateFlow(initialState())
    val uiState: StateFlow<ScheduleUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            repository.state.collect { scheduleState ->
                val now = nowMillis()
                _uiState.update { cur ->
                    cur.copy(
                        schedule = scheduleState,
                        nowEpochMs = now,
                        tzOffsetMinutes = tzOffsetProvider(now),
                    )
                }
            }
        }
        viewModelScope.launch {
            val loaded = repository.load()
            val now = nowMillis()
            _uiState.update { cur ->
                cur.copy(
                    schedule = loaded,
                    isLoaded = true,
                    nowEpochMs = now,
                    tzOffsetMinutes = tzOffsetProvider(now),
                )
            }
        }
    }

    /** Refreshes [ScheduleUiState.nowEpochMs] and timezone offset when visible or crossing midnight. */
    fun refreshClock() {
        val now = nowMillis()
        val tz = tzOffsetProvider(now)
        _uiState.update { cur ->
            if (cur.nowEpochMs == now && cur.tzOffsetMinutes == tz) cur
            else cur.copy(nowEpochMs = now, tzOffsetMinutes = tz)
        }
    }

    fun selectTab(tab: ScheduleTab) {
        val now = nowMillis()
        _uiState.update {
            it.copy(
                selectedTab = tab,
                nowEpochMs = now,
                tzOffsetMinutes = tzOffsetProvider(now),
            )
        }
    }

    fun selectLedgerFilter(filter: LedgerFilter) {
        _uiState.update { it.copy(ledgerFilter = filter) }
    }

    fun openSettings() {
        _uiState.update { it.copy(settingsOpen = true, settingsNoticeMessage = null) }
    }

    fun closeSettings() {
        _uiState.update { it.copy(settingsOpen = false, settingsNoticeMessage = null) }
    }

    fun dismissBanner() {
        _uiState.update { it.copy(bannerMessage = null) }
    }

    fun dismissSettingsNotice() {
        _uiState.update { it.copy(settingsNoticeMessage = null) }
    }

    fun confirmProposal(proposalId: String) {
        viewModelScope.launch {
            val now = nowMillis()
            val tz = tzOffsetProvider(now)
            val result = triageEngine.decideProposal(proposalId, accept = true, nowEpochMs = now, tzOffsetMinutes = tz)
            val msg = if (result != null) {
                words(Res.string.schedule_banner_proposal_confirmed)
            } else {
                words(Res.string.schedule_banner_proposal_not_found)
            }
            _uiState.update { it.copy(bannerMessage = msg) }
        }
    }

    fun dismissProposal(proposalId: String) {
        viewModelScope.launch {
            val now = nowMillis()
            val tz = tzOffsetProvider(now)
            triageEngine.decideProposal(proposalId, accept = false, nowEpochMs = now, tzOffsetMinutes = tz)
            _uiState.update { it.copy(bannerMessage = words(Res.string.schedule_banner_proposal_dismissed)) }
        }
    }

    fun cancelEvent(eventId: String) {
        viewModelScope.launch {
            val cancelled = repository.cancelEvent(eventId, nowMillis())
            if (cancelled != null) {
                _uiState.update {
                    it.copy(bannerMessage = words(Res.string.schedule_banner_event_cancelled, cancelled.title))
                }
            }
        }
    }

    fun promoteCapture(captureId: String) {
        viewModelScope.launch {
            val now = nowMillis()
            val tz = tzOffsetProvider(now)
            val created = triageEngine.promoteCaptureToEvent(captureId, nowEpochMs = now, tzOffsetMinutes = tz)
            val msg = if (created != null) {
                words(Res.string.schedule_banner_capture_promoted, created.title)
            } else {
                words(Res.string.schedule_banner_capture_promote_failed)
            }
            _uiState.update { it.copy(bannerMessage = msg) }
        }
    }

    fun syncNow() {
        if (_uiState.value.syncing) return
        viewModelScope.launch {
            val startNow = nowMillis()
            val startTz = tzOffsetProvider(startNow)
            _uiState.update {
                it.copy(
                    syncing = true,
                    nowEpochMs = startNow,
                    tzOffsetMinutes = startTz,
                )
            }
            try {
                val message = if (spoolDrainer === NoOpScheduleSpoolDrainer) {
                    val local = triageEngine.processLocalQueue(nowEpochMs = startNow, tzOffsetMinutes = startTz)
                    val cloud = triageEngine.syncWithCloud(nowEpochMs = startNow, tzOffsetMinutes = startTz)
                    when {
                        cloud.skippedBecauseDisabled -> words(
                            Res.string.schedule_banner_sync_local_only,
                            local.eventsCreated,
                            local.needsReview,
                        )
                        !cloud.ok -> syncFailedBanner(cloud.error)
                        else -> words(
                            Res.string.schedule_banner_sync_cloud,
                            local.eventsCreated,
                            cloud.uploaded,
                            cloud.proposalsFetched,
                        )
                    }
                } else {
                    val before = repository.load()
                    val beforeEvents = before.events.count { !it.cancelled }
                    val beforePending = before.proposals.count { it.state == ProposalState.Pending }
                    val summary = spoolDrainer.drainAndSyncNow(triggerCloudSync = null, tzOffsetMinutes = startTz)
                    val after = repository.state.value
                    val createdEvents = (after.events.count { !it.cancelled } - beforeEvents).coerceAtLeast(0)
                    val newPending = (after.proposals.count { it.state == ProposalState.Pending } - beforePending).coerceAtLeast(0)
                    when {
                        !after.policy.cloudTriageEnabled ->
                            words(Res.string.schedule_banner_drain_local_only, summary.drainedFiles, createdEvents)
                        summary.cloudSyncAttempted && !summary.cloudSyncSucceeded ->
                            syncFailedBanner(summary.cloudSyncError)
                        else ->
                            words(Res.string.schedule_banner_drain_cloud, summary.drainedFiles, createdEvents, newPending)
                    }
                }
                val doneNow = nowMillis()
                _uiState.update {
                    it.copy(
                        syncing = false,
                        bannerMessage = message,
                        nowEpochMs = doneNow,
                        tzOffsetMinutes = tzOffsetProvider(doneNow),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val doneNow = nowMillis()
                _uiState.update {
                    it.copy(
                        syncing = false,
                        bannerMessage = syncFailedBanner(e.message),
                        nowEpochMs = doneNow,
                        tzOffsetMinutes = tzOffsetProvider(doneNow),
                    )
                }
            }
        }
    }

    private fun syncFailedBanner(rawReason: String?): Words {
        val detail: Any = rawReason
            ?.takeIf {
                it.isNotBlank() &&
                    it != "no cloud transport" &&
                    it != "schedule transport unavailable"
            }
            ?: words(Res.string.schedule_banner_check_gateway)
        return words(Res.string.schedule_banner_sync_failed, detail)
    }

    fun setCaptureMode(mode: CaptureMode) {
        viewModelScope.launch {
            repository.updatePolicy { it.copy(captureMode = mode) }
        }
    }

    fun setCloudTriageEnabled(enabled: Boolean) {
        viewModelScope.launch {
            val wasEnabled = repository.load().policy.cloudTriageEnabled
            if (!wasEnabled && enabled) {
                val now = nowMillis()
                val tz = tzOffsetProvider(now)
                try {
                    // Drain any pending pre-opt-in spool files while cloudTriageEnabled is still false
                    // so they are permanently stamped local_only before enabling cloud triage.
                    spoolDrainer.drainNow(triggerCloudSync = false, tzOffsetMinutes = tz)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Spool files themselves carry local_only=true; policy update may still proceed safely.
                }
            }
            repository.updatePolicy { it.copy(cloudTriageEnabled = enabled) }
            val msg = if (enabled) {
                words(Res.string.schedule_banner_cloud_enabled)
            } else {
                words(Res.string.schedule_banner_cloud_disabled)
            }
            _uiState.update { it.copy(settingsNoticeMessage = msg) }
        }
    }

    fun setBatchIntervalMinutes(minutes: Int) {
        viewModelScope.launch {
            repository.updatePolicy { it.copy(batchIntervalMinutes = minutes) }
        }
    }

    fun setAppCaptureAllowed(packageName: String, allowed: Boolean) {
        viewModelScope.launch {
            repository.setAppCaptureAllowed(packageName, allowed)
        }
    }

    /**
     * One-tap preset enabling notification reading (`allowedPackages`) for common installed apps.
     *
     * Privacy invariant: only applies in [CaptureMode.Allowlist], computes newly added packages
     * atomically inside [ScheduleRepository.updatePolicy], and NEVER enables `autoEventPackages`
     * or `cloudTriageEnabled`.
     */
    fun selectCommonApps(installedApps: List<AppConsentCandidate>) {
        if (_uiState.value.isLoaded && _uiState.value.schedule.policy.captureMode != CaptureMode.Allowlist) {
            return
        }
        val matched = matchCommonNotificationPackages(installedApps)
        viewModelScope.launch {
            if (matched.isEmpty()) {
                val policy = repository.load().policy
                if (policy.captureMode != CaptureMode.Allowlist) return@launch
                _uiState.update {
                    it.copy(settingsNoticeMessage = words(Res.string.schedule_banner_no_common_apps))
                }
                return@launch
            }
            var appliedInAllowlist = false
            var newlyAddedCount = 0
            repository.updatePolicy { current ->
                if (current.captureMode != CaptureMode.Allowlist) {
                    appliedInAllowlist = false
                    current
                } else {
                    appliedInAllowlist = true
                    val newlyAdded = matched - current.allowedPackages
                    newlyAddedCount = newlyAdded.size
                    if (newlyAdded.isEmpty()) {
                        current
                    } else {
                        current.copy(allowedPackages = current.allowedPackages + matched)
                    }
                }
            }
            if (!appliedInAllowlist) return@launch
            val msg = if (newlyAddedCount > 0) {
                words(Res.string.schedule_banner_common_apps_selected, newlyAddedCount)
            } else {
                words(Res.string.schedule_banner_common_apps_already_selected, matched.size)
            }
            _uiState.update { it.copy(settingsNoticeMessage = msg) }
        }
    }

    fun setAppAutoEventAllowed(packageName: String, allowed: Boolean) {
        viewModelScope.launch {
            val applied = repository.setAppAutoEventAllowed(packageName, allowed)
            if (!applied && allowed) {
                _uiState.update {
                    it.copy(settingsNoticeMessage = words(Res.string.schedule_banner_require_read_first))
                }
            }
        }
    }

    fun acknowledgeLoss() {
        viewModelScope.launch {
            repository.acknowledgeIntakeLoss(nowMillis())
        }
    }

    private fun initialState(): ScheduleUiState {
        val now = nowMillis()
        return ScheduleUiState(
            schedule = repository.state.value,
            nowEpochMs = now,
            tzOffsetMinutes = tzOffsetProvider(now),
        )
    }

    companion object {
        /** Computes the device's current UTC offset in minutes in pure commonMain via [localMoment]. */
        fun deviceTzOffsetMinutes(epochMs: Long): Int {
            val local = localMoment(epochMs)
            val localAsUtcMs = ScheduleCalendarMath.toEpochMs(
                year = local.year,
                month = local.month,
                day = local.day,
                hour = local.hour,
                minute = local.minute,
                second = 0,
                tzOffsetMinutes = 0,
            )
            val roundedEpochMin = (epochMs / ScheduleCalendarMath.MILLIS_PER_MINUTE) * ScheduleCalendarMath.MILLIS_PER_MINUTE
            return ((localAsUtcMs - roundedEpochMin) / ScheduleCalendarMath.MILLIS_PER_MINUTE).toInt()
        }
    }
}
