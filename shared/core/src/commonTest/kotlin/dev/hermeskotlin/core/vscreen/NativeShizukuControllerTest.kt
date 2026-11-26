package dev.hermeskotlin.core.vscreen

import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NativeShizukuControllerTest {

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")

    private class FakeNativeShizukuBridge(
        private val onRun: (suspend (List<String>, String, ShizukuDisplayMode, Boolean) -> VScreenRunResult)? = null,
    ) : NativeShizukuBridge {
        private val _state = MutableStateFlow(
            NativeShizukuState(
                available = true,
                binderAlive = true,
                permissionGranted = true,
                serviceBound = true,
                shizukuVersion = 13,
                shizukuUid = 2000,
                virtualDisplayId = 4,
            ),
        )
        override val state: StateFlow<NativeShizukuState> = _state.asStateFlow()

        var refreshCount = 0
        var permissionRequestCount = 0
        var probeCount = 0
        var releaseCount = 0
        val recordedCalls = mutableListOf<Triple<List<String>, String, ShizukuDisplayMode>>()

        override fun refreshState() {
            refreshCount++
        }

        override fun requestPermission(): Boolean {
            permissionRequestCount++
            return true
        }

        override suspend fun probeStatus(): VScreenStatus {
            probeCount++
            return VScreenStatus(
                reachable = true,
                ready = true,
                endpointUrl = NoOpNativeShizukuBridge.NATIVE_ENDPOINT,
                privilege = "SHIZUKU_ADB",
                connection = "SHIZUKU_NATIVE_READY",
                displayId = _state.value.virtualDisplayId,
            )
        }

        override suspend fun run(
            args: List<String>,
            session: String,
            displayMode: ShizukuDisplayMode,
            fetchScreenshot: Boolean,
        ): VScreenRunResult {
            recordedCalls += Triple(args, session, displayMode)
            onRun?.let { return it(args, session, displayMode, fetchScreenshot) }
            return VScreenRunResult(
                ok = true,
                code = "OK",
                rawOutput = "native ok: ${args.joinToString(" ")}",
                session = session,
            )
        }

        override suspend fun releaseVirtualDisplay() {
            releaseCount++
            _state.value = _state.value.copy(virtualDisplayId = null)
        }
    }

    private fun approvingGuard(): PhoneControlGuard = object : PhoneControlGuard {
        override fun isAvailable(): Boolean = true
        override suspend fun authorize(action: String, detail: String, title: String?): GuardResult =
            GuardResult.Approved(
                BiometricProof(
                    action = action,
                    detail = detail,
                    epochSec = 1_700_000_000L,
                    signatureBase64 = "MEUCIQDfakeder==",
                    strongBoxBacked = true,
                ),
            )
    }

    @Test
    fun legacyPersistedJsonDeserializesWithNativeShizukuAndMainScreenDefaults() {
        val legacyJson = """{"endpointUrl":"http://127.0.0.1:18765","token":"old_tok","autoProbeLocalPorts":false,"eventTargetConfigured":true}"""
        val decoded = HermesJson.decodeFromString(VScreenConfig.serializer(), legacyJson)
        assertEquals(VScreenBackendMode.NATIVE_SHIZUKU, decoded.backendMode)
        assertEquals(ShizukuDisplayMode.MAIN_SCREEN, decoded.displayMode)
        assertEquals(ShizukuDisplayMode.MAIN_SCREEN, VScreenConfig().displayMode)
        assertEquals("http://127.0.0.1:18765", decoded.endpointUrl)
        assertEquals("old_tok", decoded.token)
        assertFalse(decoded.armed)
    }

    @Test
    fun controllerRoutesBetweenNativeShizukuAndExternalAgentVScreen() = runTest {
        var httpCalls = 0
        val httpClient = VScreenClient(
            createHttpClient(
                MockEngine {
                    httpCalls++
                    respond("""{"ok":true,"exit":0,"code":"OK","ready":true,"text":"http ok"}""", HttpStatusCode.OK, jsonHeaders)
                },
            ),
        )
        val store = VScreenConfigStore(InMemoryKeyValueStore(), backgroundScope)
        store.update { it.copy(endpointUrl = "http://127.0.0.1:18765", token = "tok") }

        val fakeNative = FakeNativeShizukuBridge()
        val controller = VScreenController(
            client = httpClient,
            configStore = store,
            guard = approvingGuard(),
            scope = backgroundScope,
            nativeShizuku = fakeNative,
        )

        // Default backend is NATIVE_SHIZUKU: status and runs must hit native bridge and NEVER HTTP.
        val nativeStatus = controller.refreshStatus()
        assertTrue(nativeStatus.ready)
        assertEquals("SHIZUKU_ADB", nativeStatus.privilege)
        assertEquals(1, fakeNative.probeCount)
        assertEquals(0, httpCalls)

        // Fail-closed before biometric arming in NATIVE_SHIZUKU mode.
        val refused = controller.launch("微信")
        assertFalse(refused.ok)
        assertEquals(VScreenController.CODE_DISARMED, refused.code)
        assertTrue(fakeNative.recordedCalls.isEmpty())

        // Arm via biometric guard -> runs route to native bridge with configured display mode (default MAIN_SCREEN).
        assertTrue(controller.arm() is GuardResult.Approved)
        val defaultModeLaunch = controller.launch("设置")
        assertTrue(defaultModeLaunch.ok)
        assertEquals(1, fakeNative.recordedCalls.size)
        assertEquals(ShizukuDisplayMode.MAIN_SCREEN, fakeNative.recordedCalls[0].third)

        controller.setDisplayMode(ShizukuDisplayMode.VIRTUAL_DISPLAY)
        val nativeLaunch = controller.launch("微信")
        assertTrue(nativeLaunch.ok)
        assertEquals(2, fakeNative.recordedCalls.size)
        assertEquals(listOf("launch", "微信"), fakeNative.recordedCalls[1].first)
        assertEquals(ShizukuDisplayMode.VIRTUAL_DISPLAY, fakeNative.recordedCalls[1].third)
        assertEquals(0, httpCalls)

        // Switch backend to EXTERNAL_AGENT_VSCREEN -> runs and status now route to VScreenClient HTTP.
        controller.setBackendMode(VScreenBackendMode.EXTERNAL_AGENT_VSCREEN)
        val extStatus = controller.refreshStatus()
        assertTrue(extStatus.ready)
        assertEquals(1, httpCalls)

        val extLook = controller.observe(action = "look")
        assertTrue(extLook.ok)
        assertEquals(2, httpCalls)
        assertEquals(2, fakeNative.recordedCalls.size)
    }

    @Test
    fun disarmAndStopInNativeModeCancelsInFlightRunAndReleasesVirtualDisplay() = runTest {
        val runStarted = CompletableDeferred<Unit>()
        val fakeNative = FakeNativeShizukuBridge(
            onRun = { _, _, _, _ ->
                runStarted.complete(Unit)
                awaitCancellation()
            },
        )
        val httpClient = VScreenClient(
            createHttpClient(
                MockEngine { error("HTTP must not be called in NATIVE_SHIZUKU mode") },
            ),
        )
        val store = VScreenConfigStore(InMemoryKeyValueStore(), backgroundScope)
        store.update { it.copy(armed = true, backendMode = VScreenBackendMode.NATIVE_SHIZUKU) }

        val controller = VScreenController(
            client = httpClient,
            configStore = store,
            guard = approvingGuard(),
            scope = backgroundScope,
            nativeShizuku = fakeNative,
        )

        val inFlight = async { controller.act(steps = "wait 5s") }
        runStarted.await()
        assertEquals(1, controller.activeRunCount.value)

        val stopResult = controller.disarmAndStop()
        assertTrue(stopResult.ok)
        assertFalse(controller.config.value.armed)
        assertEquals(1, fakeNative.releaseCount)
        assertEquals(0, controller.activeRunCount.value)

        val aborted = inFlight.await()
        assertFalse(aborted.ok)
        assertEquals(VScreenController.CODE_DISARMED, aborted.code)

        // Subsequent commands after kill-switch must fail closed until re-armed.
        val afterKill = controller.launch("设置")
        assertFalse(afterKill.ok)
        assertEquals(VScreenController.CODE_DISARMED, afterKill.code)
        assertEquals(1, fakeNative.recordedCalls.size)
    }

    @Test
    fun selfCheckCanRunLocalLookBeforeBiometricArming() = runTest {
        val fakeNative = FakeNativeShizukuBridge()
        val httpClient = VScreenClient(
            createHttpClient(MockEngine { error("HTTP must not be called") }),
        )
        val store = VScreenConfigStore(InMemoryKeyValueStore(), backgroundScope)
        val controller = VScreenController(
            client = httpClient,
            configStore = store,
            guard = UnavailablePhoneControlGuard,
            scope = backgroundScope,
            nativeShizuku = fakeNative,
        )

        val res = controller.runControlled(args = listOf("look"), fetchScreenshot = true, requireArmed = false)
        assertTrue(res.ok)
        assertEquals(1, fakeNative.recordedCalls.size)
        assertEquals(listOf("look"), fakeNative.recordedCalls.first().first)
    }

    @Test
    fun actDslParsesAllVerbsQuotesCommentsAndClampsDurations() {
        val script = """
            # Navigate and enter Chinese query
            tap 360 640
            click #12
            tap "搜索"
            type "你好 世界; 测试\"引号\""
            swipe 100 900 100 200 450
            scroll down
            key back
            wait 25s
        """.trimIndent()

        val parsed = ShizukuActDsl.parse(script)
        assertTrue(parsed is ShizukuActDsl.ParseResult.Ok, "Expected valid parse, got: $parsed")
        val steps = parsed.steps
        assertEquals(8, steps.size)
        assertEquals(ShizukuActDsl.Step.TapPoint(360, 640, "tap 360 640"), steps[0])
        assertEquals(ShizukuActDsl.Step.TapElementId(12, "click #12"), steps[1])
        assertEquals(ShizukuActDsl.Step.TapText("搜索", "tap \"搜索\""), steps[2])
        assertEquals("你好 世界; 测试\"引号\"", (steps[3] as ShizukuActDsl.Step.TypeText).text)
        assertEquals(ShizukuActDsl.Step.Swipe(100, 900, 100, 200, 450, "swipe 100 900 100 200 450"), steps[4])
        assertEquals(ShizukuActDsl.Step.Scroll(ShizukuActDsl.ScrollDirection.DOWN, "scroll down"), steps[5])
        assertEquals(ShizukuActDsl.Step.Key("back", 4, "key back"), steps[6])
        assertEquals(ShizukuActDsl.MAX_WAIT_MS, (steps[7] as ShizukuActDsl.Step.Wait).durationMs)

        // Direct ASCII helper separates clean ASCII from CJK/spaces/shell metacharacters.
        assertTrue(ShizukuActDsl.isDirectAsciiInputSafe("hello_world-123"))
        assertFalse(ShizukuActDsl.isDirectAsciiInputSafe("hello world"))
        assertFalse(ShizukuActDsl.isDirectAsciiInputSafe("你好"))
        assertFalse(ShizukuActDsl.isDirectAsciiInputSafe("a;rm -rf /"))
    }

    @Test
    fun actDslRejectsInvalidVerbsAndOutOfRangeCoordinates() {
        assertTrue(ShizukuActDsl.parse("rm -rf /") is ShizukuActDsl.ParseResult.Error)
        assertTrue(ShizukuActDsl.parse("tap 99999 100") is ShizukuActDsl.ParseResult.Error)
        assertTrue(ShizukuActDsl.parse("tap #0") is ShizukuActDsl.ParseResult.Error)
        assertTrue(ShizukuActDsl.parse("scroll sideways") is ShizukuActDsl.ParseResult.Error)
        assertTrue(ShizukuActDsl.parse("key non_existent_key") is ShizukuActDsl.ParseResult.Error)
        assertTrue(ShizukuActDsl.parse("type \"unterminated") is ShizukuActDsl.ParseResult.Error)
    }

    @Test
    fun actDslRejectsNonFiniteAndNegativeWaitDurations() {
        assertTrue(ShizukuActDsl.parse("wait NaNs") is ShizukuActDsl.ParseResult.Error)
        assertTrue(ShizukuActDsl.parse("wait Infinitys") is ShizukuActDsl.ParseResult.Error)
        assertTrue(ShizukuActDsl.parse("wait -Infinitys") is ShizukuActDsl.ParseResult.Error)
        assertTrue(ShizukuActDsl.parse("wait -1s") is ShizukuActDsl.ParseResult.Error)
        assertTrue(ShizukuActDsl.parse("wait -500ms") is ShizukuActDsl.ParseResult.Error)
        val valid = ShizukuActDsl.parse("wait 1.5s")
        assertTrue(valid is ShizukuActDsl.ParseResult.Ok)
        assertEquals(1_500L, (valid.steps.single() as ShizukuActDsl.Step.Wait).durationMs)
    }

    @Test
    fun actDslParsesContractionsWithSemicolonsAndSingleQuotedLiterals() {
        val contractionScript = "tap Can't connect; tap Next"
        val parsed = ShizukuActDsl.parse(contractionScript)
        assertTrue(parsed is ShizukuActDsl.ParseResult.Ok, "Expected valid parse, got: $parsed")
        assertEquals(2, parsed.steps.size)
        assertEquals(ShizukuActDsl.Step.TapText("Can't connect", "tap Can't connect"), parsed.steps[0])
        assertEquals(ShizukuActDsl.Step.TapText("Next", "tap Next"), parsed.steps[1])

        // Single-quoted literal at a token boundary still protects embedded semicolons.
        val quotedScript = "tap 'Hello; world'; tap O'Reilly's"
        val parsedQuoted = ShizukuActDsl.parse(quotedScript)
        assertTrue(parsedQuoted is ShizukuActDsl.ParseResult.Ok, "Expected valid parse, got: $parsedQuoted")
        assertEquals(2, parsedQuoted.steps.size)
        assertEquals(ShizukuActDsl.Step.TapText("Hello; world", "tap 'Hello; world'"), parsedQuoted.steps[0])
        assertEquals(ShizukuActDsl.Step.TapText("O'Reilly's", "tap O'Reilly's"), parsedQuoted.steps[1])
    }

    @Test
    fun vscreenCodesClassifyNativeRecoverableCodesCorrectly() {
        assertTrue(VScreenCodes.isRecoverable("PHONE_SCREEN_NOT_ARMED"))
        assertTrue(VScreenCodes.isRecoverable("VIRTUAL_DISPLAY_INPUT_FAILED"))
        assertTrue(VScreenCodes.isRecoverable("UNSUPPORTED_ACTION"))
        assertTrue(VScreenCodes.isRecoverable("HANDOFF_UNSUPPORTED"))
        assertFalse(VScreenCodes.isFatal("PHONE_SCREEN_NOT_ARMED"))
        assertFalse(VScreenCodes.isFatal("VIRTUAL_DISPLAY_INPUT_FAILED"))
    }
}
