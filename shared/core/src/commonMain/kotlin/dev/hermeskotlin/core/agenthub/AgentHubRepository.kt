package dev.hermeskotlin.core.agenthub

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Coordinates [AgentHubClient], [AgentHubConfigStore], and per-session [AgentHubTranscriptFold] instances.
 *
 * Enforces strict single-flight mutual exclusion on `/v3/remote/sessions` polling (25s default) so
 * slow or large session snapshots never pile up overlapping requests, and generates idempotent
 * `client_cmd_id` identifiers for every remote prompt, approval, question answer, and interrupt command.
 */
class AgentHubRepository(
    private val client: AgentHubClient,
    private val configStore: AgentHubConfigStore,
    private val cmdIdGenerator: () -> String = ::defaultClientCmdId,
) {
    val config: StateFlow<AgentHubConfig> = configStore.config
    val isConfigLoaded: StateFlow<Boolean> = configStore.isLoaded

    private val _snapshot = MutableStateFlow(AgentHubSnapshot())
    val snapshot: StateFlow<AgentHubSnapshot> = _snapshot.asStateFlow()

    private val _isRefreshingSnapshot = MutableStateFlow(false)
    val isRefreshingSnapshot: StateFlow<Boolean> = _isRefreshingSnapshot.asStateFlow()

    private val _lastSnapshotError = MutableStateFlow<String?>(null)
    val lastSnapshotError: StateFlow<String?> = _lastSnapshotError.asStateFlow()

    // Single-flight gate for snapshot polling: at most one /v3/remote/sessions call is ever active.
    private val snapshotGate = Mutex()
    private var inFlightSnapshot: CompletableDeferred<Result<AgentHubSnapshot>>? = null

    // Per-session transcript folder + serialized event pagination mutex (LRU bounded to MAX_SESSION_TRACKERS).
    private val sessionsMapMutex = Mutex()
    private val sessionTrackers = linkedMapOf<String, SessionTracker>()
    private var activeSessionKey: String? = null

    private class SessionTracker {
        val mutex = Mutex()
        val fold = AgentHubTranscriptFold()
        val state = MutableStateFlow(AgentHubTranscriptState())
        var cursor: Long = 0L
    }

    /** Generates an idempotent `client_cmd_id` suitable for safe retries of a single user command. */
    fun newClientCmdId(): String = cmdIdGenerator()

    /** Marks the currently open session so LRU eviction never drops an active transcript tracker. */
    suspend fun setActiveSession(runnerId: String?, hubId: String?) {
        sessionsMapMutex.withLock {
            activeSessionKey = if (runnerId != null && hubId != null) "$runnerId/$hubId" else null
        }
    }

    internal suspend fun trackedSessionCount(): Int = sessionsMapMutex.withLock { sessionTrackers.size }

    suspend fun saveConfig(next: AgentHubConfig): AgentHubConfig {
        val saved = configStore.save(next)
        _lastSnapshotError.value = null
        return saved
    }

    suspend fun clearConfig() {
        configStore.clear()
        _snapshot.value = AgentHubSnapshot()
        _lastSnapshotError.value = null
        sessionsMapMutex.withLock {
            sessionTrackers.values.forEach { tracker ->
                tracker.mutex.withLock {
                    tracker.fold.reset()
                    tracker.cursor = 0L
                    tracker.state.value = AgentHubTranscriptState()
                }
            }
            sessionTrackers.clear()
            activeSessionKey = null
        }
    }

    suspend fun testConnection(candidate: AgentHubConfig = config.value): Result<AgentHubConnectionTestResult> =
        runCancellable { client.testConnection(candidate) }

    /**
     * Refreshes the remote runners & sessions snapshot using single-flight coalescing:
     * if a request is already in flight, awaits that same request instead of issuing a second HTTP call.
     * If a background poller leader is cancelled mid-flight, active manual waiters retry as leader.
     */
    suspend fun refreshSnapshot(): Result<AgentHubSnapshot> {
        while (true) {
            val (deferred, isLeader) = snapshotGate.withLock {
                val existing = inFlightSnapshot
                if (existing != null && !existing.isCancelled) {
                    existing to false
                } else {
                    val created = CompletableDeferred<Result<AgentHubSnapshot>>()
                    inFlightSnapshot = created
                    created to true
                }
            }
            if (!isLeader) {
                return try {
                    deferred.await()
                } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    // Leader fetch was cancelled while this caller is still active; take over as leader.
                    continue
                }
            }
            return executeLeaderSnapshotFetch(deferred)
        }
    }

    /**
     * Non-blocking single-flight poll intended for periodic 25s background ticks.
     * Immediately returns `null` when another snapshot fetch is already running so polls never queue up.
     */
    suspend fun pollSnapshotIfIdle(): Result<AgentHubSnapshot>? {
        if (!config.value.isConfigured) return null
        val deferred = snapshotGate.withLock {
            val existing = inFlightSnapshot
            if (existing != null && !existing.isCancelled) return null
            CompletableDeferred<Result<AgentHubSnapshot>>().also { inFlightSnapshot = it }
        }
        return executeLeaderSnapshotFetch(deferred)
    }

    /** Starts a single-flight periodic snapshot polling loop on [scope] honoring [AgentHubConfig.pollIntervalSeconds]. */
    fun startSnapshotPolling(scope: CoroutineScope): Job = scope.launch {
        isConfigLoaded.first { it }
        while (currentCoroutineContext().isActive) {
            val currentConfig = config.value
            if (currentConfig.isConfigured) {
                pollSnapshotIfIdle()
            }
            val intervalSeconds = currentConfig.pollIntervalSeconds
                .coerceIn(MIN_AGENTHUB_POLL_INTERVAL_SECONDS, MAX_AGENTHUB_POLL_INTERVAL_SECONDS)
            delay(intervalSeconds * 1_000L)
        }
    }

    /** Returns the live folded transcript [StateFlow] for `(runnerId, hubId)`. */
    suspend fun observeTranscript(
        runnerId: String,
        hubId: String,
        seedSession: AgentHubSession? = null,
    ): StateFlow<AgentHubTranscriptState> {
        val tracker = getOrCreateTracker(runnerId, hubId)
        if (seedSession != null) {
            tracker.mutex.withLock {
                tracker.state.value = tracker.fold.seedPendingApproval(seedSession)
            }
        }
        return tracker.state.asStateFlow()
    }

    /** Fetches fresh metadata for a single remote session and updates the cached snapshot entry if present. */
    suspend fun fetchSessionDetail(runnerId: String, hubId: String): Result<AgentHubSession> {
        val currentConfig = config.value
        val result = runCancellable { client.fetchSession(currentConfig, runnerId, hubId) }
        val rawDetail = result.getOrElse { return Result.failure(it) }
        val current = _snapshot.value
        val existingSession = current.sessions.firstOrNull {
            it.runnerId == rawDetail.runnerId && it.hubSessionId == rawDetail.hubSessionId
        }
        val resolvedGeneration = when {
            rawDetail.hostGeneration > 0L -> rawDetail.hostGeneration
            (existingSession?.hostGeneration ?: 0L) > 0L -> existingSession!!.hostGeneration
            else -> current.runnerFor(rawDetail.runnerId)?.hostGeneration ?: 0L
        }
        val detail = if (resolvedGeneration != rawDetail.hostGeneration) {
            rawDetail.copy(hostGeneration = resolvedGeneration)
        } else {
            rawDetail
        }
        val updatedSessions = current.sessions.map { existing ->
            if (existing.runnerId == detail.runnerId && existing.hubSessionId == detail.hubSessionId) {
                detail
            } else {
                existing
            }
        }
        _snapshot.value = current.copy(sessions = updatedSessions)
        val tracker = getOrCreateTracker(runnerId, hubId)
        tracker.mutex.withLock {
            tracker.state.value = if (detail.pendingApproval != null) {
                tracker.fold.seedPendingApproval(detail)
            } else {
                tracker.fold.clearSyntheticPendingSeed()
            }
        }
        return Result.success(detail)
    }

    /**
     * Fetches the next page(s) of events for `(runnerId, hubId)` starting after its tracked sequence cursor,
     * folding them incrementally into the session's [AgentHubTranscriptState].
     */
    suspend fun pollSessionEvents(
        runnerId: String,
        hubId: String,
        limit: Int = AgentHubClient.DEFAULT_EVENTS_LIMIT,
    ): Result<AgentHubTranscriptState> {
        val tracker = getOrCreateTracker(runnerId, hubId)
        return tracker.mutex.withLock {
            val currentConfig = config.value
            var pagesFetched = 0
            while (pagesFetched < MAX_PAGES_PER_POLL) {
                val pageResult = runCancellable {
                    client.fetchEventsPage(
                        config = currentConfig,
                        runnerId = runnerId,
                        hubId = hubId,
                        after = tracker.cursor,
                        limit = limit,
                    )
                }
                val page = pageResult.getOrElse { error ->
                    return@withLock Result.failure(error)
                }
                if (page.truncated) {
                    tracker.fold.reset()
                }
                val folded = tracker.fold.apply(page.events)
                val nextCursor = maxOf(page.nextAfter, folded.lastSeq)
                val cursorAdvanced = nextCursor > tracker.cursor
                if (cursorAdvanced) {
                    tracker.cursor = nextCursor
                }
                tracker.state.value = folded
                pagesFetched++
                if (!page.hasMore || !cursorAdvanced) break
            }
            Result.success(tracker.state.value)
        }
    }

    /** Clears locally folded transcript state and sequence cursor for a session so it reloads from seq 0. */
    suspend fun resetSessionTranscript(runnerId: String, hubId: String) {
        val tracker = getOrCreateTracker(runnerId, hubId)
        tracker.mutex.withLock {
            tracker.fold.reset()
            tracker.cursor = 0L
            tracker.state.value = AgentHubTranscriptState()
        }
    }

    /** Sends an idempotent follow-up prompt and triggers an immediate event poll on success. */
    suspend fun sendPrompt(
        runnerId: String,
        hubId: String,
        text: String,
        hostGeneration: Long = 0L,
        clientCmdId: String = newClientCmdId(),
    ): Result<AgentHubCommandResult> {
        val currentConfig = config.value
        val resolvedGen = resolveHostGeneration(runnerId, hubId, hostGeneration)
        val result = runCancellable {
            client.sendPrompt(currentConfig, runnerId, hubId, text, clientCmdId, resolvedGen)
        }
        if (result.isSuccess) {
            pollSessionEvents(runnerId, hubId)
        }
        return result
    }

    /** Submits an idempotent approval/denial decision and refreshes session events on success. */
    suspend fun respondApproval(
        runnerId: String,
        hubId: String,
        requestId: String,
        decision: String,
        hostGeneration: Long = 0L,
        clientCmdId: String = newClientCmdId(),
    ): Result<AgentHubCommandResult> {
        val currentConfig = config.value
        val resolvedGen = resolveHostGeneration(runnerId, hubId, hostGeneration)
        val result = runCancellable {
            client.respondApproval(currentConfig, runnerId, hubId, requestId, decision, clientCmdId, resolvedGen)
        }
        if (result.isSuccess) {
            pollSessionEvents(runnerId, hubId)
        }
        return result
    }

    /** Submits an idempotent answer to a pending question intervention and refreshes session events on success. */
    suspend fun answerQuestion(
        runnerId: String,
        hubId: String,
        requestId: String,
        answer: String,
        hostGeneration: Long = 0L,
        clientCmdId: String = newClientCmdId(),
    ): Result<AgentHubCommandResult> {
        val currentConfig = config.value
        val resolvedGen = resolveHostGeneration(runnerId, hubId, hostGeneration)
        val result = runCancellable {
            client.answerQuestion(currentConfig, runnerId, hubId, requestId, answer, clientCmdId, resolvedGen)
        }
        if (result.isSuccess) {
            pollSessionEvents(runnerId, hubId)
        }
        return result
    }

    /** Sends an idempotent interrupt command and refreshes session events on success. */
    suspend fun interruptTurn(
        runnerId: String,
        hubId: String,
        hostGeneration: Long = 0L,
        clientCmdId: String = newClientCmdId(),
    ): Result<AgentHubCommandResult> {
        val currentConfig = config.value
        val resolvedGen = resolveHostGeneration(runnerId, hubId, hostGeneration)
        val result = runCancellable {
            client.interruptTurn(currentConfig, runnerId, hubId, clientCmdId, resolvedGen)
        }
        if (result.isSuccess) {
            pollSessionEvents(runnerId, hubId)
        }
        return result
    }

    private fun resolveHostGeneration(runnerId: String, hubId: String, explicit: Long): Long {
        if (explicit > 0L) return explicit
        val snap = _snapshot.value
        val sessionGen = snap.sessions
            .firstOrNull { it.runnerId == runnerId && it.hubSessionId == hubId }
            ?.hostGeneration
            ?: 0L
        if (sessionGen > 0L) return sessionGen
        return snap.runnerFor(runnerId)?.hostGeneration ?: 0L
    }

    private suspend fun executeLeaderSnapshotFetch(
        deferred: CompletableDeferred<Result<AgentHubSnapshot>>,
    ): Result<AgentHubSnapshot> {
        _isRefreshingSnapshot.value = true
        return try {
            val result = runCancellable { client.fetchSnapshot(config.value) }
            result.onSuccess { fresh ->
                _snapshot.value = fresh
                _lastSnapshotError.value = null
            }.onFailure { err ->
                _lastSnapshotError.value = err.message ?: "Failed to refresh AgentHub sessions."
            }
            deferred.complete(result)
            result
        } catch (e: CancellationException) {
            deferred.cancel(e)
            throw e
        } finally {
            withContext(NonCancellable) {
                snapshotGate.withLock {
                    if (inFlightSnapshot === deferred) {
                        inFlightSnapshot = null
                    }
                }
                _isRefreshingSnapshot.value = false
            }
        }
    }

    private suspend fun getOrCreateTracker(runnerId: String, hubId: String): SessionTracker {
        val key = "$runnerId/$hubId"
        return sessionsMapMutex.withLock {
            val existing = sessionTrackers.remove(key)
            if (existing != null) {
                // Re-insert at tail to maintain LRU order.
                sessionTrackers[key] = existing
                return@withLock existing
            }
            val created = SessionTracker()
            sessionTrackers[key] = created
            evictExcessTrackersLocked(protectedKey = key)
            created
        }
    }

    private fun evictExcessTrackersLocked(protectedKey: String) {
        while (sessionTrackers.size > MAX_SESSION_TRACKERS) {
            val victim = sessionTrackers.entries.firstOrNull { (k, tracker) ->
                k != protectedKey && k != activeSessionKey && !tracker.mutex.isLocked
            } ?: sessionTrackers.entries.firstOrNull { (k, _) ->
                k != protectedKey && k != activeSessionKey
            } ?: break
            sessionTrackers.remove(victim.key)
        }
    }

    private inline fun <T> runCancellable(block: () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

    companion object {
        private const val MAX_PAGES_PER_POLL = 4
        const val MAX_SESSION_TRACKERS = 16

        @OptIn(ExperimentalUuidApi::class)
        fun defaultClientCmdId(): String = "cmd-${Uuid.random()}"
    }
}
