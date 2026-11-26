package dev.hermeskotlin.core.agenthub

import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AgentHubRepositoryAuthTest {

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")

    private fun TestScope.mockClient(
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): AgentHubClient = AgentHubClient(
        createHttpClient(
            MockEngine(
                MockEngineConfig().apply {
                    dispatcher = StandardTestDispatcher(testScheduler)
                    addHandler(handler)
                },
            ),
        ),
    )

    @Test
    fun repositoryLoginNeverPersistsPasswordAndNormalizesBaseUrl() = runTest {
        val kv = InMemoryKeyValueStore()
        val store = AgentHubConfigStore(kv)
        var logoutCalled = false

        val client = mockClient { request ->
            when (request.url.encodedPath) {
                "/v1/auth/login" -> respond(
                    """{"email":"bob@example.com"}""",
                    HttpStatusCode.OK,
                    headersOf(
                        HttpHeaders.ContentType to listOf("application/json"),
                        HttpHeaders.SetCookie to listOf("__Host-agent_pulse_session=cookie-b; HttpOnly; Secure; Path=/"),
                    ),
                )
                "/v1/auth/logout" -> {
                    logoutCalled = true
                    respond("""{"ok":true}""", HttpStatusCode.OK, jsonHeaders)
                }
                else -> respond("""{"runners":[],"sessions":[]}""", HttpStatusCode.OK, jsonHeaders)
            }
        }
        val repo = AgentHubRepository(client, store)
        val loginRes = repo.loginWithPassword(
            baseUrl = "https://hub-b.example.com/?ignored=1#frag",
            email = "bob@example.com",
            password = "never-persist-this-password",
        ).getOrThrow()

        assertEquals("__Host-agent_pulse_session=cookie-b", loginRes.sessionCookie)
        assertEquals("https://hub-b.example.com", repo.config.value.baseUrl)
        assertEquals("__Host-agent_pulse_session=cookie-b", repo.config.value.sessionCookie)
        assertEquals("bob@example.com", repo.config.value.accountEmail)
        val persistedRaw = kv.get(AgentHubConfigStore.STORAGE_KEY).orEmpty()
        assertFalse("never-persist-this-password" in persistedRaw, "Plaintext password must NEVER be persisted.")

        repo.signOut()
        assertTrue(logoutCalled)
        assertEquals("", repo.config.value.sessionCookie)
        assertEquals("", repo.config.value.accountEmail)
        assertEquals("https://hub-b.example.com", repo.config.value.baseUrl)
        assertFalse(repo.config.value.isConfigured)
    }

    @Test
    fun repository401OnCookieSessionClearsCookieKeepsEmailAndStopsPolling() = runTest {
        var sessionCalls = 0
        var return401 = false
        val kv = InMemoryKeyValueStore()
        val store = AgentHubConfigStore(kv)

        val client = mockClient { request ->
            when (request.url.encodedPath) {
                "/v3/remote/sessions" -> {
                    sessionCalls++
                    if (return401) {
                        respond("""{"error":"session_expired"}""", HttpStatusCode.Unauthorized, jsonHeaders)
                    } else {
                        respond(
                            """{"runners":[{"runner_id":"r1","host_name":"box","online":true}],"sessions":[]}""",
                            HttpStatusCode.OK,
                            jsonHeaders,
                        )
                    }
                }
                "/v1/auth/login" -> respond(
                    """{"email":"alice@example.com"}""",
                    HttpStatusCode.OK,
                    headersOf(
                        HttpHeaders.ContentType to listOf("application/json"),
                        HttpHeaders.SetCookie to listOf("__Host-agent_pulse_session=fresh-tok; Secure; Path=/"),
                    ),
                )
                else -> respond("""{}""", HttpStatusCode.OK, jsonHeaders)
            }
        }
        val repo = AgentHubRepository(client, store)
        repo.saveConfig(
            AgentHubConfig(
                baseUrl = "https://hub.example.com",
                sessionCookie = "__Host-agent_pulse_session=old-tok",
                accountEmail = "alice@example.com",
                pollIntervalSeconds = 5,
            ),
        )

        assertTrue(repo.refreshSnapshot().isSuccess)
        assertEquals(1, sessionCalls)
        assertFalse(repo.isSessionExpired.value)

        return401 = true
        val pollJob = repo.startSnapshotPolling(this)
        runCurrent()
        advanceTimeBy(30_000L)
        runCurrent()

        assertEquals(2, sessionCalls, "Poller must stop immediately after 401 instead of hammering the server.")
        assertTrue(repo.isSessionExpired.value)
        assertEquals(AgentHubAuthExpiredReason.CookieSessionExpired, repo.authExpiredReason.value)
        assertEquals("", repo.config.value.sessionCookie, "Stale session cookie must be cleared on 401.")
        assertEquals("https://hub.example.com", repo.config.value.baseUrl, "Gateway URL must be preserved for quick re-login.")
        assertEquals("alice@example.com", repo.config.value.accountEmail, "Account email must be preserved for quick re-login.")
        assertNull(repo.pollSnapshotIfIdle(), "Idle poll must no-op once session is expired.")

        // Persisted storage reflects cleared cookie with preserved baseUrl and email.
        val reloaded = AgentHubConfigStore(kv).load()
        assertEquals("", reloaded.sessionCookie)
        assertEquals("https://hub.example.com", reloaded.baseUrl)
        assertEquals("alice@example.com", reloaded.accountEmail)

        // Re-signing in clears expired state.
        return401 = false
        assertTrue(repo.loginWithPassword("https://hub.example.com", "alice@example.com", "pw").isSuccess)
        assertFalse(repo.isSessionExpired.value)
        assertNull(repo.authExpiredReason.value)
        pollJob.cancel()
    }

    @Test
    fun repository401OnBearerTokenPausesPollingAndMarksBearerRejected() = runTest {
        var sessionCalls = 0
        val client = mockClient {
            sessionCalls++
            respond("""{"error":"invalid_token"}""", HttpStatusCode.Unauthorized, jsonHeaders)
        }
        val repo = AgentHubRepository(client, AgentHubConfigStore(InMemoryKeyValueStore()))
        repo.saveConfig(
            AgentHubConfig(
                baseUrl = "https://hub.example.com",
                bearerToken = "bad-token",
                pollIntervalSeconds = 5,
            ),
        )

        val pollJob = repo.startSnapshotPolling(this)
        runCurrent()
        advanceTimeBy(30_000L)
        runCurrent()

        assertEquals(1, sessionCalls, "Bearer 401 must stop polling loop immediately.")
        assertTrue(repo.isSessionExpired.value)
        assertEquals(AgentHubAuthExpiredReason.BearerTokenRejected, repo.authExpiredReason.value)
        assertNull(repo.pollSnapshotIfIdle())
        pollJob.cancel()
    }

    @Test
    fun repositorySignOutAndClearConfigWipeLocallyBeforeNetworkFailureOrCancellation() = runTest {
        val kv = InMemoryKeyValueStore()
        val store = AgentHubConfigStore(kv)
        val logoutStarted = CompletableDeferred<Unit>()
        val logoutGate = CompletableDeferred<Unit>()
        var failLogoutWithException = false
        var logoutHits = 0

        val client = mockClient { request ->
            when (request.url.encodedPath) {
                "/v1/auth/logout" -> {
                    logoutHits++
                    if (failLogoutWithException) {
                        throw RuntimeException("network unreachable")
                    }
                    logoutStarted.complete(Unit)
                    logoutGate.await()
                    respond("""{"ok":true}""", HttpStatusCode.OK, jsonHeaders)
                }
                "/v3/remote/sessions" -> respond(
                    """{"runners":[{"runner_id":"r1","host_name":"box","online":true}],"sessions":[]}""",
                    HttpStatusCode.OK,
                    jsonHeaders,
                )
                else -> respond("""{}""", HttpStatusCode.OK, jsonHeaders)
            }
        }
        val repo = AgentHubRepository(client, store)
        repo.saveConfig(
            AgentHubConfig(
                baseUrl = "https://hub.example.com",
                sessionCookie = "__Host-agent_pulse_session=live-tok",
                accountEmail = "alice@example.com",
            ),
        )
        assertTrue(repo.refreshSnapshot().isSuccess)
        assertNotNull(repo.snapshot.value.runnerFor("r1"))

        // Cancel signOut() while remote /v1/auth/logout is suspended: local wipe MUST already have completed.
        val signOutJob = launch { repo.signOut() }
        logoutStarted.await()
        assertEquals("", repo.config.value.sessionCookie)
        assertEquals("", repo.config.value.accountEmail)
        assertTrue(repo.snapshot.value.runners.isEmpty())
        signOutJob.cancelAndJoin()

        val reloadedAfterCancel = AgentHubConfigStore(kv).load()
        assertEquals("", reloadedAfterCancel.sessionCookie)
        assertEquals("", reloadedAfterCancel.accountEmail)
        assertEquals("https://hub.example.com", reloadedAfterCancel.baseUrl)

        // Network failure during logout still completes local wipe cleanly.
        failLogoutWithException = true
        repo.saveConfig(
            AgentHubConfig(
                baseUrl = "https://hub.example.com",
                sessionCookie = "__Host-agent_pulse_session=tok-2",
                accountEmail = "alice@example.com",
            ),
        )
        repo.signOut()
        assertEquals("", repo.config.value.sessionCookie)
        assertEquals("", repo.config.value.accountEmail)

        // clearConfig() wipes everything locally AND attempts best-effort remote logout for cookie sessions.
        failLogoutWithException = false
        val hitsBeforeClear = logoutHits
        logoutGate.complete(Unit)
        repo.saveConfig(
            AgentHubConfig(
                baseUrl = "https://hub.example.com",
                sessionCookie = "__Host-agent_pulse_session=tok-3",
                accountEmail = "alice@example.com",
            ),
        )
        repo.clearConfig()
        assertEquals("", repo.config.value.baseUrl)
        assertEquals("", repo.config.value.sessionCookie)
        assertEquals(hitsBeforeClear + 1, logoutHits, "clearConfig must attempt server logout for cookie sessions.")
        assertNull(kv.get(AgentHubConfigStore.STORAGE_KEY))
    }

    @Test
    fun repositoryResetsInMemoryStateOnSaveConfigChangeAndBearerToCookieSwitch() = runTest {
        val client = mockClient { request ->
            when (request.url.encodedPath) {
                "/v3/remote/sessions" -> respond(
                    """{"runners":[{"runner_id":"r1","host_name":"box-a","online":true}],"sessions":[{"runner_id":"r1","hub_session_id":"s1","provider":"codex"}]}""",
                    HttpStatusCode.OK,
                    jsonHeaders,
                )
                "/v1/auth/login" -> respond(
                    """{"email":"alice@example.com"}""",
                    HttpStatusCode.OK,
                    headersOf(
                        HttpHeaders.ContentType to listOf("application/json"),
                        HttpHeaders.SetCookie to listOf("__Host-agent_pulse_session=cookie-alice; Secure; Path=/"),
                    ),
                )
                else -> respond("""{"events":[]}""", HttpStatusCode.OK, jsonHeaders)
            }
        }
        val repo = AgentHubRepository(client, AgentHubConfigStore(InMemoryKeyValueStore()))

        // 1. Seed Bearer config and populate in-memory snapshot + tracker.
        repo.saveConfig(AgentHubConfig(baseUrl = "https://hub.example.com", bearerToken = "tok-a"))
        assertTrue(repo.refreshSnapshot().isSuccess)
        repo.observeTranscript("r1", "s1")
        assertEquals(1, repo.snapshot.value.sessions.size)
        assertEquals(1, repo.trackedSessionCount())

        // 2. saveConfig with different bearer token resets snapshot and trackers.
        repo.saveConfig(AgentHubConfig(baseUrl = "https://hub.example.com", bearerToken = "tok-b"))
        assertTrue(repo.snapshot.value.sessions.isEmpty())
        assertEquals(0, repo.trackedSessionCount())

        // 3. Re-populate under Bearer token, then loginWithPassword on SAME origin: must reset (Bearer -> Cookie).
        assertTrue(repo.refreshSnapshot().isSuccess)
        repo.observeTranscript("r1", "s1")
        assertEquals(1, repo.snapshot.value.sessions.size)
        assertEquals(1, repo.trackedSessionCount())

        assertTrue(repo.loginWithPassword("https://hub.example.com", "alice@example.com", "pw").isSuccess)
        assertTrue(repo.snapshot.value.sessions.isEmpty(), "Switching Bearer -> Cookie on same origin must reset snapshot.")
        assertEquals(0, repo.trackedSessionCount(), "Switching Bearer -> Cookie on same origin must clear trackers.")
    }
}
