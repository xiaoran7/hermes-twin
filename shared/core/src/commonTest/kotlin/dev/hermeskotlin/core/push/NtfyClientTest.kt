package dev.hermeskotlin.core.push

import dev.hermeskotlin.core.network.createHttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class NtfyClientTest {

    private val topic = "hp-0123456789abcdef0123456789abcdef"

    private fun client(body: String, seen: MutableList<String> = mutableListOf()) = NtfyClient(
        createHttpClient(MockEngine { request -> seen += request.url.toString(); respond(body) }),
    )

    @Test
    fun readsOnlyMessagesOfItsOwnTopic() = runTest {
        val urls = mutableListOf<String>()
        val body = listOf(
            """{"id":"o1","event":"open","topic":"$topic"}""",
            """{"id":"m1","event":"message","topic":"$topic","message":"one"}""",
            """{"id":"m2","event":"message","topic":"hp-ffffffffffffffffffffffffffffffff","message":"other"}""",
            "not json",
            """{"id":"m3","event":"keepalive","topic":"$topic"}""",
        ).joinToString("\n")
        val events = client(body, urls).subscribe("https://ntfy.example", topic, sinceSeconds = 1_700_000_000L).toList()
        assertEquals(listOf("one"), events.map { it.message })
        // A time, which ntfy defines for any value; a message id that left the cache is undefined.
        assertTrue(urls.single().endsWith("/$topic/json?since=1700000000"))
    }

    @Test
    fun aFirstReadAsksForEverythingHeld() = runTest {
        val urls = mutableListOf<String>()
        client("", urls).subscribe("https://ntfy.example", topic, sinceSeconds = null).toList()
        // ntfy refuses since=now with a 400.
        assertTrue(urls.single().endsWith("/$topic/json?since=all"))
    }

    @Test
    fun anEndlessLineIsRefusedNotBuffered() = runTest {
        val huge = "x".repeat(200_000)
        assertFailsWith<Exception> { client(huge).subscribe("https://ntfy.example", topic, null).toList() }
    }

    @Test
    fun onlyPushTopicsAreAddressed() = runTest {
        assertFailsWith<IllegalArgumentException> { client("").subscribe("https://ntfy.example", "../admin", null).toList() }
    }

    @Test
    fun customSelfHostedServerIsNormalizedAndInvalidFallsBackToDefault() {
        assertEquals("https://ntfy.example.com", NtfyClient.resolveServer("  https://ntfy.example.com/  "))
        assertEquals("https://push.example.org:8443", NtfyClient.resolveServer("https://push.example.org:8443/"))
        assertEquals(NtfyClient.DEFAULT_SERVER, NtfyClient.resolveServer(""))
        assertEquals(NtfyClient.DEFAULT_SERVER, NtfyClient.resolveServer("   "))
        assertEquals(NtfyClient.DEFAULT_SERVER, NtfyClient.resolveServer("http://ntfy.example.com"))
        assertEquals(NtfyClient.DEFAULT_SERVER, NtfyClient.resolveServer("https://ntfy.sh/path"))
    }

    @Test
    fun authTokenIsSentOnlyOverHttpsAndSupportsExplicitScheme() = runTest {
        val headers = mutableListOf<String?>()
        val authClient = NtfyClient(
            createHttpClient(
                MockEngine { request ->
                    headers += request.headers["Authorization"]
                    respond("")
                },
            ),
        )
        authClient.subscribe("https://ntfy.example.com", topic, null, authToken = "tk_secret_123").toList()
        authClient.subscribe("https://ntfy.example.com", topic, null, authToken = "Basic dXNlcjpwYXNz").toList()
        authClient.subscribe("http://ntfy.example.com", topic, null, authToken = "tk_secret_123").toList()
        authClient.subscribe("https://ntfy.example.com", topic, null, authToken = "   ").toList()
        assertEquals(listOf("Bearer tk_secret_123", "Basic dXNlcjpwYXNz", null, null), headers)
    }
}
