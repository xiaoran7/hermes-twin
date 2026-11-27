package dev.hermeskotlin.ui.agenthub

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import dev.hermeskotlin.core.agenthub.AgentHubAuthExpiredReason
import dev.hermeskotlin.core.agenthub.AgentHubClient
import dev.hermeskotlin.core.agenthub.AgentHubConfig
import dev.hermeskotlin.core.agenthub.AgentHubConfigStore
import dev.hermeskotlin.core.agenthub.AgentHubRepository
import dev.hermeskotlin.core.agenthub.AgentHubSession
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AgentHubViewModelTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")

    @BeforeTest
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun invalidUrlSetsOnlyConfigUrlErrorWithoutDuplicatingLoginError() = runTest(dispatcher) {
        val client = AgentHubClient(
            createHttpClient(
                MockEngine(
                    MockEngineConfig().apply {
                        this.dispatcher = this@AgentHubViewModelTest.dispatcher
                        addHandler { respond("""{}""", HttpStatusCode.OK, jsonHeaders) }
                    },
                ),
            ),
        )
        val repo = AgentHubRepository(client, AgentHubConfigStore(InMemoryKeyValueStore()))
        val vm = AgentHubViewModel(repo)

        vm.loginWithPassword(baseUrl = "http://public.example.com", email = "a@b.com", password = "pw")

        assertNotNull(vm.state.value.configUrlError)
        assertNull(vm.state.value.loginError, "URL error must not be duplicated into loginError.")
    }

    @Test
    fun session401HidesSignedInBannerStopsPollingAndPrefillsReauthSheet() = runTest(dispatcher) {
        val client = AgentHubClient(
            createHttpClient(
                MockEngine(
                    MockEngineConfig().apply {
                        this.dispatcher = this@AgentHubViewModelTest.dispatcher
                        addHandler {
                            respond("""{"error":"expired"}""", HttpStatusCode.Unauthorized, jsonHeaders)
                        }
                    },
                ),
            ),
        )
        val store = AgentHubConfigStore(InMemoryKeyValueStore())
        val repo = AgentHubRepository(client, store)
        repo.saveConfig(
            AgentHubConfig(
                baseUrl = "https://hub.example.com",
                sessionCookie = "__Host-agent_pulse_session=stale",
                accountEmail = "alice@example.com",
            ),
        )
        val vm = AgentHubViewModel(repo)
        assertTrue(vm.state.value.isSignedInWithCookie)

        vm.refreshNow()

        assertTrue(vm.state.value.isSessionExpired)
        assertEquals(AgentHubAuthExpiredReason.CookieSessionExpired, vm.state.value.authExpiredReason)
        assertFalse(vm.state.value.isSignedInWithCookie, "Expired session must never report isSignedInWithCookie=true.")
        assertNull(vm.state.value.errorMessage, "Structured expired banner replaces raw error string.")

        vm.openConfigSheetForReauth()
        assertTrue(vm.state.value.showConfigSheet)
        assertEquals(AgentHubAuthMode.Account, vm.state.value.authMode)
        assertEquals("https://hub.example.com", vm.gatewayUrlField.text.toString())
        assertEquals("alice@example.com", vm.emailField.text.toString())
        assertEquals("", vm.passwordField.text.toString())
    }

    @Test
    fun manualRefreshIsCancelledOnSignOutAndCannotRepopulateState() = runTest(dispatcher) {
        val refreshStarted = CompletableDeferred<Unit>()
        val refreshGate = CompletableDeferred<Unit>()
        val client = AgentHubClient(
            createHttpClient(
                MockEngine(
                    MockEngineConfig().apply {
                        this.dispatcher = this@AgentHubViewModelTest.dispatcher
                        addHandler { request ->
                            when (request.url.encodedPath) {
                                "/v3/remote/sessions" -> {
                                    refreshStarted.complete(Unit)
                                    refreshGate.await()
                                    respond(
                                        """{"runners":[{"runner_id":"r1","host_name":"stale-box","online":true}],"sessions":[]}""",
                                        HttpStatusCode.OK,
                                        jsonHeaders,
                                    )
                                }
                                "/v1/auth/logout" -> respond("""{"ok":true}""", HttpStatusCode.OK, jsonHeaders)
                                else -> respond("""{}""", HttpStatusCode.OK, jsonHeaders)
                            }
                        }
                    },
                ),
            ),
        )
        val store = AgentHubConfigStore(InMemoryKeyValueStore())
        val repo = AgentHubRepository(client, store)
        repo.saveConfig(
            AgentHubConfig(
                baseUrl = "https://hub.example.com",
                sessionCookie = "__Host-agent_pulse_session=tok-live",
                accountEmail = "alice@example.com",
            ),
        )
        val vm = AgentHubViewModel(repo)

        vm.refreshNow()
        refreshStarted.await()

        vm.signOut()
        refreshGate.complete(Unit)

        assertTrue(vm.state.value.snapshot.runners.isEmpty(), "Cancelled manual refresh must never repopulate snapshot after signOut.")
        assertEquals("", vm.state.value.config.sessionCookie)
        assertNull(vm.state.value.errorMessage)
    }

    @Test
    fun configBusyGuardBlocksConcurrentConfigOperations() = runTest(dispatcher) {
        val loginGate = CompletableDeferred<Unit>()
        var testCalls = 0
        val client = AgentHubClient(
            createHttpClient(
                MockEngine(
                    MockEngineConfig().apply {
                        this.dispatcher = this@AgentHubViewModelTest.dispatcher
                        addHandler { request ->
                            when (request.url.encodedPath) {
                                "/v1/auth/login" -> {
                                    loginGate.await()
                                    respond(
                                        """{"email":"alice@example.com"}""",
                                        HttpStatusCode.OK,
                                        headersOf(
                                            HttpHeaders.ContentType to listOf("application/json"),
                                            HttpHeaders.SetCookie to listOf("__Host-agent_pulse_session=ok; Secure; Path=/"),
                                        ),
                                    )
                                }
                                "/v3/remote/sessions" -> {
                                    testCalls++
                                    respond("""{"runners":[],"sessions":[]}""", HttpStatusCode.OK, jsonHeaders)
                                }
                                else -> respond("""{}""", HttpStatusCode.OK, jsonHeaders)
                            }
                        }
                    },
                ),
            ),
        )
        val repo = AgentHubRepository(client, AgentHubConfigStore(InMemoryKeyValueStore()))
        val vm = AgentHubViewModel(repo)
        vm.gatewayUrlField.setTextAndPlaceCursorAtEnd("https://hub.example.com")
        vm.bearerTokenField.setTextAndPlaceCursorAtEnd("tok-1")

        vm.loginWithPassword("https://hub.example.com", "alice@example.com", "pw")
        assertTrue(vm.state.value.isConfigBusy)

        // While sign-in is in flight, testConnection, saveConfigAndConnect, signOut, clearConfig must all be blocked.
        vm.testConfigConnection()
        vm.saveConfigAndConnect()
        vm.signOut()
        vm.clearConfig()
        assertEquals(0, testCalls)
        assertTrue(vm.state.value.isSigningIn)

        loginGate.complete(Unit)
        assertFalse(vm.state.value.isConfigBusy)
        vm.stopPolling()
    }

    @Test
    fun inFlightLoginCompletingAfterLeavingScreenDoesNotStartBackgroundPolling() = runTest(dispatcher) {
        val loginGate = CompletableDeferred<Unit>()
        var snapshotPolls = 0
        val client = AgentHubClient(
            createHttpClient(
                MockEngine(
                    MockEngineConfig().apply {
                        this.dispatcher = this@AgentHubViewModelTest.dispatcher
                        addHandler { request ->
                            when (request.url.encodedPath) {
                                "/v1/auth/login" -> {
                                    loginGate.await()
                                    respond(
                                        """{"email":"alice@example.com"}""",
                                        HttpStatusCode.OK,
                                        headersOf(
                                            HttpHeaders.ContentType to listOf("application/json"),
                                            HttpHeaders.SetCookie to listOf("__Host-agent_pulse_session=ok; Secure; Path=/"),
                                        ),
                                    )
                                }
                                "/v3/remote/sessions" -> {
                                    snapshotPolls++
                                    respond("""{"runners":[],"sessions":[]}""", HttpStatusCode.OK, jsonHeaders)
                                }
                                else -> respond("""{}""", HttpStatusCode.OK, jsonHeaders)
                            }
                        }
                    },
                ),
            ),
        )
        val repo = AgentHubRepository(client, AgentHubConfigStore(InMemoryKeyValueStore()))
        val vm = AgentHubViewModel(repo)

        vm.onScreenStarted()
        vm.loginWithPassword("https://hub.example.com", "alice@example.com", "pw")
        // User leaves screen before login completes.
        vm.stopPolling()
        val pollsAfterStop = snapshotPolls

        loginGate.complete(Unit)

        assertEquals(pollsAfterStop, snapshotPolls, "Completing login while off-screen must not start background snapshot polling.")
    }

    @Test
    fun session401ResetsIsLoadingTranscriptSpinnerImmediately() = runTest(dispatcher) {
        val eventsGate = CompletableDeferred<Unit>()
        val client = AgentHubClient(
            createHttpClient(
                MockEngine(
                    MockEngineConfig().apply {
                        this.dispatcher = this@AgentHubViewModelTest.dispatcher
                        addHandler { request ->
                            when (request.url.encodedPath) {
                                "/v3/remote/events" -> {
                                    eventsGate.await()
                                    respond("""{"error":"expired"}""", HttpStatusCode.Unauthorized, jsonHeaders)
                                }
                                "/v3/remote/sessions/r1/s1" ->
                                    respond("""{"error":"expired"}""", HttpStatusCode.Unauthorized, jsonHeaders)
                                else -> respond("""{"error":"expired"}""", HttpStatusCode.Unauthorized, jsonHeaders)
                            }
                        }
                    },
                ),
            ),
        )
        val repo = AgentHubRepository(client, AgentHubConfigStore(InMemoryKeyValueStore()))
        repo.saveConfig(
            AgentHubConfig(
                baseUrl = "https://hub.example.com",
                sessionCookie = "__Host-agent_pulse_session=stale",
                accountEmail = "alice@example.com",
            ),
        )
        val vm = AgentHubViewModel(repo)
        vm.onScreenStarted()
        vm.openSession(AgentHubSession(runnerId = "r1", hubSessionId = "s1", provider = "codex"))

        assertTrue(vm.state.value.isSessionExpired)
        assertFalse(vm.state.value.isLoadingTranscript, "401 expiry must immediately clear isLoadingTranscript spinner.")
        eventsGate.complete(Unit)
        vm.stopPolling()
    }
}
