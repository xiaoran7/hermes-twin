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
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/** Structured authentication expiry cause surfaced by [AgentHubRepository] on HTTP 401. */
enum class AgentHubAuthExpiredReason {
    /** A cookie-authenticated session expired; the stale cookie was cleared while preserving URL and email. */
    CookieSessionExpired,
    /** A Bearer-token request returned HTTP 401; background polling is paused until the token is updated. */
    BearerTokenRejected,
}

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

    private val _isSessionExpired = MutableStateFlow(false)
    val isSessionExpired: StateFlow<Boolean> = _isSessionExpired.asStateFlow()

    private val _authExpiredReason = MutableStateFlow<AgentHubAuthExpiredReason?>(null)
    val authExpiredReason: StateFlow<AgentHubAuthExpiredReason?> = _authExpiredReason.asStateFlow()

    // Monotonic session generation incremented on sign-out, clear, origin change, or account switch
    // to fence in-flight HTTP calls from mutating state after credentials change.
    @Volatile
    private var sessionEpoch: Long = 0L

    // Single-flight gate for snapshot polling: at most one /v3/remote/sessions call is ever active.
    private val snapshotGate = Mutex()
    private var inFlightSnapshot: CompletableDeferred<Result<AgentHubSnapshot>>? = null

    // Per-session transcript folder + serialized event pagination mutex (LRU bounded to MAX_SESSION_TRACKERS).
    private val sessionsMapMutex = Mutex()
    private val sessionTrackers = linkedMapOf<String, SessionTracker>()
    private var activeSessionKey: String? = null

    private class SessionTracker(hubSessionId: String) {
        val mutex = Mutex()
        val fold = AgentHubTranscriptFold(expectedHubSessionId = hubSessionId)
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
        val previous = configStore.load()
        val normalizedNext = if (next.baseUrl.isNotBlank()) {
            runCatching { validateAgentHubEndpoint(next.baseUrl).baseUrl }
                .getOrNull()
                ?.let { next.copy(baseUrl = it) }
                ?: next
        } else {
            next
        }
        val saved = configStore.save(normalizedNext)
        val originChanged = agentHubOriginKey(previous.baseUrl) != agentHubOriginKey(saved.baseUrl)
        val authIdentityChanged = previous.bearerToken != saved.bearerToken ||
            previous.sessionCookie != saved.sessionCookie ||
            !previous.accountEmail.equals(saved.accountEmail, ignoreCase = true) ||
            previous.cfClientId != saved.cfClientId ||
            previous.cfClientSecret != saved.cfClientSecret
        if (originChanged || authIdentityChanged) {
            resetInMemorySessionState()
        } else {
            _lastSnapshotError.value = null
            clearAuthExpired()
        }
        return saved
    }

    /**
     * Authenticates with AgentHub via `POST /v1/auth/login` and persists ONLY the normalized
     * gateway URL, returned session cookie, and account email (never the plaintext password).
     */
    suspend fun loginWithPassword(
        baseUrl: String,
        email: String,
        password: String,
        cfClientId: String = "",
        cfClientSecret: String = "",
    ): Result<AgentHubLoginResult> {
        val endpoint = runCancellable { validateAgentHubEndpoint(baseUrl) }
            .getOrElse { return Result.failure(it) }
        val result = runCancellable {
            client.login(
                baseUrl = endpoint.baseUrl,
                email = email,
                password = password,
                cfAccessClientId = cfClientId,
                cfAccessClientSecret = cfClientSecret,
            )
        }
        val login = result.getOrElse { return Result.failure(it) }
        val previous = configStore.load()
        val next = AgentHubConfig(
            baseUrl = endpoint.baseUrl,
            bearerToken = "",
            cfClientId = cfClientId,
            cfClientSecret = cfClientSecret,
            pollIntervalSeconds = previous.pollIntervalSeconds,
            sessionCookie = login.sessionCookie,
            accountEmail = login.email,
        )
        val saved = configStore.save(next, replaceSessionForNewOrigin = true)
        val originChanged = agentHubOriginKey(previous.baseUrl) != agentHubOriginKey(saved.baseUrl)
        val accountChanged = !previous.accountEmail.equals(saved.accountEmail, ignoreCase = true)
        val switchedFromBearer = previous.bearerToken.isNotBlank()
        if (originChanged || accountChanged || switchedFromBearer) {
            resetInMemorySessionState()
        } else {
            _lastSnapshotError.value = null
            clearAuthExpired()
        }
        return Result.success(login)
    }

    /**
     * Immediately clears local credentials and in-memory session state inside [NonCancellable],
     * then attempts a bounded best-effort remote `POST /v1/auth/logout` so cancellation or offline
     * networks can never leave cookies or tokens persisted on disk.
     */
    suspend fun signOut() {
        val current = withContext(NonCancellable) {
            val loaded = configStore.load()
            configStore.save(
                loaded.copy(
                    bearerToken = "",
                    sessionCookie = "",
                    accountEmail = "",
                ),
            )
            resetInMemorySessionState()
            loaded
        }
        bestEffortRemoteLogout(current)
    }

    /**
     * Immediately wipes all local AgentHub config and in-memory session state inside [NonCancellable],
     * then revokes the server cookie session via best-effort `POST /v1/auth/logout` if one was active.
     */
    suspend fun clearConfig() {
        val current = withContext(NonCancellable) {
            val loaded = configStore.load()
            configStore.clear()
            resetInMemorySessionState()
            loaded
        }
        if (current.hasSessionCookie) {
            bestEffortRemoteLogout(current)
        }
    }

    private suspend fun bestEffortRemoteLogout(snapshot: AgentHubConfig) {
        if (!snapshot.hasSessionCookie && snapshot.bearerToken.isBlank()) return
        try {
            withTimeoutOrNull(LOGOUT_TIMEOUT_MS) {
                client.logout(snapshot)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Local credentials are already cleared; ignore transport failures during remote revoke.
        }
    }

    private fun clearAuthExpired() {
        _isSessionExpired.value = false
        _authExpiredReason.value = null
    }

    private suspend fun resetInMemorySessionState() {
        sessionEpoch++
        snapshotGate.withLock {
            inFlightSnapshot = null
            _isRefreshingSnapshot.value = false
        }
        _snapshot.value = AgentHubSnapshot()
        _lastSnapshotError.value = null
        clearAuthExpired()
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
        if (!config.value.isConfigured || _isSessionExpired.value) return null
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
            if (_isSessionExpired.value) break
            val currentConfig = config.value
            if (currentConfig.isConfigured) {
                pollSnapshotIfIdle()
            }
            if (_isSessionExpired.value) break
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
        val epochAtStart = sessionEpoch
        val currentConfig = config.value
        val result = runCancellable { client.fetchSession(currentConfig, runnerId, hubId) }
        val rawDetail = result.getOrElse { err ->
            handleUnauthorizedIfNeeded(err, currentConfig, epochAtStart)
            return Result.failure(err)
        }
        if (sessionEpoch != epochAtStart) {
            return Result.success(rawDetail)
        }
        val current = _snapshot.value
        val existingSession = current.sessions.firstOrNull {
            it.runnerId == rawDetail.runnerId && it.hubSessionId == rawDetail.hubSessionId
        }
        val resolvedGeneration = when {
            rawDetail.hostGeneration.isNotBlank() -> rawDetail.hostGeneration
            !existingSession?.hostGeneration.isNullOrBlank() -> existingSession.hostGeneration
            else -> current.runnerFor(rawDetail.runnerId)?.hostGeneration.orEmpty()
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
            if (sessionEpoch != epochAtStart) return@withLock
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
        val epochAtStart = sessionEpoch
        val tracker = getOrCreateTracker(runnerId, hubId)
        return tracker.mutex.withLock {
            val currentConfig = config.value
            var pagesFetched = 0
            var truncatedRetried = false
            while (pagesFetched < MAX_PAGES_PER_POLL) {
                if (sessionEpoch != epochAtStart) {
                    return@withLock Result.success(tracker.state.value)
                }
                val requestedAfter = tracker.cursor
                val pageResult = runCancellable {
                    client.fetchEventsPage(
                        config = currentConfig,
                        runnerId = runnerId,
                        hubId = hubId,
                        after = requestedAfter,
                        limit = limit,
                    )
                }
                val page = pageResult.getOrElse { error ->
                    handleUnauthorizedIfNeeded(error, currentConfig, epochAtStart)
                    return@withLock Result.failure(error)
                }
                if (sessionEpoch != epochAtStart) {
                    return@withLock Result.success(tracker.state.value)
                }
                if (page.truncated) {
                    tracker.fold.reset()
                    tracker.cursor = 0L
                    if (page.events.isEmpty()) {
                        tracker.state.value = tracker.fold.snapshot()
                        if (!truncatedRetried && requestedAfter > 0L) {
                            truncatedRetried = true
                            continue
                        }
                        break
                    }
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
        hostGeneration: String = "",
        clientCmdId: String = newClientCmdId(),
    ): Result<AgentHubCommandResult> {
        val epochAtStart = sessionEpoch
        val currentConfig = config.value
        val result = runCancellable {
            val resolvedGen = resolveHostGeneration(currentConfig, runnerId, hubId, hostGeneration, epochAtStart)
            client.sendPrompt(currentConfig, runnerId, hubId, text, clientCmdId, resolvedGen)
        }
        result.onFailure { handleUnauthorizedIfNeeded(it, currentConfig, epochAtStart) }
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
        hostGeneration: String = "",
        clientCmdId: String = newClientCmdId(),
    ): Result<AgentHubCommandResult> {
        val epochAtStart = sessionEpoch
        val currentConfig = config.value
        val result = runCancellable {
            val resolvedGen = resolveHostGeneration(currentConfig, runnerId, hubId, hostGeneration, epochAtStart)
            client.respondApproval(currentConfig, runnerId, hubId, requestId, decision, clientCmdId, resolvedGen)
        }
        result.onFailure { handleUnauthorizedIfNeeded(it, currentConfig, epochAtStart) }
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
        hostGeneration: String = "",
        clientCmdId: String = newClientCmdId(),
    ): Result<AgentHubCommandResult> {
        val epochAtStart = sessionEpoch
        val currentConfig = config.value
        val result = runCancellable {
            val resolvedGen = resolveHostGeneration(currentConfig, runnerId, hubId, hostGeneration, epochAtStart)
            client.answerQuestion(currentConfig, runnerId, hubId, requestId, answer, clientCmdId, resolvedGen)
        }
        result.onFailure { handleUnauthorizedIfNeeded(it, currentConfig, epochAtStart) }
        if (result.isSuccess) {
            pollSessionEvents(runnerId, hubId)
        }
        return result
    }

    /** Sends an idempotent interrupt command and refreshes session events on success. */
    suspend fun interruptTurn(
        runnerId: String,
        hubId: String,
        hostGeneration: String = "",
        clientCmdId: String = newClientCmdId(),
    ): Result<AgentHubCommandResult> {
        val epochAtStart = sessionEpoch
        val currentConfig = config.value
        val result = runCancellable {
            val resolvedGen = resolveHostGeneration(currentConfig, runnerId, hubId, hostGeneration, epochAtStart)
            client.interruptTurn(currentConfig, runnerId, hubId, clientCmdId, resolvedGen)
        }
        result.onFailure { handleUnauthorizedIfNeeded(it, currentConfig, epochAtStart) }
        if (result.isSuccess) {
            pollSessionEvents(runnerId, hubId)
        }
        return result
    }

    private suspend fun resolveHostGeneration(
        currentConfig: AgentHubConfig,
        runnerId: String,
        hubId: String,
        explicit: String,
        epochAtStart: Long,
    ): String {
        val cleanExplicit = sanitizeAgentHubHostGeneration(explicit)
        if (cleanExplicit.isNotEmpty()) return cleanExplicit
        val snap = _snapshot.value
        val sessionGen = snap.sessions
            .firstOrNull { it.runnerId == runnerId && it.hubSessionId == hubId }
            ?.hostGeneration
            ?.let(::sanitizeAgentHubHostGeneration)
            .orEmpty()
        if (sessionGen.isNotEmpty()) return sessionGen
        val runnerGen = snap.runnerFor(runnerId)
            ?.hostGeneration
            ?.let(::sanitizeAgentHubHostGeneration)
            .orEmpty()
        if (runnerGen.isNotEmpty()) return runnerGen

        val detail = try {
            client.fetchSession(currentConfig, runnerId, hubId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: AgentHubException.NotConfigured) {
            throw e
        } catch (e: AgentHubException.InvalidUrl) {
            throw e
        } catch (e: AgentHubException.InsecureTransport) {
            throw e
        } catch (e: AgentHubException.Authentication) {
            throw e
        } catch (e: AgentHubException.CloudflareAccessBlocked) {
            throw e
        } catch (_: Exception) {
            return ""
        }
        val fetchedGen = sanitizeAgentHubHostGeneration(detail.hostGeneration)
        if (fetchedGen.isNotEmpty() && sessionEpoch == epochAtStart) {
            val latestSnap = _snapshot.value
            if (latestSnap.sessions.any { it.runnerId == detail.runnerId && it.hubSessionId == detail.hubSessionId }) {
                _snapshot.value = latestSnap.copy(
                    sessions = latestSnap.sessions.map { existing ->
                        if (existing.runnerId == detail.runnerId && existing.hubSessionId == detail.hubSessionId) {
                            detail.copy(hostGeneration = fetchedGen)
                        } else {
                            existing
                        }
                    },
                )
            }
        }
        return fetchedGen
    }

    private suspend fun executeLeaderSnapshotFetch(
        deferred: CompletableDeferred<Result<AgentHubSnapshot>>,
    ): Result<AgentHubSnapshot> {
        val epochAtStart = sessionEpoch
        val attemptedConfig = config.value
        _isRefreshingSnapshot.value = true
        return try {
            val result = runCancellable { client.fetchSnapshot(attemptedConfig) }
            result.onSuccess { fresh ->
                if (sessionEpoch == epochAtStart && isSameActiveCredential(attemptedConfig, config.value)) {
                    _snapshot.value = fresh
                    _lastSnapshotError.value = null
                    clearAuthExpired()
                }
            }.onFailure { err ->
                if (handleUnauthorizedIfNeeded(err, attemptedConfig, epochAtStart)) {
                    _lastSnapshotError.value = null
                } else if (sessionEpoch == epochAtStart) {
                    _lastSnapshotError.value = err.message ?: "Failed to refresh AgentHub sessions."
                }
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
                        _isRefreshingSnapshot.value = false
                    }
                }
            }
        }
    }

    /**
     * Handles HTTP 401 responses for the active gateway session:
     * - Cookie auth: clears ONLY the stale `sessionCookie` from persisted config (preserving `baseUrl`
     *   and `accountEmail` for quick re-sign-in) and marks [isSessionExpired] with [AgentHubAuthExpiredReason.CookieSessionExpired].
     * - Bearer auth: marks [isSessionExpired] with [AgentHubAuthExpiredReason.BearerTokenRejected]
     *   so background polling stops hammering 401s until the token is updated.
     */
    private suspend fun handleUnauthorizedIfNeeded(
        error: Throwable,
        attemptedConfig: AgentHubConfig,
        epochAtStart: Long,
    ): Boolean {
        if (error !is AgentHubException.Authentication || error.statusCode != 401) return false
        if (sessionEpoch != epochAtStart) return false
        if (_isSessionExpired.value) return true

        val current = config.value
        if (attemptedConfig.hasSessionCookie) {
            val sameCookieSession = agentHubOriginKey(current.baseUrl) == agentHubOriginKey(attemptedConfig.baseUrl) &&
                current.sessionCookie == attemptedConfig.sessionCookie
            if (!sameCookieSession) return false
            withContext(NonCancellable) {
                configStore.save(current.copy(sessionCookie = ""))
                _authExpiredReason.value = AgentHubAuthExpiredReason.CookieSessionExpired
                _isSessionExpired.value = true
                _lastSnapshotError.value = null
            }
            return true
        }
        if (attemptedConfig.bearerToken.isNotBlank()) {
            val sameBearerSession = agentHubOriginKey(current.baseUrl) == agentHubOriginKey(attemptedConfig.baseUrl) &&
                !current.hasSessionCookie &&
                current.bearerToken == attemptedConfig.bearerToken
            if (!sameBearerSession) return false
            _authExpiredReason.value = AgentHubAuthExpiredReason.BearerTokenRejected
            _isSessionExpired.value = true
            _lastSnapshotError.value = null
            return true
        }
        return false
    }

    private fun isSameActiveCredential(attempted: AgentHubConfig, current: AgentHubConfig): Boolean =
        agentHubOriginKey(attempted.baseUrl) == agentHubOriginKey(current.baseUrl) &&
            attempted.sessionCookie == current.sessionCookie &&
            attempted.bearerToken == current.bearerToken

    private suspend fun getOrCreateTracker(runnerId: String, hubId: String): SessionTracker {
        val key = "$runnerId/$hubId"
        return sessionsMapMutex.withLock {
            val existing = sessionTrackers.remove(key)
            if (existing != null) {
                // Re-insert at tail to maintain LRU order.
                sessionTrackers[key] = existing
                return@withLock existing
            }
            val created = SessionTracker(hubId)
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
        private const val LOGOUT_TIMEOUT_MS = 5_000L
        const val MAX_SESSION_TRACKERS = 16

        @OptIn(ExperimentalUuidApi::class)
        fun defaultClientCmdId(): String = "cmd-${Uuid.random()}"
    }
}
