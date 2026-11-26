package dev.hermeskotlin.core.agenthub

import dev.hermeskotlin.core.gateway.CF_ACCESS_CLIENT_ID
import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AgentHubAuthTest {

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
    private val fixedNowMs = 1_764_135_000_000L // 2025-11-26 UTC

    @Test
    fun validatesPlainHttpHostRestrictionsAndRejectsUrlUserinfo() = runTest {
        assertFailsWith<AgentHubException.InvalidUrl> {
            validateAgentHubEndpoint("https://user:pass@agenthub.example.com")
        }
        assertFailsWith<AgentHubException.InvalidUrl> {
            validateAgentHubEndpoint("http://admin@127.0.0.1:3101")
        }

        // Allowed private / loopback / Tailnet hosts
        assertTrue(isAllowedPlainHttpHost("localhost"))
        assertTrue(isAllowedPlainHttpHost("127.0.0.1"))
        assertTrue(isAllowedPlainHttpHost("10.0.0.5"))
        assertTrue(isAllowedPlainHttpHost("100.64.0.1"))
        assertTrue(isAllowedPlainHttpHost("100.127.255.254"))
        assertTrue(isAllowedPlainHttpHost("172.16.0.1"))
        assertTrue(isAllowedPlainHttpHost("172.31.255.254"))
        assertTrue(isAllowedPlainHttpHost("192.168.1.20"))
        assertTrue(isAllowedPlainHttpHost("169.254.10.2"))
        assertTrue(isAllowedPlainHttpHost("box.tail123.ts.net"))
        assertTrue(isAllowedPlainHttpHost("::1"))
        assertTrue(isAllowedPlainHttpHost("[0:0:0:0:0:0:0:1]"))
        assertTrue(isAllowedPlainHttpHost("fc00::1"))
        assertTrue(isAllowedPlainHttpHost("fd12:3456::1"))
        assertTrue(isAllowedPlainHttpHost("fe80::1"))
        assertTrue(isAllowedPlainHttpHost("febf::1234"))
        assertTrue(isAllowedPlainHttpHost("::ffff:100.64.0.10"))

        // Rejected public / malformed / non-Tailnet 100.x / non-private IPv6 hosts
        assertFalse(isAllowedPlainHttpHost("100.63.255.255"))
        assertFalse(isAllowedPlainHttpHost("100.128.0.1"))
        assertFalse(isAllowedPlainHttpHost("0127.0.0.1"))
        assertFalse(isAllowedPlainHttpHost("+127.0.0.1"))
        assertFalse(isAllowedPlainHttpHost("100.064.0.1"))
        assertFalse(isAllowedPlainHttpHost("203.0.113.10"))
        assertFalse(isAllowedPlainHttpHost("fe00::1"))
        assertFalse(isAllowedPlainHttpHost("fec0::1"))
        assertFalse(isAllowedPlainHttpHost("2001:db8::1"))
        assertFalse(isAllowedPlainHttpHost("fc:nothex"))
        assertFalse(isAllowedPlainHttpHost(".local"))
        assertFalse(isAllowedPlainHttpHost("agenthub.example.com"))
    }

    @Test
    fun parseAgentHubSessionCookieExtractsValidPairsAndRejectsMalformedOrExpiredValues() {
        assertEquals(
            "__Host-agent_pulse_session=tok-prod.123_ABC",
            parseAgentHubSessionCookie(
                listOf(
                    "csrf_token=ignore-me; Path=/",
                    "__Host-agent_pulse_session=tok-prod.123_ABC; HttpOnly; Secure; SameSite=Lax; Path=/; Max-Age=86400",
                ),
                nowEpochMs = fixedNowMs,
            ),
        )
        assertEquals(
            "agent_pulse_session=lan-tok-42",
            parseAgentHubSessionCookie(
                listOf("agent_pulse_session=lan-tok-42; HttpOnly; Path=/"),
                nowEpochMs = fixedNowMs,
            ),
        )
        // Prefers __Host-agent_pulse_session when both cookie names are sent over HTTPS.
        assertEquals(
            "__Host-agent_pulse_session=host-win",
            parseAgentHubSessionCookie(
                listOf(
                    "agent_pulse_session=plain-lose; Path=/",
                    "__Host-agent_pulse_session=host-win; HttpOnly; Secure; Path=/",
                ),
                allowHostPrefix = true,
                nowEpochMs = fixedNowMs,
            ),
        )
        // Rejects empty, whitespace, control characters, quotes, wrong names, and Max-Age=0 clearing cookies.
        assertNull(parseAgentHubSessionCookie(emptyList(), nowEpochMs = fixedNowMs))
        assertNull(parseAgentHubSessionCookie(listOf("other_cookie=abc; Path=/"), nowEpochMs = fixedNowMs))
        assertNull(parseAgentHubSessionCookie(listOf("__Host-agent_pulse_session=; HttpOnly; Secure; Path=/"), nowEpochMs = fixedNowMs))
        assertNull(parseAgentHubSessionCookie(listOf("agent_pulse_session=   ; Path=/"), nowEpochMs = fixedNowMs))
        assertNull(parseAgentHubSessionCookie(listOf("agent_pulse_session=bad value; Path=/"), nowEpochMs = fixedNowMs))
        assertNull(parseAgentHubSessionCookie(listOf("agent_pulse_session=bad\tvalue; Path=/"), nowEpochMs = fixedNowMs))
        assertNull(parseAgentHubSessionCookie(listOf("agent_pulse_session=bad\r\nEvil: 1; Path=/"), nowEpochMs = fixedNowMs))
        assertNull(parseAgentHubSessionCookie(listOf("agent_pulse_session=bad\u0000tok; Path=/"), nowEpochMs = fixedNowMs))
        assertNull(parseAgentHubSessionCookie(listOf("__Host-agent_pulse_session=cleared; Max-Age=0; Path=/"), nowEpochMs = fixedNowMs))
        assertEquals("", sanitizeAgentHubSessionCookie("agent_pulse_session=tok;injected=1"))
    }

    @Test
    fun parseAgentHubSessionCookieHandlesClearingHeadersLastHeaderWinsAndHttpScheme() {
        // Last header wins for same cookie name.
        assertEquals(
            "agent_pulse_session=newer-tok",
            parseAgentHubSessionCookie(
                listOf(
                    "agent_pulse_session=older-tok; Path=/",
                    "agent_pulse_session=newer-tok; Path=/",
                ),
                nowEpochMs = fixedNowMs,
            ),
        )

        // Later Max-Age=0 clears earlier valid cookie in the same slot.
        assertNull(
            parseAgentHubSessionCookie(
                listOf(
                    "__Host-agent_pulse_session=valid-1; Secure; Path=/",
                    "__Host-agent_pulse_session=stale; Max-Age=0; Secure; Path=/",
                ),
                nowEpochMs = fixedNowMs,
            ),
        )

        // Later empty value clears earlier valid cookie in the same slot.
        assertNull(
            parseAgentHubSessionCookie(
                listOf(
                    "agent_pulse_session=valid-2; Path=/",
                    "agent_pulse_session=; Path=/",
                ),
                nowEpochMs = fixedNowMs,
            ),
        )

        // Later epoch/past Expires clears earlier valid cookie in the same slot.
        assertNull(
            parseAgentHubSessionCookie(
                listOf(
                    "__Host-agent_pulse_session=valid-3; Secure; Path=/",
                    "__Host-agent_pulse_session=deleted; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/",
                ),
                nowEpochMs = fixedNowMs,
            ),
        )
        assertNull(
            parseAgentHubSessionCookie(
                listOf(
                    "agent_pulse_session=valid-4; Path=/",
                    "agent_pulse_session=deleted; Expires=Thu, 01-Jan-1970 00:00:00 GMT; Path=/",
                ),
                nowEpochMs = fixedNowMs,
            ),
        )

        // RFC 6265 §5.3: positive Max-Age overrides an older Expires header.
        assertEquals(
            "agent_pulse_session=max-age-wins",
            parseAgentHubSessionCookie(
                listOf("agent_pulse_session=max-age-wins; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Max-Age=3600; Path=/"),
                nowEpochMs = fixedNowMs,
            ),
        )

        // Clearing __Host- slot falls back to still-valid plain cookie slot.
        assertEquals(
            "agent_pulse_session=fallback-plain",
            parseAgentHubSessionCookie(
                listOf(
                    "__Host-agent_pulse_session=old-host; Secure; Path=/",
                    "agent_pulse_session=fallback-plain; Path=/",
                    "__Host-agent_pulse_session=; Max-Age=0; Secure; Path=/",
                ),
                allowHostPrefix = true,
                nowEpochMs = fixedNowMs,
            ),
        )

        // Plain HTTP (allowHostPrefix = false) skips __Host- and selects plain cookie when both exist.
        assertEquals(
            "agent_pulse_session=lan-plain",
            parseAgentHubSessionCookie(
                listOf(
                    "__Host-agent_pulse_session=https-only; Secure; Path=/",
                    "agent_pulse_session=lan-plain; Path=/",
                ),
                allowHostPrefix = false,
                nowEpochMs = fixedNowMs,
            ),
        )
        // Plain HTTP returns null if server only sent __Host-.
        assertNull(
            parseAgentHubSessionCookie(
                listOf("__Host-agent_pulse_session=https-only; Secure; Path=/"),
                allowHostPrefix = false,
                nowEpochMs = fixedNowMs,
            ),
        )
    }

    @Test
    fun loginOverPlainHttpSelectsPlainCookieWhenDualCookiesSentAndRejectsHostOnly() = runTest {
        var attempt = 0
        val client = AgentHubClient(
            createHttpClient(
                MockEngine {
                    when (++attempt) {
                        1 -> respond(
                            content = """{"email":"lan@example.com"}""",
                            status = HttpStatusCode.OK,
                            headers = headersOf(
                                HttpHeaders.ContentType to listOf("application/json"),
                                HttpHeaders.SetCookie to listOf(
                                    "__Host-agent_pulse_session=https-only; HttpOnly; Secure; Path=/",
                                    "agent_pulse_session=plain-lan-ok; HttpOnly; Path=/",
                                ),
                            ),
                        )
                        else -> respond(
                            content = """{"email":"lan@example.com"}""",
                            status = HttpStatusCode.OK,
                            headers = headersOf(
                                HttpHeaders.ContentType to listOf("application/json"),
                                HttpHeaders.SetCookie to listOf(
                                    "__Host-agent_pulse_session=https-only; HttpOnly; Secure; Path=/",
                                ),
                            ),
                        )
                    }
                },
            ),
            clock = { fixedNowMs },
        )

        val dualResult = client.login("http://100.64.0.10:3101", "lan@example.com", "pw")
        assertEquals("agent_pulse_session=plain-lan-ok", dualResult.sessionCookie)

        assertFailsWith<AgentHubException.InsecureTransport> {
            client.login("http://100.64.0.10:3101", "lan@example.com", "pw")
        }
    }

    @Test
    fun loginExtractsHostCookieAndSendsCookieHeaderOnRemoteSessions() = runTest {
        var loginBody: String? = null
        var loginAuthHeader: String? = null
        var loginCookieHeader: String? = null
        var loginCfId: String? = null
        var sessionsCookieHeader: String? = null
        var sessionsAuthHeader: String? = null
        var meCookieHeader: String? = null
        var logoutCookieHeader: String? = null

        val client = AgentHubClient(
            createHttpClient(
                MockEngine { request ->
                    when (request.url.encodedPath) {
                        "/v1/auth/login" -> {
                            assertEquals(HttpMethod.Post, request.method)
                            loginBody = request.body.toByteArray().decodeToString()
                            loginAuthHeader = request.headers[HttpHeaders.Authorization]
                            loginCookieHeader = request.headers[HttpHeaders.Cookie]
                            loginCfId = request.headers[CF_ACCESS_CLIENT_ID]
                            respond(
                                content = """{"user":{"email":"dev@example.com","display_name":"Dev User"}}""",
                                status = HttpStatusCode.OK,
                                headers = headersOf(
                                    HttpHeaders.ContentType to listOf("application/json"),
                                    HttpHeaders.SetCookie to listOf(
                                        "__Host-agent_pulse_session=sess-live-777; HttpOnly; Secure; SameSite=Lax; Path=/",
                                    ),
                                ),
                            )
                        }
                        "/v3/remote/sessions" -> {
                            sessionsCookieHeader = request.headers[HttpHeaders.Cookie]
                            sessionsAuthHeader = request.headers[HttpHeaders.Authorization]
                            respond(
                                """{"runners":[{"runner_id":"r1","host_name":"workstation","online":true}],"sessions":[]}""",
                                HttpStatusCode.OK,
                                jsonHeaders,
                            )
                        }
                        "/v1/auth/me" -> {
                            meCookieHeader = request.headers[HttpHeaders.Cookie]
                            respond(
                                """{"user":{"email":"dev@example.com","display_name":"Dev User"}}""",
                                HttpStatusCode.OK,
                                jsonHeaders,
                            )
                        }
                        "/v1/auth/logout" -> {
                            logoutCookieHeader = request.headers[HttpHeaders.Cookie]
                            respond("""{"error":"unauthorized"}""", HttpStatusCode.Unauthorized, jsonHeaders)
                        }
                        else -> respond("""{}""", HttpStatusCode.NotFound, jsonHeaders)
                    }
                },
            ),
        )

        val login = client.login(
            baseUrl = "https://agenthub.example.com/",
            email = "  dev@example.com  ",
            password = "super-secret-password",
            cfAccessClientId = "cf-id.access",
            cfAccessClientSecret = "cf-sec",
        )

        val parsedLogin = HermesJson.parseToJsonElement(loginBody!!).jsonObject
        assertEquals(setOf("email", "password"), parsedLogin.keys, "Login JSON must contain ONLY email and password.")
        assertEquals("dev@example.com", parsedLogin["email"]?.jsonPrimitive?.content)
        assertEquals("super-secret-password", parsedLogin["password"]?.jsonPrimitive?.content)
        assertNull(loginAuthHeader, "Login must not send Authorization header.")
        assertNull(loginCookieHeader, "Login must not send stale Cookie header.")
        assertEquals("cf-id.access", loginCfId)

        assertEquals("__Host-agent_pulse_session=sess-live-777", login.sessionCookie)
        assertEquals("dev@example.com", login.email)
        assertEquals("Dev User", login.displayName)

        val cookieConfig = AgentHubConfig(
            baseUrl = "https://agenthub.example.com",
            sessionCookie = login.sessionCookie,
            accountEmail = login.email,
        )
        assertTrue(cookieConfig.isConfigured)

        val snapshot = client.fetchSnapshot(cookieConfig)
        assertEquals(1, snapshot.runners.size)
        assertEquals("__Host-agent_pulse_session=sess-live-777", sessionsCookieHeader)
        assertNull(sessionsAuthHeader, "Cookie auth should not send an Authorization header.")

        val me = client.fetchCurrentAccount(cookieConfig)
        assertEquals("dev@example.com", me.email)
        assertEquals("__Host-agent_pulse_session=sess-live-777", meCookieHeader)

        // Best-effort logout must ignore 401 cleanly.
        client.logout(cookieConfig)
        assertEquals("__Host-agent_pulse_session=sess-live-777", logoutCookieHeader)
    }

    @Test
    fun rejectsHostPrefixedCookieOverPlainHttpAndAllowsPlainCookieOnLoopback() = runTest {
        var calls = 0
        var seenCookie: String? = null
        var seenCf: String? = null

        val client = AgentHubClient(
            createHttpClient(
                MockEngine { request ->
                    calls++
                    seenCookie = request.headers[HttpHeaders.Cookie]
                    seenCf = request.headers[CF_ACCESS_CLIENT_ID]
                    respond("""{"runners":[],"sessions":[]}""", HttpStatusCode.OK, jsonHeaders)
                },
            ),
        )

        assertFailsWith<AgentHubException.InsecureTransport> {
            client.fetchSnapshot(
                AgentHubConfig(
                    baseUrl = "http://127.0.0.1:3101",
                    sessionCookie = "__Host-agent_pulse_session=secret-https-only",
                ),
            )
        }
        assertEquals(0, calls, "__Host- session cookie must NEVER be transmitted over plain HTTP.")

        client.fetchSnapshot(
            AgentHubConfig(
                baseUrl = "http://100.64.0.10:3101",
                sessionCookie = "agent_pulse_session=tailnet-ok",
                cfClientId = "cf-id.access",
                cfClientSecret = "cf-sec",
            ),
        )
        assertEquals(1, calls)
        assertEquals("agent_pulse_session=tailnet-ok", seenCookie)
        assertNull(seenCf, "CF-Access headers must not leak over plain HTTP.")
    }

    @Test
    fun loginHandles401429AndMissingSetCookieErrors() = runTest {
        var attempt = 0
        val client = AgentHubClient(
            createHttpClient(
                MockEngine {
                    when (++attempt) {
                        1 -> respond(
                            """{"error":"invalid_credentials"}""",
                            HttpStatusCode.Unauthorized,
                            jsonHeaders,
                        )
                        2 -> respond(
                            """{"error":"login_rate_limited"}""",
                            HttpStatusCode.TooManyRequests,
                            headersOf(
                                HttpHeaders.ContentType to listOf("application/json"),
                                HttpHeaders.RetryAfter to listOf("60"),
                            ),
                        )
                        else -> respond("""{"ok":true}""", HttpStatusCode.OK, jsonHeaders)
                    }
                },
            ),
        )

        val authErr = assertFailsWith<AgentHubException.Authentication> {
            client.login("https://agenthub.example.com", "dev@example.com", "wrong-pass")
        }
        assertEquals(401, authErr.statusCode)
        assertTrue("invalid_credentials" in (authErr.message ?: ""))

        val rateErr = assertFailsWith<AgentHubException.RateLimited> {
            client.login("https://agenthub.example.com", "dev@example.com", "wrong-pass")
        }
        assertEquals(429, rateErr.statusCode)
        assertEquals(60L, rateErr.retryAfterSeconds)
        assertTrue("login_rate_limited" in (rateErr.message ?: ""))

        assertFailsWith<AgentHubException.InvalidResponse> {
            client.login("https://agenthub.example.com", "dev@example.com", "good-pass")
        }
    }

    @Test
    fun configStoreClearsCookieAndStaleEmailOnOriginChangeIncludingBlankCookie() = runTest {
        val kv = InMemoryKeyValueStore()
        val store = AgentHubConfigStore(kv)

        val initial = store.save(
            AgentHubConfig(
                baseUrl = "https://hub-a.example.com",
                sessionCookie = "__Host-agent_pulse_session=cookie-a",
                accountEmail = "alice@example.com",
            ),
        )
        assertEquals("__Host-agent_pulse_session=cookie-a", initial.sessionCookie)

        // Same-origin normalization (:443 + trailing slash) keeps the active cookie and email.
        val sameOrigin = store.save(initial.copy(baseUrl = "https://hub-a.example.com:443/"))
        assertEquals("__Host-agent_pulse_session=cookie-a", sameOrigin.sessionCookie)
        assertEquals("alice@example.com", sameOrigin.accountEmail)

        // Switching to a different origin without a fresh cookie MUST wipe sessionCookie and accountEmail.
        val switchedHost = store.save(sameOrigin.copy(baseUrl = "https://hub-b.example.com"))
        assertEquals("", switchedHost.sessionCookie)
        assertEquals("", switchedHost.accountEmail)

        // Even when sessionCookie is already blank (e.g. after 401), origin change clears carried-over accountEmail.
        val expiredOnA = store.save(
            AgentHubConfig(
                baseUrl = "https://hub-a.example.com",
                sessionCookie = "",
                accountEmail = "alice@example.com",
            ),
        )
        assertEquals("alice@example.com", expiredOnA.accountEmail)
        val movedToBStaleEmail = store.save(expiredOnA.copy(baseUrl = "https://hub-b.example.com"))
        assertEquals("", movedToBStaleEmail.accountEmail)

        // Explicitly supplying a new email for the new origin is preserved.
        val movedToCExplicitEmail = store.save(
            AgentHubConfig(
                baseUrl = "https://hub-c.example.com",
                sessionCookie = "",
                accountEmail = "carol@example.com",
            ),
        )
        assertEquals("carol@example.com", movedToCExplicitEmail.accountEmail)
    }
}
