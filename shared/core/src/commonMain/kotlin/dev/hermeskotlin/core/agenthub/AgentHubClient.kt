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
import io.ktor.http.URLBuilder
import io.ktor.http.URLProtocol
import io.ktor.http.contentLength
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import io.ktor.http.encodedPath
import io.ktor.http.isSuccess
import io.ktor.http.takeFrom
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
        message: String = "AgentHub gateway URL and bearer token are required.",
    ) : AgentHubException(message)

    class InvalidUrl(message: String) : AgentHubException(message)

    class InsecureTransport(
        val url: String,
        message: String = "Refusing to send AgentHub credentials over plain HTTP to a public host. Use HTTPS or a loopback/LAN/Tailnet address.",
    ) : AgentHubException(message)

    class Authentication(val statusCode: Int, message: String) : AgentHubException(message)

    class CloudflareAccessBlocked(
        val statusCode: Int,
        message: String = "Cloudflare Access blocked the request. Check your CF-Access service token.",
    ) : AgentHubException(message)

    class HttpError(val statusCode: Int, message: String) : AgentHubException(message)

    class Network(message: String, cause: Throwable? = null) : AgentHubException(message, cause)

    class InvalidResponse(message: String, cause: Throwable? = null) : AgentHubException(message, cause)
}

/**
 * Validated AgentHub gateway endpoint carrying normalized base URL and transport security flag.
 */
data class ValidatedAgentHubEndpoint(
    val baseUrl: String,
    val isHttps: Boolean,
    val host: String,
)

/**
 * Validates [rawUrl] and enforces the HTTPS-only credential transport boundary.
 * Plain `http://` is permitted only for loopback, private LAN, and Tailnet addresses
 * (`localhost`, `::1`, `127.0.0.0/8`, `10.0.0.0/8`, `100.64.0.0/10`, `172.16.0.0/12`,
 * `192.168.0.0/16`, `169.254.0.0/16`, IPv6 ULA `fc00::/7`, link-local `fe80::/10`,
 * `.ts.net`, `.local`, `.lan`, `.localhost`, `.internal`).
 */
fun validateAgentHubEndpoint(rawUrl: String): ValidatedAgentHubEndpoint {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty()) {
        throw AgentHubException.InvalidUrl("AgentHub gateway URL is required.")
    }
    val schemeSeparator = trimmed.indexOf("://")
    if (schemeSeparator <= 0) {
        throw AgentHubException.InvalidUrl("Gateway URL must start with https:// or http://.")
    }
    val scheme = trimmed.substring(0, schemeSeparator).lowercase()
    if (scheme != "http" && scheme != "https") {
        throw AgentHubException.InvalidUrl("Unsupported URL scheme '$scheme://'. Use https:// or http://.")
    }

    val afterScheme = trimmed.substring(schemeSeparator + 3)
    val authorityEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) afterScheme.length else it }
    val authority = afterScheme.substring(0, authorityEnd)
    if ('@' in authority) {
        throw AgentHubException.InvalidUrl("Gateway URL must not contain embedded user credentials.")
    }

    val builder = try {
        URLBuilder().takeFrom(trimmed)
    } catch (e: IllegalArgumentException) {
        throw AgentHubException.InvalidUrl("Invalid gateway URL: ${e.message ?: "malformed address"}")
    } catch (e: Exception) {
        throw AgentHubException.InvalidUrl("Invalid gateway URL: ${e.message ?: e::class.simpleName}")
    }

    if (builder.user != null || builder.password != null) {
        throw AgentHubException.InvalidUrl("Gateway URL must not contain embedded user credentials.")
    }

    val host = builder.host.trim()
    if (host.isEmpty()) {
        throw AgentHubException.InvalidUrl("Gateway URL is missing a host name.")
    }

    val isHttps = builder.protocol == URLProtocol.HTTPS
    if (!isHttps && !isAllowedPlainHttpHost(host)) {
        throw AgentHubException.InsecureTransport(trimmed)
    }

    builder.parameters.clear()
    builder.fragment = ""
    builder.encodedPath = builder.encodedPath.trimEnd('/')
    val normalized = builder.buildString().trimEnd('/')
    return ValidatedAgentHubEndpoint(baseUrl = normalized, isHttps = isHttps, host = host)
}

/** True when [host] is on loopback, private LAN, or Tailnet, where plain HTTP credentials are safe. */
internal fun isAllowedPlainHttpHost(host: String): Boolean {
    val normalized = host.lowercase().trim('[', ']').trimEnd('.')
    if (normalized.isEmpty()) return false
    if (normalized == "localhost") return true
    if (PLAIN_HTTP_SUFFIXES.any { suffix -> normalized.endsWith(suffix) && normalized.length > suffix.length }) {
        return true
    }
    if (':' in normalized) {
        val hextets = parseIpv6Hextets(normalized) ?: return false
        return isAllowedPrivateIpv6(hextets)
    }
    val octets = parseStrictIpv4(normalized) ?: return false
    return isAllowedPrivateIpv4(octets[0], octets[1])
}

private fun isAllowedPrivateIpv4(a: Int, b: Int): Boolean =
    a == 127 ||
        a == 10 ||
        (a == 100 && b in 64..127) ||
        (a == 172 && b in 16..31) ||
        (a == 192 && b == 168) ||
        (a == 169 && b == 254)

