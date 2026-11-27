package dev.hermeskotlin.core.agenthub

import dev.hermeskotlin.core.gateway.CF_ACCESS_CLIENT_ID
import dev.hermeskotlin.core.gateway.CF_ACCESS_CLIENT_SECRET
import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AgentHubClientTest {

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")

    private val httpsConfig = AgentHubConfig(
        baseUrl = "https://agenthub.example.com",
        bearerToken = "tok-secret-123",
        cfClientId = "cf-id-abc.access",
        cfClientSecret = "cf-secret-xyz",
    )

    @Test
    fun fetchSnapshotParsesV289HelloBindingPendingSurfacingAndFlatFallbacks() = runTest {
        var authHeader: String? = null
        var path: String? = null
        var requestTimeoutMs: Long? = null
        var connectTimeoutMs: Long? = null

        val client = AgentHubClient(
            createHttpClient(
                MockEngine { request ->
                    authHeader = request.headers[HttpHeaders.Authorization]
                    path = request.url.encodedPath
                    val timeout = request.getCapabilityOrNull(HttpTimeoutCapability)
                    requestTimeoutMs = timeout?.requestTimeoutMillis
                    connectTimeoutMs = timeout?.connectTimeoutMillis
                    respond(
                        """
                        {
                          "runners": [
                            {
                              "runner_id": "r-laptop",
                              "online": true,
                              "hello": {
                                "device_name": "portable-pc",
                                "host_generation": 17,
                                "platform": "windows",
                                "providers": ["hermes", "codex"],
                                "pending_approvals": [
                                  {
                                    "approval_id": "apr-hello-9",
                                    "hub_session_id": "sess-01",
                                    "title": "Run gradle test",
                                    "command": "./gradlew test"
                                  }
                                ],
                                "pending_questions": [
                                  {
                                    "question_id": "q-hello-2",
                                    "hub_session_id": "sess-02",
                                    "question": "Target env?",
                                    "options": ["sandbox", "prod"]
                                  }
                                ]
                              }
                            },
                            {
                              "runner_id": "r-desk",
                              "hostname": "workstation-01",
                              "online": false,
                              "host_generation": 3,
                              "platform": "windows",
                              "providers": ["claude"]
                            }
                          ],
                          "sessions": [
                            {
                              "runner_id": "r-laptop",
                              "binding": {
                                "hub_session_id": "sess-01",
                                "provider": "codex",
                                "title": "Build AgentHub client",
                                "workspace_path": "d:/ClaudeSpace/Project/hermes-twin",
                                "execution_state": "waiting_approval",
                                "control_connected": true,
                                "model": "gpt-5.4",
                                "updated_at": "2026-11-26T05:30:00Z"
                              }
                            },
                            {
                              "runner_id": "r-laptop",
                              "binding": {
                                "hub_session_id": "sess-02",
                                "provider": "hermes",
                                "title": "Ask deploy target",
                                "workspace_path": "/srv/hermes",
                                "execution_state": "running",
                                "control_connected": false,
                                "host_generation": 19
                              }
                            }
                          ]
                        }
                        """.trimIndent(),
                        HttpStatusCode.OK,
                        jsonHeaders,
                    )
                },
            ),
            clock = { 1_764_135_000_000L },
        )

        val snapshot = client.fetchSnapshot(httpsConfig)

        assertEquals("/v3/remote/sessions", path)
        assertEquals("Bearer tok-secret-123", authHeader)
        assertEquals(AgentHubClient.REQUEST_TIMEOUT_MS, requestTimeoutMs)
        assertEquals(AgentHubClient.REQUEST_TIMEOUT_MS, connectTimeoutMs)
        assertEquals(1_764_135_000_000L, snapshot.fetchedAtMillis)

        assertEquals(2, snapshot.runners.size)
        val laptop = snapshot.runners[0]
        assertEquals("portable-pc", laptop.hostName)
        assertEquals("17", laptop.hostGeneration)
        assertTrue(laptop.online)
        assertEquals(1, laptop.pendingApprovals.size)
        assertEquals("apr-hello-9", laptop.pendingApprovals.single().requestId)
        assertEquals(1, laptop.pendingQuestions.size)
        assertEquals("q-hello-2", laptop.pendingQuestions.single().requestId)
        assertEquals("workstation-01", snapshot.runners[1].hostName)
        assertEquals("3", snapshot.runners[1].hostGeneration)
        assertFalse(snapshot.runners[1].online)

        assertEquals(2, snapshot.sessions.size)
        val s1 = snapshot.sessions[0]
        assertEquals("r-laptop", s1.runnerId)
        assertEquals("sess-01", s1.hubSessionId)
        assertEquals("d:/ClaudeSpace/Project/hermes-twin", s1.workspaceDisplay)
        assertEquals("17", s1.hostGeneration)
        assertEquals(true, s1.controlConnected)
        assertTrue(s1.hasPendingApproval)
        assertEquals("apr-hello-9", s1.pendingApproval?.requestId)
        assertEquals("./gradlew test", s1.pendingApproval?.command)

        val s2 = snapshot.sessions[1]
        assertEquals("19", s2.hostGeneration)
        assertEquals(false, s2.controlConnected)
        assertEquals("q-hello-2", s2.pendingApproval?.requestId)
        assertEquals("question", s2.pendingApproval?.kind)
        assertEquals(listOf("sandbox", "prod"), s2.pendingApproval?.options)
    }

    @Test
    fun fetchSessionUnwrapsBindingAndFallsBackToCallerRunnerId() = runTest {
        var capturedPath: String? = null
        val client = AgentHubClient(
            createHttpClient(
                MockEngine { request ->
                    capturedPath = request.url.encodedPath
                    respond(
                        """
                        {
                          "binding": {
                            "hub_session_id": "hub-42",
                            "provider": "hermes",
                            "title": "Cloud agent",
                            "workspace_path": "/srv/work",
                            "execution_state": "running",
                            "control_connected": true,
                            "host_generation": "  gen-550e8400-e29b-41d4-a716-446655440000  "
                          }
                        }
                        """.trimIndent(),
                        HttpStatusCode.OK,
                        jsonHeaders,
                    )
                },
            ),
        )

        val detail = client.fetchSession(httpsConfig, "cloud-node-01", "hub-42")

        assertEquals("/v3/remote/sessions/cloud-node-01/hub-42", capturedPath)
        assertEquals("cloud-node-01", detail.runnerId)
        assertEquals("hub-42", detail.hubSessionId)
        assertEquals("/srv/work", detail.workspaceDisplay)
        assertEquals("gen-550e8400-e29b-41d4-a716-446655440000", detail.hostGeneration)
        assertEquals(true, detail.controlConnected)
        assertTrue(detail.isRunning)
    }

    @Test
    fun fetchEventsPageReadsCursorUnwrapsPayloadEventRawParamsAndComputesHasMoreAndTruncated() = runTest {
        var capturedPath: String? = null
        var capturedQuery: String? = null

        val client = AgentHubClient(
            createHttpClient(
                MockEngine { request ->
                    capturedPath = request.url.encodedPath
                    capturedQuery = request.url.encodedQuery
                    respond(
                        """
                        {
                          "truncated": true,
                          "events": [
                            {
                              "cursor": 101,
                              "seq": 1,
                              "payload": {
                                "event": {
                                  "kind": "item/reasoning/delta",
                                  "raw": { "params": { "delta": "Analyzing..." } }
                                }
                              }
                            },
                            {
                              "cursor": 102,
                              "payload": {
                                "event": {
                                  "kind": "item/agentMessage/delta",
                                  "raw": { "params": { "delta": "Done!" } }
                                }
                              }
                            },
                            {
                              "cursor": 103,
                              "payload": {
                                "event": {
                                  "kind": "item/commandExecution/completed",
                                  "raw": { "params": { "item_id": "c-1", "command": "ls -la", "output": "README.md" } }
                                }
                              }
                            },
                            {
                              "cursor": 104,
                              "payload": {
                                "event": {
                                  "kind": "question/requested",
                                  "raw": { "params": { "question_id": "q-9", "question": "Proceed?", "options": ["yes", "no"] } }
                                }
                              }
                            }
                          ]
                        }
                        """.trimIndent(),
                        HttpStatusCode.OK,
                        jsonHeaders,
                    )
                },
            ),
        )

        val page = client.fetchEventsPage(httpsConfig, "portable-pc", "sess-1", after = 10L, limit = 4)

        assertEquals("/v3/remote/events", capturedPath)
        val params = capturedQuery!!.split("&").toSet()
        assertTrue("runner=portable-pc" in params)
        assertTrue("hub=sess-1" in params)
        assertTrue("after=10" in params)
        assertTrue("limit=4" in params)
        assertTrue(page.truncated)
        assertTrue(page.hasMore, "hasMore should infer true when events.size >= requestedLimit")
        assertEquals(104L, page.nextAfter)

        assertEquals(101L, page.events[0].seq)
        assertEquals("item/reasoning/delta", page.events[0].kind)
        assertEquals("Analyzing...", page.events[0].text)

        assertEquals(102L, page.events[1].seq)
        assertEquals("item/agentMessage/delta", page.events[1].kind)
        assertEquals("Done!", page.events[1].text)

        assertEquals(103L, page.events[2].seq)
        assertEquals("c-1", page.events[2].callId)
        assertEquals("ls -la", page.events[2].command)
        assertEquals("README.md", page.events[2].result)

        assertEquals(104L, page.events[3].seq)
        assertEquals("q-9", page.events[3].requestId)
        assertEquals(listOf("yes", "no"), page.events[3].options)
    }

    @Test
    fun commandsPostCanonicalV289EnvelopesToRunnerCommandsRoute() = runTest {
        val requests = mutableListOf<Pair<String, String>>()

        val client = AgentHubClient(
            createHttpClient(
                MockEngine { request ->
                    assertEquals(HttpMethod.Post, request.method)
                    requests += request.url.encodedPath to request.body.toByteArray().decodeToString()
                    respond("""{"ok":true,"status":"accepted"}""", HttpStatusCode.OK, jsonHeaders)
                },
            ),
        )

        client.sendPrompt(httpsConfig, "runner 1", "h-9", "Ship the fix", clientCmdId = "cmd-p", hostGeneration = "gen-7")
        client.respondApproval(httpsConfig, "runner 1", "h-9", requestId = "apr-1", decision = "approve", clientCmdId = "cmd-a", hostGeneration = "gen-7")
        client.respondApproval(httpsConfig, "runner 1", "h-9", requestId = "apr-2", decision = "deny", clientCmdId = "cmd-d", hostGeneration = "gen-7")
        client.answerQuestion(httpsConfig, "runner 1", "h-9", requestId = "q-3", answer = "sandbox", clientCmdId = "cmd-q", hostGeneration = "gen-7")
        client.interruptTurn(httpsConfig, "runner 1", "h-9", clientCmdId = "cmd-i", hostGeneration = "gen-7")

        assertEquals(5, requests.size)
        for ((reqPath, _) in requests) {
            assertEquals("/v3/remote/runners/runner%201/commands", reqPath)
        }

        val promptEnv = HermesJson.parseToJsonElement(requests[0].second).jsonObject
        assertEquals("cmd-p", promptEnv["client_cmd_id"]?.jsonPrimitive?.content)
        assertEquals("h-9", promptEnv["hub_session_id"]?.jsonPrimitive?.content)
        assertTrue(promptEnv["host_generation"]!!.jsonPrimitive.isString, "host_generation must be serialized as a JSON string")
        assertEquals("gen-7", promptEnv["host_generation"]?.jsonPrimitive?.content)
        val promptCmd = promptEnv["command"]!!.jsonObject
        assertEquals("send_prompt", promptCmd["action"]?.jsonPrimitive?.content)
        assertEquals("Ship the fix", promptCmd["text"]?.jsonPrimitive?.content)

        val approveCmd = HermesJson.parseToJsonElement(requests[1].second).jsonObject["command"]!!.jsonObject
        assertEquals("resolve_approval", approveCmd["action"]?.jsonPrimitive?.content)
        assertEquals("apr-1", approveCmd["approval_id"]?.jsonPrimitive?.content)
        assertEquals(true, approveCmd["approved"]?.jsonPrimitive?.boolean)

        val denyCmd = HermesJson.parseToJsonElement(requests[2].second).jsonObject["command"]!!.jsonObject
        assertEquals("resolve_approval", denyCmd["action"]?.jsonPrimitive?.content)
        assertEquals("apr-2", denyCmd["approval_id"]?.jsonPrimitive?.content)
        assertEquals(false, denyCmd["approved"]?.jsonPrimitive?.boolean)

        val answerCmd = HermesJson.parseToJsonElement(requests[3].second).jsonObject["command"]!!.jsonObject
        assertEquals("answer_question", answerCmd["action"]?.jsonPrimitive?.content)
        assertEquals("q-3", answerCmd["question_id"]?.jsonPrimitive?.content)
        assertEquals("sandbox", answerCmd["answer"]?.jsonPrimitive?.content)

        val interruptCmd = HermesJson.parseToJsonElement(requests[4].second).jsonObject["command"]!!.jsonObject
        assertEquals("interrupt", interruptCmd["action"]?.jsonPrimitive?.content)
    }

    @Test
    fun http200CommandWithOkFalseThrowsHttpError() = runTest {
        val client = AgentHubClient(
            createHttpClient(
                MockEngine {
                    respond(
                        """{"ok":false,"error":"stale host_generation"}""",
                        HttpStatusCode.OK,
                        jsonHeaders,
                    )
                },
            ),
        )

        val err = assertFailsWith<AgentHubException.HttpError> {
            client.sendPrompt(httpsConfig, "r-1", "h-1", "Keep my draft", clientCmdId = "cmd-rej", hostGeneration = "gen-1")
        }
        assertEquals(200, err.statusCode)
        assertTrue("stale host_generation" in (err.message ?: ""))
    }

    @Test
    fun rejectsOversizedResponseBodyExceeding8MiB() = runTest {
        val oversized = ByteArray(AgentHubClient.MAX_RESPONSE_BYTES + 1) { ' '.code.toByte() }
        val client = AgentHubClient(
            createHttpClient(
                MockEngine {
                    respond(
                        content = oversized,
                        status = HttpStatusCode.OK,
                        headers = jsonHeaders,
                    )
                },
            ),
        )

        assertFailsWith<AgentHubException.InvalidResponse> {
            client.fetchSnapshot(httpsConfig)
        }
    }

    @Test
    fun httpsRequestsAttachCloudflareAccessHeaders() = runTest {
        var seenCfId: String? = null
        var seenCfSecret: String? = null

        val client = AgentHubClient(
            createHttpClient(
                MockEngine { request ->
                    seenCfId = request.headers[CF_ACCESS_CLIENT_ID]
                    seenCfSecret = request.headers[CF_ACCESS_CLIENT_SECRET]
                    respond("""{"runners":[],"sessions":[]}""", HttpStatusCode.OK, jsonHeaders)
                },
            ),
        )

        client.fetchSnapshot(httpsConfig)

        assertEquals("cf-id-abc.access", seenCfId)
        assertEquals("cf-secret-xyz", seenCfSecret)
    }

    @Test
    fun refusesSendingCredentialsOverExposedPublicHttp() = runTest {
        var networkCalls = 0
        val client = AgentHubClient(
            createHttpClient(
                MockEngine {
                    networkCalls++
                    respond("""{"runners":[],"sessions":[]}""", HttpStatusCode.OK, jsonHeaders)
                },
            ),
        )

        assertFailsWith<AgentHubException.InsecureTransport> {
            client.fetchSnapshot(httpsConfig.copy(baseUrl = "http://agenthub.example.com"))
        }
        assertFailsWith<AgentHubException.InsecureTransport> {
            client.sendPrompt(httpsConfig.copy(baseUrl = "http://100.128.0.1:3101"), "r-1", "h-1", "hi", "cmd-1")
        }
        assertEquals(0, networkCalls, "Credentials must never leave the device over public HTTP.")
    }

    @Test
    fun allowsLoopbackLanAndTailnetHttpWithoutLeakingCfAccessHeaders() = runTest {
        val seenHosts = mutableListOf<String>()
        val seenCfHeaders = mutableListOf<String?>()

        val client = AgentHubClient(
            createHttpClient(
                MockEngine { request ->
                    seenHosts += request.url.host
                    seenCfHeaders += request.headers[CF_ACCESS_CLIENT_ID]
                    assertEquals("Bearer tok-secret-123", request.headers[HttpHeaders.Authorization])
                    respond("""{"runners":[],"sessions":[]}""", HttpStatusCode.OK, jsonHeaders)
                },
            ),
        )

        val safeUrls = listOf(
            "http://127.0.0.1:3101",
            "http://10.0.0.5:3101",
            "http://100.64.0.10:3101",
            "http://192.168.1.20:3101",
        )
        for (url in safeUrls) {
            client.fetchSnapshot(httpsConfig.copy(baseUrl = url))
        }

        assertEquals(listOf("127.0.0.1", "10.0.0.5", "100.64.0.10", "192.168.1.20"), seenHosts)
        assertTrue(seenCfHeaders.all { it == null }, "CF-Access secrets must only be sent over HTTPS.")
    }

    @Test
    fun testConnectionReportsRunnerCountsAndLatency() = runTest {
        var now = 1_000L
        val client = AgentHubClient(
            createHttpClient(
                MockEngine {
                    now += 42L
                    respond(
                        """{"runners":[{"runner_id":"r1","host_name":"portable-pc","online":true},{"runner_id":"r2","host_name":"office","online":false}],"sessions":[{"runner_id":"r1","hub_session_id":"s1","provider":"hermes"}]}""",
                        HttpStatusCode.OK,
                        jsonHeaders,
                    )
                },
            ),
            clock = { now },
        )

        val result = client.testConnection(httpsConfig)

        assertTrue(result.ok)
        assertEquals(2, result.runnerCount)
        assertEquals(1, result.onlineRunnerCount)
        assertEquals(1, result.sessionCount)
        assertEquals(42L, result.latencyMillis)
        assertTrue("1/2 online" in result.message)
    }

    @Test
    fun repositorySingleFlightCoalescesAndSurvivesLeaderCancellation() = runTest {
        val firstStarted = CompletableDeferred<Unit>()
        val firstGate = CompletableDeferred<Unit>()
        var requestCount = 0

        val client = AgentHubClient(
            createHttpClient(
                MockEngine {
                    val callNum = ++requestCount
                    if (callNum == 1) {
                        firstStarted.complete(Unit)
                        firstGate.await()
                    }
                    respond("""{"runners":[{"runner_id":"r1","host_name":"portable-pc","online":true}],"sessions":[]}""", HttpStatusCode.OK, jsonHeaders)
                },
            ),
        )
        val kv = InMemoryKeyValueStore()
        val store = AgentHubConfigStore(kv)
        val repo = AgentHubRepository(client, store, cmdIdGenerator = { "cmd-fixed" })
        repo.saveConfig(httpsConfig)

        val pollerJob = launch { repo.pollSnapshotIfIdle() }
        firstStarted.await()
        val manualWaiter = async { repo.refreshSnapshot() }
        testScheduler.runCurrent()

        // Background poller is cancelled while manual waiter is coalesced onto it.
        pollerJob.cancelAndJoin()
        val manualResult = manualWaiter.await()

        assertTrue(manualResult.isSuccess, "Manual waiter must retry and succeed when background poller leader is cancelled.")
        assertEquals(2, requestCount)
        assertNotNull(repo.snapshot.value.runnerFor("r1"))
    }

    @Test
    fun repositoryPollEventsHandlesTruncationPreventsStuckCursorLoopAndBoundsLruTrackers() = runTest {
        var eventRequests = 0
        val client = AgentHubClient(
            createHttpClient(
                MockEngine { request ->
                    when (request.url.encodedPath) {
                        "/v3/remote/events" -> {
                            eventRequests++
                            when (eventRequests) {
                                1 -> respond(
                                    """{"events":[{"cursor":5,"kind":"user","text":"Old message"}],"has_more":false}""",
                                    HttpStatusCode.OK,
                                    jsonHeaders,
                                )
                                2 -> respond(
                                    """{"truncated":true,"events":[{"cursor":20,"kind":"user","text":"Post-truncation"}],"has_more":false}""",
                                    HttpStatusCode.OK,
                                    jsonHeaders,
                                )
                                else -> respond(
                                    // Cursor 0 stuck with has_more=true must NOT loop 4x!
                                    """{"events":[{"cursor":0,"kind":"user","text":"No cursor"}],"has_more":true}""",
                                    HttpStatusCode.OK,
                                    jsonHeaders,
                                )
                            }
                        }
                        "/v3/remote/sessions/r1/s-clear" -> respond(
                            """{"binding":{"hub_session_id":"s-clear","provider":"codex","execution_state":"idle"}}""",
                            HttpStatusCode.OK,
                            jsonHeaders,
                        )
                        else -> respond("""{"runners":[],"sessions":[]}""", HttpStatusCode.OK, jsonHeaders)
                    }
                },
            ),
        )
        val repo = AgentHubRepository(client, AgentHubConfigStore(InMemoryKeyValueStore()))
        repo.saveConfig(httpsConfig)

        val first = repo.pollSessionEvents("r1", "s1").getOrThrow()
        assertEquals(1, first.items.size)
        assertEquals(5L, first.lastSeq)

        val afterTrunc = repo.pollSessionEvents("r1", "s1").getOrThrow()
        assertEquals(1, afterTrunc.items.size, "Truncated page must reset previous fold items")
        assertEquals(20L, afterTrunc.lastSeq)

        // Stuck cursor on a fresh session must stop after 1 HTTP request, not loop MAX_PAGES_PER_POLL times.
        val countBeforeStuck = eventRequests
        repo.pollSessionEvents("r1", "s-stuck").getOrThrow()
        assertEquals(countBeforeStuck + 1, eventRequests)

        // Synthetic pending seed is cleared when fetchSessionDetail reports pendingApproval == null.
        val clearFlow = repo.observeTranscript(
            "r1",
            "s-clear",
            seedSession = AgentHubSession(
                runnerId = "r1",
                hubSessionId = "s-clear",
                pendingApproval = AgentHubPendingApproval(requestId = "", title = "Pending"),
            ),
        )
        assertEquals(1, clearFlow.value.pendingInterventions.size)
        assertFalse(clearFlow.value.pendingInterventions.single().isActionable)
        repo.fetchSessionDetail("r1", "s-clear").getOrThrow()
        assertTrue(clearFlow.value.pendingInterventions.isEmpty())

        // LRU cap keeps <= 16 trackers.
        repo.setActiveSession("r1", "s-active")
        repo.observeTranscript("r1", "s-active")
        for (i in 1..25) {
            repo.observeTranscript("r1", "s-bulk-$i")
        }
        assertEquals(AgentHubRepository.MAX_SESSION_TRACKERS, repo.trackedSessionCount())
    }

    @Test
    fun repositoryStartSnapshotPollingWaitsUntilConfigLoaded() = runTest {
        var calls = 0
        val firstPoll = CompletableDeferred<Unit>()
        val client = AgentHubClient(
            createHttpClient(
                MockEngine {
                    calls++
                    firstPoll.complete(Unit)
                    respond("""{"runners":[],"sessions":[]}""", HttpStatusCode.OK, jsonHeaders)
                },
            ),
        )
        val kv = InMemoryKeyValueStore()
        val seedStore = AgentHubConfigStore(kv)
        seedStore.save(httpsConfig)

        val lazyStore = AgentHubConfigStore(kv)
        val repo = AgentHubRepository(client, lazyStore)
        assertFalse(repo.isConfigLoaded.value)

        val pollJob = repo.startSnapshotPolling(this)
        testScheduler.runCurrent()
        assertEquals(0, calls, "Polling must wait for isConfigLoaded before issuing first fetch.")

        lazyStore.load()
        firstPoll.await()
        assertEquals(1, calls, "Polling must run once config finishes loading.")
        pollJob.cancel()
    }

    @Test
    fun wireParserValidatesHostGenerationBoundsAndUnwrapsNestedApprovalAndQuestionEvents() {
        val oversizedGen = "g".repeat(129)
        val snapRoot = HermesJson.parseToJsonElement(
            """
            {
              "runners": [
                {"runner_id": "r-oversized", "host_name": "box1", "host_generation": "$oversizedGen"},
                {"runner_id": "r-nul", "host_name": "box2", "host_generation": "gen\u0000bad"},
                {"runner_id": "r-str", "host_name": "box3", "host_generation": " gen-42 "}
              ],
              "sessions": [
                {"runner_id": "r-str", "hub_session_id": "s-1", "host_generation": "$oversizedGen"}
              ]
            }
            """.trimIndent(),
        )
        val parsedSnap = AgentHubWireParser.parseSnapshot(snapRoot, fetchedAtMillis = 1L)
        assertEquals("", parsedSnap.runnerFor("r-oversized")?.hostGeneration)
        assertEquals("", parsedSnap.runnerFor("r-nul")?.hostGeneration)
        assertEquals("gen-42", parsedSnap.runnerFor("r-str")?.hostGeneration)
        assertEquals("gen-42", parsedSnap.sessions.single().hostGeneration, "Invalid session gen falls back to valid runner gen")

        val eventsRoot = HermesJson.parseToJsonElement(
            """
            {
              "events": [
                {
                  "cursor": 51,
                  "payload": {
                    "hub_session_id": "sess-1",
                    "event": {
                      "kind": "approval_requested",
                      "approval": {
                        "approval_id": "apr-live-1",
                        "title": "Execute migration",
                        "command_preview": "flyway migrate"
                      }
                    }
                  }
                },
                {
                  "cursor": 52,
                  "payload": {
                    "hub_session_id": "sess-2",
                    "event": {
                      "kind": "question_requested",
                      "question": {
                        "question_id": "q-live-2",
                        "header": "Target cluster",
                        "prompt": "Select deployment cluster",
                        "options": [{"label": "us-west"}, {"label": "eu-central"}]
                      }
                    }
                  }
                },
                {
                  "cursor": 53,
                  "kind": "subagent",
                  "subagent_id": "   ",
                  "title": "Worker"
                }
              ]
            }
            """.trimIndent(),
        )
        val page = AgentHubWireParser.parseEventPage(eventsRoot, fallbackAfter = 0L)
        assertEquals("apr-live-1", page.events[0].requestId)
        assertEquals("flyway migrate", page.events[0].command)
        assertEquals("sess-1", page.events[0].hubSessionId)

        assertEquals("q-live-2", page.events[1].requestId)
        assertEquals("Target cluster", page.events[1].title)
        assertEquals("Select deployment cluster", page.events[1].text)
        assertEquals(listOf("us-west", "eu-central"), page.events[1].options)
        assertEquals("sess-2", page.events[1].hubSessionId)

        assertEquals(null, page.events[2].subagentId)
    }
}
