package dev.hermeskotlin.core.agenthub

import dev.hermeskotlin.core.gateway.CF_ACCESS_CLIENT_ID
import dev.hermeskotlin.core.gateway.CF_ACCESS_CLIENT_SECRET
import dev.hermeskotlin.core.gateway.isAccessLoginRedirect
import dev.hermeskotlin.core.gateway.isCloudflareRefusal
import dev.hermeskotlin.core.network.HermesJson
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentLength
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import io.ktor.util.date.getTimeMillis
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.CancellationException
import kotlinx.io.readByteArray
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/** Typed errors raised by [AgentHubClient] without leaking secret headers or tokens. */
sealed class AgentHubException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class NotConfigured(
        message: String = "AgentHub gateway URL and sign-in credentials or bearer token are required.",
    ) : AgentHubException(message)

    class InvalidUrl(message: String) : AgentHubException(message)

    class InsecureTransport(
        val url: String,
        message: String = "Refusing to send AgentHub credentials over plain HTTP to a public host. Use HTTPS or a loopback/LAN/Tailnet address.",
    ) : AgentHubException(message)

    class Authentication(val statusCode: Int, message: String) : AgentHubException(message)

    class RateLimited(
        val statusCode: Int = HttpStatusCode.TooManyRequests.value,
        val retryAfterSeconds: Long? = null,
        message: String = "login_rate_limited",
    ) : AgentHubException(message)

    class CloudflareAccessBlocked(
        val statusCode: Int,
        message: String = "Cloudflare Access blocked the request. Check your CF-Access service token.",
    ) : AgentHubException(message)

    class HttpError(val statusCode: Int, message: String) : AgentHubException(message)

    class Network(message: String, cause: Throwable? = null) : AgentHubException(message, cause)

    class InvalidResponse(message: String, cause: Throwable? = null) : AgentHubException(message, cause)
}

/**
 * Ktor HTTP client for AgentHub Remote v3 APIs (`/v3/remote/...`, aligned with AgentHub v2.8.9).
 * Enforces HTTPS-only credential transport for public hosts, 15s timeouts, bounded response reads,
 * and tolerant JSON decoding.
 */