private fun isAllowedPrivateIpv6(h: IntArray): Boolean {
    // Loopback ::1 (including expanded 0:0:0:0:0:0:0:1)
    if (h[0] == 0 && h[1] == 0 && h[2] == 0 && h[3] == 0 && h[4] == 0 && h[5] == 0 && h[6] == 0 && h[7] == 1) {
        return true
    }
    // Unique Local Address fc00::/7 (fc00..fdff)
    if (h[0] in 0xfc00..0xfdff) return true
    // Link-Local fe80::/10 (fe80..febf)
    if (h[0] in 0xfe80..0xfebf) return true
    // IPv4-mapped IPv6 ::ffff:a.b.c.d
    if (h[0] == 0 && h[1] == 0 && h[2] == 0 && h[3] == 0 && h[4] == 0 && h[5] == 0xffff) {
        val a = (h[6] ushr 8) and 0xff
        val b = h[6] and 0xff
        return isAllowedPrivateIpv4(a, b)
    }
    return false
}

private fun parseStrictIpv4(host: String): IntArray? {
    val parts = host.split('.')
    if (parts.size != 4) return null
    val out = IntArray(4)
    for (i in 0..3) {
        val part = parts[i]
        if (!STRICT_IPV4_OCTET.matches(part)) return null
        val value = part.toIntOrNull() ?: return null
        if (value !in 0..255) return null
        out[i] = value
    }
    return out
}

private fun parseIpv6Hextets(raw: String): IntArray? {
    val zoneIdx = raw.indexOf('%')
    val addr = if (zoneIdx >= 0) {
        val zone = raw.substring(zoneIdx + 1)
        if (zone.isEmpty() || !IPV6_ZONE_REGEX.matches(zone)) return null
        raw.substring(0, zoneIdx)
    } else {
        raw
    }
    if (addr.isEmpty() || ":::" in addr) return null

    val doubleColonIdx = addr.indexOf("::")
    if (doubleColonIdx >= 0 && addr.indexOf("::", doubleColonIdx + 2) >= 0) {
        return null
    }

    val leftTokens = if (doubleColonIdx < 0) {
        addr.split(':')
    } else {
        val leftStr = addr.substring(0, doubleColonIdx)
        if (leftStr.isEmpty()) emptyList() else leftStr.split(':')
    }
    val rightTokens = if (doubleColonIdx < 0) {
        emptyList()
    } else {
        val rightStr = addr.substring(doubleColonIdx + 2)
        if (rightStr.isEmpty()) emptyList() else rightStr.split(':')
    }

    val leftVals = parseHextetSequence(leftTokens, allowTrailingIpv4 = doubleColonIdx < 0) ?: return null
    val rightVals = parseHextetSequence(rightTokens, allowTrailingIpv4 = true) ?: return null

    if (doubleColonIdx < 0) {
        if (leftVals.size != 8) return null
        return leftVals.toIntArray()
    }
    val totalPresent = leftVals.size + rightVals.size
    if (totalPresent >= 8) return null
    val out = IntArray(8)
    for (i in leftVals.indices) out[i] = leftVals[i]
    val rightOffset = 8 - rightVals.size
    for (i in rightVals.indices) out[rightOffset + i] = rightVals[i]
    return out
}

private fun parseHextetSequence(tokens: List<String>, allowTrailingIpv4: Boolean): List<Int>? {
    if (tokens.isEmpty()) return emptyList()
    val result = ArrayList<Int>(tokens.size + 1)
    for (i in tokens.indices) {
        val token = tokens[i]
        if ('.' in token) {
            if (!allowTrailingIpv4 || i != tokens.lastIndex) return null
            val v4 = parseStrictIpv4(token) ?: return null
            result += (v4[0] shl 8) or v4[1]
            result += (v4[2] shl 8) or v4[3]
        } else {
            if (!IPV6_HEXTET_REGEX.matches(token)) return null
            val value = token.toIntOrNull(16) ?: return null
            if (value !in 0..0xffff) return null
            result += value
        }
    }
    return result
}

private val PLAIN_HTTP_SUFFIXES = listOf(".ts.net", ".local", ".lan", ".localhost", ".internal")
private val STRICT_IPV4_OCTET = Regex("^(0|[1-9][0-9]{0,2})$")
private val IPV6_HEXTET_REGEX = Regex("^[0-9a-f]{1,4}$")
private val IPV6_ZONE_REGEX = Regex("^[0-9a-zA-Z._%-]+$")

/**
 * Ktor HTTP client for AgentHub Remote v3 APIs (`/v3/remote/...`, aligned with AgentHub v2.8.9).
 * Enforces HTTPS-only credential transport for public hosts, 15s timeouts, bounded response reads,
 * and tolerant JSON decoding.
 */
class AgentHubClient(
    private val httpClient: HttpClient,
    private val clock: () -> Long = { getTimeMillis() },
) {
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
        hostGeneration: Long = 0L,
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
        hostGeneration: Long = 0L,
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
        hostGeneration: Long = 0L,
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
        hostGeneration: Long = 0L,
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
        hostGeneration: Long,
        command: JsonObject,
    ): AgentHubCommandResult {
        val (endpoint, cleanConfig) = requireAuthenticatedConfig(config)
        val url = "${endpoint.baseUrl}/v3/remote/runners/${runnerId.encodeURLPathPart()}/commands"
        val envelope = buildJsonObject {
            put("client_cmd_id", clientCmdId)
            put("hub_session_id", hubId)
            put("host_generation", hostGeneration)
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
        if (!clean.isConfigured) {
            throw AgentHubException.NotConfigured()
        }
        val endpoint = validateAgentHubEndpoint(clean.baseUrl)
        return endpoint to clean
    }

    private fun HttpRequestBuilder.applyAgentHubDefaults(
        endpoint: ValidatedAgentHubEndpoint,
        config: AgentHubConfig,
    ) {
        header(HttpHeaders.Authorization, "Bearer ${config.bearerToken}")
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
        val text = runCatching { readBoundedText(response, MAX_ERROR_RESPONSE_BYTES) }.getOrNull()?.trim().orEmpty()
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
