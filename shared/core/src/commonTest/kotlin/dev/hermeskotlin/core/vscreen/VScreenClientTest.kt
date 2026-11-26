package dev.hermeskotlin.core.vscreen

import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VScreenClientTest {

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
    private val pngBytes = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
    )

    private fun clientWith(
        now: () -> Long = { 1_700_000_000_000L },
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): VScreenClient = VScreenClient(createHttpClient(MockEngine(handler)), now = now)

    private fun bodyText(request: HttpRequestData): String =
        (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()

    @Test
    fun statusParsesStructuredFieldsAndSendsAuthAndSessionHeaders() = runTest {
        var seenAuth: String? = null
        var seenSession: String? = null
        var seenArgs: List<String> = emptyList()

        val client = clientWith { request ->
            assertEquals("/v2/run", request.url.encodedPath)
            seenAuth = request.headers[HttpHeaders.Authorization]
            seenSession = request.headers[VScreenClient.HEADER_SESSION]
            val parsed = HermesJson.parseToJsonElement(bodyText(request)).jsonObject
            seenArgs = parsed["args"]!!.jsonArray.map { it.jsonPrimitive.content }
            respond(
                """
                {
                  "ok": true,
                  "exit": 0,
                  "code": "OK",
                  "session": "work",
                  "ready": true,
                  "app_version": "1.4.2",
                  "privilege": "SHIZUKU",
                  "connection": "CONNECTED",
                  "accessibility_connected": true,
                  "display_id": 7,
                  "current_app": "com.android.settings",
                  "screen": "1080x2400@420dpi",
                  "user_takeover": false,
                  "user_stopped": false,
                  "keeps": [{"id": "k1"}],
                  "readiness": [
                    {"code": "SHIZUKU", "title": "Shizuku", "blocking": false},
                    {"code": "BATTERY", "title": "Battery optimization", "blocking": true}
                  ],
                  "resume_hint": "Screen holds settings",
                  "text": "ready"
                }
                """.trimIndent(),
                HttpStatusCode.OK,
                jsonHeaders,
            )
        }

        val config = VScreenConfig(
            endpointUrl = "http://127.0.0.1:18765/",
            token = "avs_test_token",
            defaultSession = "work",
        )
        val status = client.status(config)

        assertEquals("Bearer avs_test_token", seenAuth)
        assertEquals("work", seenSession)
        assertEquals(listOf("status"), seenArgs)
        assertTrue(status.reachable)
        assertTrue(status.ready)
        assertEquals("http://127.0.0.1:18765", status.endpointUrl)
        assertEquals("1.4.2", status.appVersion)
        assertEquals("SHIZUKU", status.privilege)
        assertEquals("CONNECTED", status.connection)
        assertTrue(status.accessibilityConnected)
        assertEquals(7, status.displayId)
        assertEquals("com.android.settings", status.currentApp)
        assertEquals(1, status.activeKeeps)
        assertEquals(listOf("Battery optimization"), status.blockingReasons)
        assertEquals("Screen holds settings", status.resumeHint)
        assertNull(status.error)
    }

    @Test
    fun localPortScanDiscoversActiveVScreenInstanceWhenEndpointBlank() = runTest {
        val probedPorts = mutableListOf<Int>()
        val client = clientWith { request ->
            if (request.url.encodedPath == "/v2/ping") {
                probedPorts += request.url.port
                if (request.url.port == 18767) {
                    respond(
                        """{"ok":true,"app":"agent-vscreen","version":"1.4.2","ready":true}""",
                        HttpStatusCode.OK,
                        jsonHeaders,
                    )
                } else {
                    throw RuntimeException("Connection refused")
                }
            } else {
                assertEquals(18767, request.url.port)
                assertEquals("/v2/run", request.url.encodedPath)
                respond(
                    """{"ok":true,"exit":0,"code":"OK","session":"default","text":"done"}""",
                    HttpStatusCode.OK,
                    jsonHeaders,
                )
            }
        }

        val config = VScreenConfig(endpointUrl = "", token = "tok", autoProbeLocalPorts = true)
        val result = client.observe(config, action = "apps")

        assertEquals(listOf(18765, 18766, 18767), probedPorts)
        assertTrue(result.ok)
        assertFalse(result.transportError)
        assertEquals("OK", result.code)
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun recoverableUiErrorCodesPreserveScreenshotsAndStayNonTransport() = runTest {
        val recoverableCodes = listOf(
            "NOT_FOUND",
            "AMBIGUOUS",
            "STALE_ELEMENT",
            "STEP_MISSED",
            "NO_CHANGE",
            "USER_TAKEOVER",
            "APP_PARKED",
            "BUSY",
            "APP_WITH_USER",
        )
        val expectedBase64 = Base64.encode(pngBytes)

        for (code in recoverableCodes) {
            val client = clientWith { request ->
                when (request.url.encodedPath) {
                    "/v2/run" -> respond(
                        """
                        {
                          "ok": false,
                          "exit": 1,
                          "code": "$code",
                          "next": "look",
                          "session": "default",
                          "screen": {
                            "app": "com.example.shop",
                            "width": 1080,
                            "height": 2400,
                            "image": "http://127.0.0.1:18765/v2/shot/frame_$code.png",
                            "elements": [{"n": 1, "text": "Search", "x": 200, "y": 300}]
                          },
                          "meanwhile": ["Popup appeared"],
                          "text": "Stopped with $code"
                        }
                        """.trimIndent(),
                        HttpStatusCode.OK,
                        jsonHeaders,
                    )
                    "/v2/shot/frame_$code.png" -> respond(
                        pngBytes,
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, "image/png"),
                    )
                    else -> error("Unexpected path: ${request.url.encodedPath}")
                }
            }

            val config = VScreenConfig(endpointUrl = "http://127.0.0.1:18765", token = "secret")
            val result = client.act(config, steps = "tap Checkout")

            assertFalse(result.ok, "Expected ok=false for $code")
            assertTrue(result.recoverable, "Expected recoverable=true for $code")
            assertFalse(result.transportError, "Expected transportError=false for $code")
            assertEquals(code, result.code)
            assertEquals("look", result.next)
            assertEquals(listOf("Popup appeared"), result.meanwhile)
            assertEquals("http://127.0.0.1:18765/v2/shot/frame_$code.png", result.screenshotPath)
            assertEquals(expectedBase64, result.screenshotBase64, "Screenshot lost for $code")
            assertEquals("image/png", result.screenshotMime)
            assertNotNull(result.screenObject)
        }
    }

    @Test
    fun crossOriginScreenshotUrlIsRefusedWhileKeepingRecoverableState() = runTest {
        var externalFetched = false
        val client = clientWith { request ->
            if (request.url.host != "127.0.0.1") {
                externalFetched = true
                respond(pngBytes, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png"))
            } else {
                respond(
                    """
                    {
                      "ok": false,
                      "exit": 1,
                      "code": "NOT_FOUND",
                      "next": "look",
                      "session": "default",
                      "screen": {"app": "com.example.app", "image": "https://evil.example/shot.png"},
                      "text": "Not found"
                    }
                    """.trimIndent(),
                    HttpStatusCode.OK,
                    jsonHeaders,
                )
            }
        }

        val result = client.act(
            VScreenConfig(endpointUrl = "http://127.0.0.1:18765", token = "secret"),
            steps = "tap Missing",
        )
        assertFalse(externalFetched)
        assertTrue(result.recoverable)
        assertFalse(result.transportError)
        assertEquals("https://evil.example/shot.png", result.screenshotPath)
        assertNull(result.screenshotBase64)
    }

    @Test
    fun http401AndHttp500AreMarkedAsTransportErrors() = runTest {
        val unauthorizedClient = clientWith {
            respond("""{"ok":false,"code":"BAD_TOKEN","error":"Invalid token"}""", HttpStatusCode.Unauthorized, jsonHeaders)
        }
        val config = VScreenConfig(endpointUrl = "http://127.0.0.1:18765", token = "wrong")

        val res401 = unauthorizedClient.run(config, listOf("look"))
        assertFalse(res401.ok)
        assertFalse(res401.recoverable)
        assertTrue(res401.transportError)
        assertEquals("BAD_TOKEN", res401.code)

        val serverErrClient = clientWith {
            respond("Internal error", HttpStatusCode.InternalServerError)
        }
        val res500 = serverErrClient.run(config, listOf("look"))
        assertFalse(res500.ok)
        assertFalse(res500.recoverable)
        assertTrue(res500.transportError)
        assertEquals("HTTP_500", res500.code)
    }

    @Test
    fun controllerFailsClosedWhenDisarmedAndArmsOnlyAfterBiometricApproval() = runTest {
        var httpCalls = 0
        val client = clientWith {
            httpCalls++
            respond("""{"ok":true,"exit":0,"code":"OK","text":"launched"}""", HttpStatusCode.OK, jsonHeaders)
        }
        val store = VScreenConfigStore(InMemoryKeyValueStore(), backgroundScope)
        store.update {
            it.copy(
                endpointUrl = "http://127.0.0.1:18765",
                token = "tok",
                armed = false,
                backendMode = VScreenBackendMode.EXTERNAL_AGENT_VSCREEN,
            )
        }

        var approveNext = false
        val fakeGuard = object : PhoneControlGuard {
            override fun isAvailable(): Boolean = true
            override suspend fun authorize(action: String, detail: String, title: String?): GuardResult =
                if (approveNext) {
                    GuardResult.Approved(
                        BiometricProof(
                            action = action,
                            detail = detail,
                            epochSec = 1_700_000_000L,
                            signatureBase64 = "MEUCIQDfakeder==",
                            strongBoxBacked = true,
                        ),
                    )
                } else {
                    GuardResult.Cancelled("User cancelled")
                }
        }
        val controller = VScreenController(client, store, fakeGuard, backgroundScope)

        val refused = controller.launch("com.android.settings")
        assertFalse(refused.ok)
        assertTrue(refused.transportError)
        assertEquals(VScreenController.CODE_DISARMED, refused.code)
        assertEquals(0, httpCalls, "Disarmed controller must never send HTTP requests")
        assertEquals(1, controller.recentRuns.value.size)

        val cancelResult = controller.arm()
        assertTrue(cancelResult is GuardResult.Cancelled)
        assertFalse(controller.config.value.armed)

        approveNext = true
        val okArm = controller.arm()
        assertTrue(okArm is GuardResult.Approved)
        assertTrue(controller.config.value.armed)

        val launched = controller.launch("com.android.settings")
        assertTrue(launched.ok)
        assertEquals(1, httpCalls)
    }

    @Test
    fun disarmAndStopCancelsInFlightRunAndIssuesStopCommand() = runTest {
        val runStarted = CompletableDeferred<Unit>()
        val seenCommands = mutableListOf<List<String>>()

        val client = clientWith { request ->
            val parsed = HermesJson.parseToJsonElement(bodyText(request)).jsonObject
            val argv = (parsed["args"] as JsonArray).map { it.jsonPrimitive.content }
            seenCommands += argv
            if (argv.firstOrNull() == "act") {
                runStarted.complete(Unit)
                awaitCancellation()
            } else {
                respond("""{"ok":true,"exit":0,"code":"OK","text":"stopped"}""", HttpStatusCode.OK, jsonHeaders)
            }
        }

        val store = VScreenConfigStore(InMemoryKeyValueStore(), backgroundScope)
        store.update {
            it.copy(
                endpointUrl = "http://127.0.0.1:18765",
                token = "tok",
                armed = true,
                backendMode = VScreenBackendMode.EXTERNAL_AGENT_VSCREEN,
            )
        }
        val controller = VScreenController(client, store, UnavailablePhoneControlGuard, backgroundScope)

        val inFlight = async {
            controller.act(steps = "wait 30s")
        }
        runStarted.await()
        assertEquals(1, controller.activeRunCount.value)

        val stopResult = controller.disarmAndStop()

        assertFalse(controller.config.value.armed)
        assertTrue(stopResult.ok)
        assertEquals(0, controller.activeRunCount.value)
        assertTrue(seenCommands.any { it == listOf("stop") }, "Expected /v2/run stop call")

        val aborted = inFlight.await()
        assertFalse(aborted.ok)
        assertFalse(aborted.recoverable)
        assertTrue(aborted.transportError)
        assertEquals(VScreenController.CODE_DISARMED, aborted.code)
        assertTrue(
            controller.recentRuns.value.any { it.args.firstOrNull() == "act" && it.code == VScreenController.CODE_DISARMED },
            "Expected aborted run to be recorded in recentRuns",
        )
    }

    @Test
    fun wakeEventDeduplicatesRelaysAndBuildsExactCloudJson() = runTest {
        val relayedEvents = mutableListOf<VScreenWakeEvent>()
        val store = VScreenConfigStore(InMemoryKeyValueStore(), backgroundScope)
        val client = clientWith { respond("""{"ok":true}""", HttpStatusCode.OK, jsonHeaders) }
        val controller = VScreenController(
            client = client,
            configStore = store,
            guard = UnavailablePhoneControlGuard,
            scope = backgroundScope,
            onWakeEvent = { ev ->
                relayedEvents += ev
                true
            },
            now = { 1_700_000_123_000L },
        )

        val first = VScreenWakeEvent(
            seq = 42L,
            session = "order-watch",
            kind = "wake",
            name = "delivery",
            summary = "Rider arrived downstairs",
            payload = """{"seq":42,"session":"order-watch","kind":"wake","name":"delivery","text":"Rider arrived downstairs"}""",
            atMillis = 1_700_000_120_000L,
        )
        val recorded1 = controller.recordWakeEvent(first)
        val recorded2 = controller.recordWakeEvent(first)

        assertTrue(recorded1.relayed)
        assertNull(recorded1.relayError)
        assertTrue(recorded1.localId > 0L)
        assertFalse(
            controller.config.value.eventTargetConfigured,
            "Unverified wake event must never auto-flip eventTargetConfigured",
        )
        assertEquals(1, relayedEvents.size, "Duplicate (session, seq) must be deduplicated")
        assertEquals(1, controller.wakeEvents.value.size)
        assertEquals(recorded1, recorded2)

        val verifiedEvent = controller.recordWakeEvent(first.copy(seq = 43L), verified = true)
        assertTrue(verifiedEvent.relayed)
        assertTrue(controller.config.value.eventTargetConfigured)

        val relayJson: JsonObject = recorded1.toRelayJson(deviceId = "dev-1", key = "secret-key", notify = true)
        assertEquals("dev-1", (relayJson["device_id"] as JsonPrimitive).contentOrNull)
        assertEquals("secret-key", (relayJson["key"] as JsonPrimitive).contentOrNull)
        assertEquals("order-watch", (relayJson["session"] as JsonPrimitive).contentOrNull)
        assertEquals("wake", (relayJson["kind"] as JsonPrimitive).contentOrNull)
        assertEquals("delivery", (relayJson["name"] as JsonPrimitive).contentOrNull)
        assertEquals("42", (relayJson["seq"] as JsonPrimitive).contentOrNull)
        assertEquals("Rider arrived downstairs", (relayJson["text"] as JsonPrimitive).contentOrNull)
    }

    @Test
    fun coldStartConfigStoreUpdatePreservesPersistedEndpointAndToken() = runTest {
        val kv = InMemoryKeyValueStore()
        kv.put(
            VScreenConfigStore.KEY,
            """{"endpointUrl":"http://127.0.0.1:18765","token":"persisted-secret","autoProbeLocalPorts":false,"armed":true,"eventSecret":"whsec_1"}""",
        )

        // Immediately call update() before backgroundScope's init load coroutine executes.
        val store = VScreenConfigStore(kv, backgroundScope)
        val updated = store.update { it.copy(eventTargetConfigured = true) }

        assertEquals("http://127.0.0.1:18765", updated.endpointUrl)
        assertEquals("persisted-secret", updated.token)
        assertEquals("whsec_1", updated.eventSecret)
        assertFalse(updated.autoProbeLocalPorts)
        assertTrue(updated.eventTargetConfigured)
        assertFalse(updated.armed, "Persisted armed flag must never survive cold start")
    }

    @Test
    fun armedFlagIsSessionOnlyAndResetsToFalseOnReload() = runTest {
        val kv = InMemoryKeyValueStore()
        val firstSessionStore = VScreenConfigStore(kv, backgroundScope)
        val armedCfg = firstSessionStore.update {
            it.copy(endpointUrl = "http://127.0.0.1:18765", token = "tok", armed = true)
        }
        assertTrue(armedCfg.armed)
        val rawPersisted = kv.get(VScreenConfigStore.KEY)
        assertNotNull(rawPersisted)
        assertFalse(rawPersisted.contains("\"armed\""), "armed is @Transient and must not be serialized")

        val reloadedStore = VScreenConfigStore(kv, backgroundScope)
        val reloaded = reloadedStore.load()
        assertFalse(reloaded.armed, "armed must reset to false after process restart")
        assertEquals("http://127.0.0.1:18765", reloaded.endpointUrl)
        assertEquals("tok", reloaded.token)
    }

    @Test
    fun lateBiometricApprovalAfterDisarmAndStopCannotArm() = runTest {
        val promptShown = CompletableDeferred<Unit>()
        val finishPrompt = CompletableDeferred<Unit>()
        val slowGuard = object : PhoneControlGuard {
            override fun isAvailable(): Boolean = true
            override suspend fun authorize(action: String, detail: String, title: String?): GuardResult {
                promptShown.complete(Unit)
                finishPrompt.await()
                return GuardResult.Approved(
                    BiometricProof(
                        action = action,
                        detail = detail,
                        epochSec = 1_700_000_000L,
                        signatureBase64 = "MEUCIQDfakeder==",
                        strongBoxBacked = true,
                    ),
                )
            }
        }
        val client = clientWith { respond("""{"ok":true,"exit":0,"code":"OK"}""", HttpStatusCode.OK, jsonHeaders) }
        val store = VScreenConfigStore(InMemoryKeyValueStore(), backgroundScope)
        val controller = VScreenController(client, store, slowGuard, backgroundScope)

        val armDeferred = async { controller.arm() }
        promptShown.await()
        controller.disarmAndStop()
        finishPrompt.complete(Unit)

        val armOutcome = armDeferred.await()
        assertTrue(armOutcome is GuardResult.Cancelled, "Late approval after disarm must be cancelled")
        assertFalse(controller.config.value.armed)
        assertNull(controller.lastProof.value)
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun inlineAndFetchedScreenshotsEnforce1200000ByteCap() = runTest {
        val exactBytes = ByteArray(VScreenClient.MAX_SCREENSHOT_BYTES) { 0x42 }
        val oversizeBytes = ByteArray(VScreenClient.MAX_SCREENSHOT_BYTES + 1) { 0x42 }
        val exactB64 = Base64.encode(exactBytes)
        val oversizeB64 = Base64.encode(oversizeBytes)
        assertEquals(VScreenClient.MAX_SCREENSHOT_BASE64_CHARS, exactB64.length)

        val config = VScreenConfig(endpointUrl = "http://127.0.0.1:18765", token = "tok")

        // 1. Fetched exact 1_200_000 bytes -> accepted.
        val fetchedOkClient = clientWith { request ->
            when (request.url.encodedPath) {
                "/v2/run" -> respond(
                    """{"ok":false,"code":"NOT_FOUND","screen":{"app":"x","image":"/v2/shot/ok.jpg"}}""",
                    HttpStatusCode.OK,
                    jsonHeaders,
                )
                "/v2/shot/ok.jpg" -> respond(exactBytes, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/jpeg"))
                else -> error("Unexpected path ${request.url.encodedPath}")
            }
        }
        val fetchedOk = fetchedOkClient.act(config, steps = "tap A")
        assertTrue(fetchedOk.recoverable)
        assertEquals(VScreenClient.MAX_SCREENSHOT_BASE64_CHARS, fetchedOk.screenshotBase64?.length)

        // 2. Fetched 1_200_001 bytes -> rejected while keeping recoverable outcome.
        val fetchedBigClient = clientWith { request ->
            when (request.url.encodedPath) {
                "/v2/run" -> respond(
                    """{"ok":false,"code":"NOT_FOUND","screen":{"app":"x","image":"/v2/shot/big.jpg"}}""",
                    HttpStatusCode.OK,
                    jsonHeaders,
                )
                "/v2/shot/big.jpg" -> respond(oversizeBytes, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/jpeg"))
                else -> error("Unexpected path ${request.url.encodedPath}")
            }
        }
        val fetchedBig = fetchedBigClient.act(config, steps = "tap A")
        assertTrue(fetchedBig.recoverable)
        assertNull(fetchedBig.screenshotBase64)

        // 3. Inline exact 1_200_000 bytes -> accepted.
        val inlineOkClient = clientWith {
            respond(
                """{"ok":true,"code":"OK","screenshot_b64":"$exactB64","screenshot_mime":"image/jpeg"}""",
                HttpStatusCode.OK,
                jsonHeaders,
            )
        }
        val inlineOk = inlineOkClient.run(config, listOf("look"))
        assertEquals(VScreenClient.MAX_SCREENSHOT_BASE64_CHARS, inlineOk.screenshotBase64?.length)

        // 4. Inline oversize raw and data-URI -> dropped.
        val inlineBigClient = clientWith {
            respond(
                """{"ok":true,"code":"OK","screenshot_b64":"data:image/jpeg;base64,$oversizeB64"}""",
                HttpStatusCode.OK,
                jsonHeaders,
            )
        }
        val inlineBig = inlineBigClient.run(config, listOf("look"))
        assertTrue(inlineBig.ok)
        assertNull(inlineBig.screenshotBase64)
    }

    @Test
    fun non2xxRedirectRejectedAndNonObjectScreenNotMarkedRecoverable() = runTest {
        val config = VScreenConfig(endpointUrl = "http://127.0.0.1:18765", token = "tok")

        val redirectClient = clientWith {
            respond(
                "Redirecting",
                HttpStatusCode.Found,
                headersOf(HttpHeaders.Location, "https://login.example/"),
            )
        }
        val redirectRes = redirectClient.run(config, listOf("look"))
        assertFalse(redirectRes.ok)
        assertFalse(redirectRes.recoverable)
        assertTrue(redirectRes.transportError)
        assertEquals("HTTP_302", redirectRes.code)

        val nullScreenClient = clientWith {
            respond("""{"ok":false,"code":"CUSTOM_ERR","screen":null,"text":"boom"}""", HttpStatusCode.OK, jsonHeaders)
        }
        val nullScreenRes = nullScreenClient.run(config, listOf("look"))
        assertFalse(nullScreenRes.ok)
        assertFalse(nullScreenRes.recoverable, "JsonNull screen must not be treated as recoverable")
        assertNull(nullScreenRes.screen)

        val stringScreenClient = clientWith {
            respond(
                """{"ok":false,"code":"CUSTOM_ERR","screen":"1080x2400@420dpi","text":"boom"}""",
                HttpStatusCode.OK,
                jsonHeaders,
            )
        }
        val stringScreenRes = stringScreenClient.run(config, listOf("status"))
        assertFalse(stringScreenRes.ok)
        assertFalse(stringScreenRes.recoverable, "String screen metadata must not be treated as recoverable")
    }

    @Test
    fun socketTimeoutSetsExplicitSocketTimeoutAndDoesNotRetryOrWipeCache() = runTest {
        val timeouts = mutableMapOf<String, HttpTimeoutConfig?>()
        var pingCalls = 0
        var runCalls = 0

        val client = clientWith { request ->
            timeouts[request.url.encodedPath] = request.getCapabilityOrNull(HttpTimeoutCapability)
            when (request.url.encodedPath) {
                "/v2/ping" -> {
                    pingCalls++
                    if (request.url.port == 18766) {
                        respond("""{"ok":true,"app":"agent-vscreen"}""", HttpStatusCode.OK, jsonHeaders)
                    } else {
                        throw RuntimeException("Connection refused")
                    }
                }
                "/v2/run" -> {
                    runCalls++
                    if (runCalls == 1) {
                        throw SocketTimeoutException("Simulated read timeout")
                    }
                    respond(
                        """{"ok":true,"code":"OK","screen":{"app":"x","image":"v2/shot/frame.png"}}""",
                        HttpStatusCode.OK,
                        jsonHeaders,
                    )
                }
                "/v2/shot/frame.png" -> respond(pngBytes, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png"))
                else -> error("Unexpected path ${request.url.encodedPath}")
            }
        }

        val config = VScreenConfig(endpointUrl = "", token = "tok", autoProbeLocalPorts = true)
        val first = client.act(config, steps = "tap Pay")
        assertFalse(first.ok)
        assertTrue(first.transportError)
        assertEquals("TIMEOUT", first.code)
        assertEquals(1, runCalls, "Timed-out command must NOT be retried")
        assertEquals(2, pingCalls, "Discovery should only have probed 18765 and 18766 once")

        // Second call must reuse cached 18766 without re-scanning, and resolve relative imageRef without leading '/'.
        val second = client.run(config, listOf("look"))
        assertTrue(second.ok)
        assertEquals(2, pingCalls, "Timeout must NOT wipe cachedLocalOrigin")
        assertNotNull(second.screenshotBase64, "Relative imageRef without leading '/' must resolve on same origin")

        for (path in listOf("/v2/ping", "/v2/run", "/v2/shot/frame.png")) {
            val t = assertNotNull(timeouts[path], "Missing HttpTimeoutCapability on $path")
            val socket = assertNotNull(t.socketTimeoutMillis, "Missing socketTimeoutMillis on $path")
            val req = assertNotNull(t.requestTimeoutMillis, "Missing requestTimeoutMillis on $path")
            assertTrue(socket >= req, "$path socketTimeoutMillis ($socket) must be >= requestTimeoutMillis ($req)")
        }
    }

    @Test
    fun statusScansLocalPortsOnceWhenUnreachableAndRelativeImageRefChecksOrigin() = runTest {
        var pingCount = 0
        val client = clientWith { request ->
            if (request.url.encodedPath == "/v2/ping") {
                pingCount++
            }
            throw RuntimeException("Connection refused")
        }

        val st = client.status(VScreenConfig(endpointUrl = "", autoProbeLocalPorts = true))
        assertFalse(st.reachable)
        assertEquals(VScreenClient.LOCAL_PORT_RANGE.count(), pingCount, "status() must not double-scan local ports")

        assertEquals(
            "http://127.0.0.1:18765/v2/shot/a.png",
            VScreenClient.resolveSameOriginUrl("http://127.0.0.1:18765", "v2/shot/a.png"),
        )
        assertNull(VScreenClient.resolveSameOriginUrl("http://127.0.0.1:18765", "//evil.example/a.png"))
        assertNull(VScreenClient.resolveSameOriginUrl("http://127.0.0.1:18765", "http://127.0.0.1:18766/v2/shot/a.png"))
    }

    @Test
    fun sameMillisecondSeqZeroWakeEventsHaveDistinctLocalIdsAndDoNotClobberRelayState() = runTest {
        val store = VScreenConfigStore(InMemoryKeyValueStore(), backgroundScope)
        val client = clientWith { respond("""{"ok":true}""", HttpStatusCode.OK, jsonHeaders) }
        val controller = VScreenController(
            client = client,
            configStore = store,
            guard = UnavailablePhoneControlGuard,
            scope = backgroundScope,
            onWakeEvent = { ev -> ev.summary == "first" },
            now = { 1_700_000_555_000L },
        )

        val local1 = controller.recordWakeEventLocal(VScreenWakeEvent(seq = 0L, summary = "first"))
        val local2 = controller.recordWakeEventLocal(VScreenWakeEvent(seq = 0L, summary = "second"))
        assertFalse(local1.deduplicated)
        assertFalse(local2.deduplicated)
        assertTrue(local1.event.localId != local2.event.localId)

        controller.relayWakeEvent(local1.event)
        controller.relayWakeEvent(local2.event)

        val eventsBySummary = controller.wakeEvents.value.associateBy { it.summary }
        assertEquals(2, eventsBySummary.size)
        assertTrue(eventsBySummary["first"]!!.relayed)
        assertNull(eventsBySummary["first"]!!.relayError)
        assertFalse(eventsBySummary["second"]!!.relayed)
        assertNotNull(eventsBySummary["second"]!!.relayError)
    }
}