class AgentHubClient(
    private val httpClient: HttpClient,
    private val clock: () -> Long = { getTimeMillis() },
) {
    /**
     * Authenticates with `POST /v1/auth/login` using a strict `{"email","password"}` JSON body
     * and extracts the `__Host-agent_pulse_session` or `agent_pulse_session` cookie from `Set-Cookie`.
     * Never attaches previously stored cookies or Bearer tokens.
     */
    suspend fun login(
        baseUrl: String,
        email: String,
        password: String,
        cfAccessClientId: String = "",
        cfAccessClientSecret: String = "",
    ): AgentHubLoginResult {
        val endpoint = validateAgentHubEndpoint(baseUrl)
        val cleanEmail = email.trim()
        require(cleanEmail.isNotEmpty()) { "Account email is required." }
        require(password.isNotEmpty()) { "Account password is required." }
        val cleanCfId = cfAccessClientId.trim()
        val cleanCfSecret = cfAccessClientSecret.trim()
        val payload = buildJsonObject {
            put("email", cleanEmail)
            put("password", password)
        }
        val response = performRawRequest {
            httpClient.post("${endpoint.baseUrl}/v1/auth/login") {
                header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                if (endpoint.isHttps && cleanCfId.isNotBlank() && cleanCfSecret.isNotBlank()) {
                    header(CF_ACCESS_CLIENT_ID, cleanCfId)
                    header(CF_ACCESS_CLIENT_SECRET, cleanCfSecret)
                }
                timeout {
                    connectTimeoutMillis = REQUEST_TIMEOUT_MS
                    requestTimeoutMillis = REQUEST_TIMEOUT_MS
                    socketTimeoutMillis = REQUEST_TIMEOUT_MS
                }
                contentType(ContentType.Application.Json)
                setBody(payload)
            }
        }
        verifyLoginSuccess(response)
        val setCookies = response.headers.getAll(HttpHeaders.SetCookie).orEmpty()
        val nowMs = clock()
        val sessionCookie = parseAgentHubSessionCookie(
            setCookieHeaders = setCookies,
            allowHostPrefix = endpoint.isHttps,
            nowEpochMs = nowMs,
        ) ?: run {
            if (!endpoint.isHttps && parseAgentHubSessionCookie(setCookies, allowHostPrefix = true, nowEpochMs = nowMs) != null) {
                throw AgentHubException.InsecureTransport(
                    url = endpoint.baseUrl,
                    message = "Refusing to use __Host- session cookie over plain HTTP.",
                )
            }
            throw AgentHubException.InvalidResponse("AgentHub login succeeded without returning a session cookie.")
        }
        if (isHostPrefixedSessionCookie(sessionCookie) && !endpoint.isHttps) {
            throw AgentHubException.InsecureTransport(
                url = endpoint.baseUrl,
                message = "Refusing to use __Host- session cookie over plain HTTP.",
            )
        }
        val account = parseOptionalAccountInfo(response, fallbackEmail = cleanEmail)
        return AgentHubLoginResult(
            sessionCookie = sessionCookie,
            email = account.email,
            displayName = account.displayName,
        )
    }

    /** `GET /v1/auth/me` -> authenticated account metadata for the active session. */
    suspend fun fetchCurrentAccount(config: AgentHubConfig): AgentHubAccountInfo {
        val (endpoint, cleanConfig) = requireAuthenticatedConfig(config)
        val response = executeRequest {
            httpClient.get("${endpoint.baseUrl}/v1/auth/me") {
                applyAgentHubDefaults(endpoint, cleanConfig)
            }
        }
        return parseOptionalAccountInfo(response, fallbackEmail = cleanConfig.accountEmail)
    }

    /** Best-effort `POST /v1/auth/logout`; ignores 401 and transport failures so local sign-out always completes. */
    suspend fun logout(config: AgentHubConfig) {
        val clean = config.sanitized()
        if (clean.baseUrl.isBlank()) return
        val endpoint = runCatching { validateAgentHubEndpoint(clean.baseUrl) }.getOrNull() ?: return
        val safeCookie = sanitizeAgentHubSessionCookie(clean.sessionCookie)
            .takeIf { it.isNotEmpty() && (!isHostPrefixedSessionCookie(it) || endpoint.isHttps) }
            .orEmpty()
        val effectiveConfig = clean.copy(sessionCookie = safeCookie)
        if (effectiveConfig.sessionCookie.isBlank() && effectiveConfig.bearerToken.isBlank()) return
        try {
            httpClient.post("${endpoint.baseUrl}/v1/auth/logout") {
                applyAgentHubDefaults(endpoint, effectiveConfig)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best-effort remote session revocation; local credentials are still cleared by caller.
        }
    }

    /** `GET /v3/remote/sessions` -> runners + remote sessions snapshot. */
    suspend fun fetchSnapshot(config: AgentHubConfig): AgentHubSnapshot {
        val (endpoint, cleanConfig) = requireAuthenticatedConfig(config)
        val response = executeRequest {
            httpClient.get("${endpoint.baseUrl}/v3/remote/sessions") {
                applyAgentHubDefaults(endpoint, cleanConfig)
            }
        }
        val root = parseJsonOrThrow(response)
        return AgentHubWireParser.parseSnapshot(root, fetchedAtMillis = clock())
    }

    /** `GET /v3/remote/sessions/{runnerId}/{hubId}` -> single session detail & metadata. */
    suspend fun fetchSession(
        config: AgentHubConfig,
        runnerId: String,
        hubId: String,
    ): AgentHubSession {
        val cleanRunnerId = requireSafeId(runnerId, "runnerId")
        val cleanHubId = requireSafeId(hubId, "hubId")
        val (endpoint, cleanConfig) = requireAuthenticatedConfig(config)
        val url = "${endpoint.baseUrl}/v3/remote/sessions/${cleanRunnerId.encodeURLPathPart()}/${cleanHubId.encodeURLPathPart()}"
        val response = executeRequest {
            httpClient.get(url) {
                applyAgentHubDefaults(endpoint, cleanConfig)
            }
        }
        val obj = parseJsonOrThrow(response) as? JsonObject
            ?: throw AgentHubException.InvalidResponse("Session detail response was not a JSON object.")
        return AgentHubWireParser.parseSession(obj, fallbackRunnerId = cleanRunnerId)
            ?: throw AgentHubException.InvalidResponse("Session detail response is missing hub_session_id.")
    }

    /** `GET /v3/remote/events?runner={runnerId}&hub={hubId}&after={after}&limit={limit}`. */
    suspend fun fetchEventsPage(
        config: AgentHubConfig,
        runnerId: String,
        hubId: String,
        after: Long = 0L,
        limit: Int = DEFAULT_EVENTS_LIMIT,
    ): AgentHubEventPage {
        val cleanRunnerId = requireSafeId(runnerId, "runnerId")
        val cleanHubId = requireSafeId(hubId, "hubId")
        val (endpoint, cleanConfig) = requireAuthenticatedConfig(config)
        val safeAfter = after.coerceAtLeast(0L)
        val safeLimit = limit.coerceIn(1, MAX_EVENTS_LIMIT)
        val response = executeRequest {
            httpClient.get("${endpoint.baseUrl}/v3/remote/events") {
                applyAgentHubDefaults(endpoint, cleanConfig)
                parameter("runner", cleanRunnerId)
                parameter("hub", cleanHubId)
                parameter("after", safeAfter)
                parameter("limit", safeLimit)
            }
        }
        val root = parseJsonOrThrow(response)
        return AgentHubWireParser.parseEventPage(root, fallbackAfter = safeAfter, requestedLimit = safeLimit)
    }

    /** Dispatches an idempotent `send_prompt` command to a remote session. */
    suspend fun sendPrompt(
        config: AgentHubConfig,
        runnerId: String,
        hubId: String,
        text: String,
        clientCmdId: String,
        hostGeneration: String = "",
    ): AgentHubCommandResult {
        val cleanRunnerId = requireSafeId(runnerId, "runnerId")
        val cleanHubId = requireSafeId(hubId, "hubId")
        val cleanCmdId = requireSafeId(clientCmdId, "clientCmdId")
        val trimmedText = text.trim()
        require(trimmedText.isNotEmpty()) { "Prompt text must not be blank." }
        val command = buildJsonObject {
            put("action", "send_prompt")
            put("text", trimmedText)
        }
        return postCommand(config, cleanRunnerId, cleanHubId, cleanCmdId, hostGeneration, command)
    }

    /** Dispatches an idempotent `resolve_approval` decision for a pending approval. */
    suspend fun respondApproval(
        config: AgentHubConfig,
        runnerId: String,
        hubId: String,
        requestId: String,
        decision: String,
        clientCmdId: String,
        hostGeneration: String = "",
    ): AgentHubCommandResult {
        val cleanRunnerId = requireSafeId(runnerId, "runnerId")
        val cleanHubId = requireSafeId(hubId, "hubId")
        val cleanRequestId = requireSafeId(requestId, "requestId")
        val cleanCmdId = requireSafeId(clientCmdId, "clientCmdId")
        val normalizedDecision = when (decision.trim().lowercase()) {
            "approve", "allow", "approved", "yes" -> "approve"
            "deny", "reject", "denied", "no" -> "deny"
            else -> throw IllegalArgumentException("Approval decision must be 'approve' or 'deny', got '$decision'.")
        }
        val command = buildJsonObject {
            put("action", "resolve_approval")
            put("approval_id", cleanRequestId)
            put("approved", normalizedDecision == "approve")
        }
        return postCommand(config, cleanRunnerId, cleanHubId, cleanCmdId, hostGeneration, command)
    }

    /** Dispatches an idempotent `answer_question` response for a pending question intervention. */
    suspend fun answerQuestion(
        config: AgentHubConfig,
        runnerId: String,
        hubId: String,
        requestId: String,
        answer: String,
        clientCmdId: String,
        hostGeneration: String = "",
    ): AgentHubCommandResult {
        val cleanRunnerId = requireSafeId(runnerId, "runnerId")
        val cleanHubId = requireSafeId(hubId, "hubId")
        val cleanRequestId = requireSafeId(requestId, "requestId")
        val cleanCmdId = requireSafeId(clientCmdId, "clientCmdId")
        val trimmedAnswer = answer.trim()
        require(trimmedAnswer.isNotEmpty()) { "Answer must not be blank." }
        val command = buildJsonObject {
            put("action", "answer_question")
            put("question_id", cleanRequestId)
            put("answer", trimmedAnswer)
        }
        return postCommand(config, cleanRunnerId, cleanHubId, cleanCmdId, hostGeneration, command)
    }

    /** Dispatches an idempotent `interrupt` command to stop the active turn. */
    suspend fun interruptTurn(
        config: AgentHubConfig,
        runnerId: String,
        hubId: String,
        clientCmdId: String,
        hostGeneration: String = "",
    ): AgentHubCommandResult {
        val cleanRunnerId = requireSafeId(runnerId, "runnerId")
        val cleanHubId = requireSafeId(hubId, "hubId")
        val cleanCmdId = requireSafeId(clientCmdId, "clientCmdId")
        val command = buildJsonObject {
            put("action", "interrupt")
        }
        return postCommand(config, cleanRunnerId, cleanHubId, cleanCmdId, hostGeneration, command)
    }

    /** Probes connectivity and credentials against `GET /v3/remote/sessions` and reports latency. */
    suspend fun testConnection(config: AgentHubConfig): AgentHubConnectionTestResult {
        val startedAt = clock()
        val snapshot = fetchSnapshot(config)
        val latency = (clock() - startedAt).coerceAtLeast(0L)
        val onlineCount = snapshot.runners.count { it.online }
        val message = buildString {
            append("Connected: ")
            append(onlineCount)
            append("/")
            append(snapshot.runners.size)
            append(" online, ")
            append(snapshot.sessions.size)
            append(if (snapshot.sessions.size == 1) " session" else " sessions")
            if (latency > 0L) {
                append(" (")
                append(latency)
                append(" ms)")
            }
        }
        return AgentHubConnectionTestResult(
            ok = true,
            runnerCount = snapshot.runners.size,
            onlineRunnerCount = onlineCount,
            sessionCount = snapshot.sessions.size,
            latencyMillis = latency,
            message = message,
        )
    }

    /** Posts a canonical AgentHub v2.8.9 command envelope to `POST /v3/remote/runners/{runnerId}/commands`. */
    private suspend fun postCommand(
        config: AgentHubConfig,
        runnerId: String,
        hubId: String,
        clientCmdId: String,
        hostGeneration: String,
        command: JsonObject,
    ): AgentHubCommandResult {
        val (endpoint, cleanConfig) = requireAuthenticatedConfig(config)
        val cleanHostGeneration = sanitizeAgentHubHostGeneration(hostGeneration)
        val url = "${endpoint.baseUrl}/v3/remote/runners/${runnerId.encodeURLPathPart()}/commands"
        val envelope = buildJsonObject {
            put("client_cmd_id", clientCmdId)
            put("hub_session_id", hubId)
            put("host_generation", cleanHostGeneration)
            put("command", command)
        }
        val finalResponse = executeRequest {
            httpClient.post(url) {
                applyAgentHubDefaults(endpoint, cleanConfig)
                contentType(ContentType.Application.Json)
                setBody(envelope)
            }
        }

        val text = readBoundedText(finalResponse, MAX_RESPONSE_BYTES).trim()
        if (text.isEmpty()) {
            return AgentHubCommandResult(ok = true, clientCmdId = clientCmdId)
        }
        val parsed = try {
            HermesJson.parseToJsonElement(text)
        } catch (e: SerializationException) {
            throw AgentHubException.InvalidResponse("AgentHub command response was not valid JSON.", e)
        }
        val result = AgentHubWireParser.parseCommandResult(parsed, clientCmdId)
        if (!result.ok) {
            throw AgentHubException.HttpError(
                statusCode = finalResponse.status.value,
                message = result.message?.takeIf { it.isNotBlank() } ?: "AgentHub rejected the command.",
            )
        }
        return result
    }

    private fun requireAuthenticatedConfig(config: AgentHubConfig): Pair<ValidatedAgentHubEndpoint, AgentHubConfig> {
        val clean = config.sanitized()
        if (clean.baseUrl.isBlank()) {
            throw AgentHubException.NotConfigured()
        }
        val endpoint = validateAgentHubEndpoint(clean.baseUrl)
        if (clean.sessionCookie.isNotBlank()) {
            val validCookie = sanitizeAgentHubSessionCookie(clean.sessionCookie)
            if (validCookie.isEmpty()) {
                throw AgentHubException.Authentication(
                    statusCode = HttpStatusCode.Unauthorized.value,
                    message = "Stored AgentHub session cookie is invalid. Please sign in again.",
                )
            }
            if (isHostPrefixedSessionCookie(validCookie) && !endpoint.isHttps) {
                throw AgentHubException.InsecureTransport(
                    url = clean.baseUrl,
                    message = "Refusing to send __Host- session cookie over plain HTTP. Use HTTPS or sign in again.",
                )
            }
            return endpoint to clean.copy(sessionCookie = validCookie)
        }
        if (clean.bearerToken.isBlank()) {
            throw AgentHubException.NotConfigured()
        }
        return endpoint to clean
    }

    private fun HttpRequestBuilder.applyAgentHubDefaults(
        endpoint: ValidatedAgentHubEndpoint,
        config: AgentHubConfig,
    ) {
        val sendCookie = config.sessionCookie.isNotBlank() &&
            (!isHostPrefixedSessionCookie(config.sessionCookie) || endpoint.isHttps)
        if (sendCookie) {
            header(HttpHeaders.Cookie, config.sessionCookie)
        }
        if (config.bearerToken.isNotBlank() && !sendCookie) {
            header(HttpHeaders.Authorization, "Bearer ${config.bearerToken}")
        }
        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
        // Cloudflare Access tokens are TLS-only: never emit them on plain http:// connections.
        if (endpoint.isHttps && config.hasCloudflareAccess) {
            header(CF_ACCESS_CLIENT_ID, config.cfClientId)
            header(CF_ACCESS_CLIENT_SECRET, config.cfClientSecret)
        }
        timeout {
            connectTimeoutMillis = REQUEST_TIMEOUT_MS
            requestTimeoutMillis = REQUEST_TIMEOUT_MS
            socketTimeoutMillis = REQUEST_TIMEOUT_MS
        }
    }

    private suspend fun verifyLoginSuccess(response: HttpResponse) {
        val status = response.status
        if (status.isSuccess()) return
        val isJson = response.contentType()?.match(ContentType.Application.Json) == true
        if (
            isAccessLoginRedirect(status.value, response.headers[HttpHeaders.Location]) ||
            isCloudflareRefusal(status.value, response.headers[HttpHeaders.Server], isJson)
        ) {
            throw AgentHubException.CloudflareAccessBlocked(status.value)
        }
        val detail = extractErrorDetail(response)
        when (status) {
            HttpStatusCode.Unauthorized -> throw AgentHubException.Authentication(
                statusCode = status.value,
                message = detail ?: "invalid_credentials",
            )
            HttpStatusCode.TooManyRequests -> throw AgentHubException.RateLimited(
                statusCode = status.value,
                retryAfterSeconds = response.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull(),
                message = detail ?: "login_rate_limited",
            )
            HttpStatusCode.Forbidden -> throw AgentHubException.Authentication(
                statusCode = status.value,
                message = detail ?: "AgentHub login failed (HTTP 403).",
            )
            else -> throw AgentHubException.HttpError(
                statusCode = status.value,
                message = detail ?: "AgentHub login returned HTTP ${status.value}.",
            )
        }
    }

    private suspend fun parseOptionalAccountInfo(
        response: HttpResponse,
        fallbackEmail: String,
    ): AgentHubAccountInfo {
        val raw = try {
            readBoundedText(response, MAX_ERROR_RESPONSE_BYTES).trim()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            ""
        }
        val rootObj = raw.takeIf { it.isNotEmpty() }
            ?.let { runCatching { HermesJson.parseToJsonElement(it) as? JsonObject }.getOrNull() }
        val userObj = (rootObj?.get("user") as? JsonObject) ?: rootObj
        val resolvedEmail = userObj?.let { obj ->
            listOf("email", "username").firstNotNullOfOrNull { key ->
                (obj[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            }
        } ?: fallbackEmail
        val displayName = userObj?.let { obj ->
            listOf("display_name", "displayName", "name").firstNotNullOfOrNull { key ->
                (obj[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            }
        }
        return AgentHubAccountInfo(email = resolvedEmail, displayName = displayName)
    }

    private suspend fun executeRequest(block: suspend () -> HttpResponse): HttpResponse =
        verifySuccess(performRawRequest(block))

    private suspend fun performRawRequest(block: suspend () -> HttpResponse): HttpResponse =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: AgentHubException) {
            throw e
        } catch (e: Exception) {
            throw AgentHubException.Network(
                message = "Could not reach AgentHub: ${e.message ?: e::class.simpleName ?: "network error"}",
                cause = e,
            )
        }

    private suspend fun verifySuccess(response: HttpResponse): HttpResponse {
        val status = response.status
        if (status.isSuccess()) return response
        val isJson = response.contentType()?.match(ContentType.Application.Json) == true
        if (
            isAccessLoginRedirect(status.value, response.headers[HttpHeaders.Location]) ||
            isCloudflareRefusal(status.value, response.headers[HttpHeaders.Server], isJson)
        ) {
            throw AgentHubException.CloudflareAccessBlocked(status.value)
        }
        val detail = extractErrorDetail(response)
        if (status == HttpStatusCode.Unauthorized || status == HttpStatusCode.Forbidden) {
            throw AgentHubException.Authentication(
                statusCode = status.value,
                message = detail ?: "AgentHub authentication failed (HTTP ${status.value}).",
            )
        }
        throw AgentHubException.HttpError(
            statusCode = status.value,
            message = detail ?: "AgentHub returned HTTP ${status.value}.",
        )
    }

    private suspend fun parseJsonOrThrow(response: HttpResponse): JsonElement {
        val raw = readBoundedText(response, MAX_RESPONSE_BYTES)
        if (raw.isBlank()) {
            throw AgentHubException.InvalidResponse("AgentHub returned an empty response body.")
        }
        return try {
            HermesJson.parseToJsonElement(raw)
        } catch (e: SerializationException) {
            throw AgentHubException.InvalidResponse("AgentHub returned malformed JSON.", e)
        } catch (e: IllegalArgumentException) {
            throw AgentHubException.InvalidResponse("AgentHub returned non-JSON payload.", e)
        }
    }

    private suspend fun readBoundedText(response: HttpResponse, maxBytes: Int): String {
        val declared = response.contentLength()
        if (declared != null && declared > maxBytes) {
            throw AgentHubException.InvalidResponse(
                "AgentHub response exceeded maximum size limit ($maxBytes bytes).",
            )
        }
        val bytes = try {
            response.bodyAsChannel().readRemaining(maxBytes.toLong() + 1L).readByteArray()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw AgentHubException.Network(
                message = "Failed reading AgentHub response: ${e.message ?: e::class.simpleName ?: "io error"}",
                cause = e,
            )
        }
        if (bytes.size > maxBytes) {
            throw AgentHubException.InvalidResponse(
                "AgentHub response exceeded maximum size limit ($maxBytes bytes).",
            )
        }
        return bytes.decodeToString()
    }

    private suspend fun extractErrorDetail(response: HttpResponse): String? {
        val text = try {
            readBoundedText(response, MAX_ERROR_RESPONSE_BYTES).trim()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            ""
        }
        if (text.isEmpty()) return null
        val jsonObj = runCatching { HermesJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
        if (jsonObj != null) {
            for (key in listOf("error", "detail", "message")) {
                val value = (jsonObj[key] as? JsonPrimitive)?.contentOrNull?.trim()
                if (!value.isNullOrEmpty()) return value.take(MAX_ERROR_TEXT_CHARS)
            }
        }
        return text.take(MAX_ERROR_TEXT_CHARS)
    }

    private fun requireSafeId(value: String, fieldName: String): String {
        val trimmed = value.trim()
        require(
            trimmed.isNotEmpty() &&
                "/" !in trimmed &&
                "\\" !in trimmed &&
                ".." !in trimmed &&
                trimmed.none { it.isISOControl() },
        ) {
            "Invalid $fieldName."
        }
        return trimmed
    }

    companion object {
        const val REQUEST_TIMEOUT_MS = 15_000L
        const val DEFAULT_EVENTS_LIMIT = 256
        const val MAX_EVENTS_LIMIT = 512
        const val MAX_RESPONSE_BYTES = 8 * 1024 * 1024
        private const val MAX_ERROR_RESPONSE_BYTES = 64 * 1024
        private const val MAX_ERROR_TEXT_CHARS = 240
    }
}
