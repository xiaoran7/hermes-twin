package dev.hermeskotlin.core.vscreen

import dev.hermeskotlin.core.network.HermesJson
import io.ktor.client.HttpClient
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.timeout
import io.ktor.client.request.accept
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.contentLength
import io.ktor.http.contentType
import io.ktor.http.hostWithPortIfSpecified
import io.ktor.http.isSuccess
import io.ktor.util.date.getTimeMillis
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.readByteArray
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Ktor HTTP client for Agent-VScreen `POST /v2/run` and `/v2/ping` local port discovery (`18765..18774`).
 *
 * Key invariants:
 * 1. Recoverable UI outcomes (`NOT_FOUND`, `AMBIGUOUS`, `STALE_ELEMENT`, `STEP_MISSED`, `NO_CHANGE`,
 *    `USER_TAKEOVER`, `APP_PARKED`, `BUSY`, `APP_WITH_USER`, etc.) are explicitly marked
 *    `recoverable = true, transportError = false` while preserving fetched/inline screenshots.
 * 2. Auth/server/network/redirect failures (non-2xx HTTP, timeout, unreachable, bad JSON) are marked
 *    `transportError = true, recoverable = false`.
 * 3. Screenshot payloads (both inline and fetched) enforce strict same-origin validation and cap
 *    binary size to [MAX_SCREENSHOT_BYTES] (1.2 MB / <= 1.6M Base64 chars).
 */
class VScreenClient(
    private val httpClient: HttpClient,
    private val now: () -> Long = ::getTimeMillis,
) {
    private val discoveryLock = Mutex()
    private var cachedLocalOrigin: String? = null

    /**
     * Finds a reachable Agent-VScreen endpoint. When [VScreenConfig.endpointUrl] is blank or loopback
     * and [VScreenConfig.autoProbeLocalPorts] is enabled, scans `127.0.0.1:18765..18774` via `/v2/ping`.
     */
    suspend fun probeEndpoint(config: VScreenConfig): String? {
        val raw = config.normalizedEndpoint
        if (raw.isNotEmpty()) {
            val origin = normalizeOrigin(raw) ?: return null
            if (pingOrigin(origin)) {
                if (isLocalOrigin(origin)) setCachedLocalOrigin(origin)
                return origin
            }
            if (isLocalOrigin(origin) && config.autoProbeLocalPorts) {
                clearCachedLocalOriginIf(origin)
                val triedPort = runCatching { Url(origin).port }.getOrNull()
                return scanLocalPorts(skipPort = triedPort)
            }
            return null
        }
        if (!config.autoProbeLocalPorts) return null
        val cached = getCachedLocalOrigin()
        if (cached != null && pingOrigin(cached)) return cached
        if (cached != null) clearCachedLocalOriginIf(cached)
        val triedPort = cached?.let { runCatching { Url(it).port }.getOrNull() }
        return scanLocalPorts(skipPort = triedPort)
    }

    /** Queries Agent-VScreen `status` (Shizuku/privilege readiness, active display, keeps, blocking items). */
    suspend fun status(
        config: VScreenConfig,
        session: String = config.defaultSession,
    ): VScreenStatus {
        val checkedAt = now()
        val result = run(
            config = config,
            args = listOf("status"),
            session = session,
            fetchScreenshot = false,
        )
        val effectiveOrigin = result.resolvedOrigin ?: config.normalizedEndpoint
        if (result.transportError) {
            val authFailed = result.code in AUTH_ERROR_CODES
            return VScreenStatus(
                reachable = authFailed,
                ready = false,
                endpointUrl = effectiveOrigin,
                error = result.rawOutput.ifBlank { result.code },
                checkedAtMillis = checkedAt,
            )
        }
        val payload = result.rawPayload ?: JsonObject(emptyMap())
        val readinessItems = payload["readiness"] as? JsonArray
        val blocking = readinessItems?.mapNotNull { entry ->
            val obj = entry as? JsonObject ?: return@mapNotNull null
            if (obj.boolean("blocking") == true) {
                obj.string("title") ?: obj.string("code")
            } else {
                null
            }
        }.orEmpty()
        val keepsCount = (payload["keeps"] as? JsonArray)?.size ?: 0
        val appVersion = payload.string("app_version")
            ?: (payload["version"] as? JsonObject)?.string("app")
        return VScreenStatus(
            reachable = true,
            ready = payload.boolean("ready") ?: result.ok,
            endpointUrl = effectiveOrigin,
            appVersion = appVersion,
            privilege = payload.string("privilege"),
            connection = payload.string("connection"),
            connectionError = payload.string("connection_error"),
            accessibilityConnected = payload.boolean("accessibility_connected") == true,
            displayId = payload.int("display_id"),
            currentApp = payload.string("current_app"),
            userTakeover = payload.boolean("user_takeover") == true,
            userStopped = payload.boolean("user_stopped") == true,
            activeKeeps = keepsCount,
            blockingReasons = blocking,
            resumeHint = payload.string("resume_hint"),
            error = if (!result.ok) result.rawOutput.ifBlank { result.code } else null,
            checkedAtMillis = checkedAt,
        )
    }

    /** Launches [app] (app name or Android package) on the virtual display. */
    suspend fun launch(
        config: VScreenConfig,
        app: String,
        title: String? = null,
        asked: Boolean = false,
        session: String = config.defaultSession,
    ): VScreenRunResult {
        val cleanApp = app.trim()
        if (cleanApp.isEmpty()) {
            return transportFailure("INVALID_ARGS", "App name or package is required.", session)
        }
        val argv = buildList {
            add("launch")
            add(cleanApp)
            if (asked) add("--asked")
            title?.trim()?.takeIf { it.isNotEmpty() }?.let {
                add("--title")
                add(it.take(40))
            }
        }
        return run(config, argv, session = session, fetchScreenshot = true)
    }

    /** Executes Agent-VScreen `act` DSL steps with optional `--stop` and `--keep` parameters. */
    suspend fun act(
        config: VScreenConfig,
        steps: String = "",
        stop: String? = null,
        keep: String? = null,
        keepFor: String? = null,
        fast: Boolean = false,
        bare: Boolean = false,
        session: String = config.defaultSession,
    ): VScreenRunResult {
        val argv = buildList {
            add("act")
            val cleanSteps = steps.trim()
            if (cleanSteps.isNotEmpty()) add(cleanSteps)
            if (fast) add("--fast")
            if (bare) add("--bare")
            stop?.trim()?.takeIf { it.isNotEmpty() }?.let {
                add("--stop")
                add(it)
            }
            val cleanKeep = keep?.trim()?.lowercase().orEmpty()
            if (cleanKeep == "notify" || cleanKeep == "wake") {
                add("--keep")
                add(cleanKeep)
                keepFor?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    add("--for")
                    add(it)
                }
            }
        }
        return run(config, argv, session = session, fetchScreenshot = true)
    }

    /** Observes the virtual display (`look`, `status`, `apps`, `events`, or `keep`). */
    suspend fun observe(
        config: VScreenConfig,
        action: String = "look",
        region: String? = null,
        detail: String? = null,
        session: String = config.defaultSession,
    ): VScreenRunResult {
        val cleanAction = action.trim().lowercase().ifEmpty { "look" }
        val argv = when (cleanAction) {
            "look" -> buildList {
                add("look")
                region?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
                detail?.trim()?.lowercase()?.takeIf { it in setOf("low", "normal", "high") }?.let {
                    add("--detail")
                    add(it)
                }
            }
            "status", "apps", "events", "keep" -> listOf(cleanAction)
            else -> return transportFailure("INVALID_ARGS", "Unsupported observe action: $cleanAction", session)
        }
        return run(config, argv, session = session, fetchScreenshot = cleanAction == "look")
    }

    /** Moves an app between main screen and virtual display (`in`, `out`, `park`, `unpark`). */
    suspend fun handoff(
        config: VScreenConfig,
        direction: String,
        app: String? = null,
        session: String = config.defaultSession,
    ): VScreenRunResult {
        val cleanDirection = direction.trim().lowercase()
        if (cleanDirection !in setOf("in", "out", "park", "unpark")) {
            return transportFailure("INVALID_ARGS", "Unsupported handoff direction: $direction", session)
        }
        val argv = buildList {
            add("handoff")
            add(cleanDirection)
            app?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
        }
        return run(config, argv, session = session, fetchScreenshot = true)
    }

    /** Halts Agent-VScreen execution (used by the immediate kill-switch). */
    suspend fun stop(
        config: VScreenConfig,
        target: String? = null,
        session: String = config.defaultSession,
    ): VScreenRunResult {
        val argv = buildList {
            add("stop")
            target?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
        }
        return run(config, argv, session = session, fetchScreenshot = false)
    }

    /** Runs an arbitrary Agent-VScreen argv list against `POST /v2/run`. */
    suspend fun run(
        config: VScreenConfig,
        args: List<String>,
        session: String = config.defaultSession,
        requestId: String? = null,
        lang: String? = null,
        fetchScreenshot: Boolean = true,
    ): VScreenRunResult {
        val cleanSession = sanitizeSession(session, config.defaultSession)
        if (args.isEmpty()) {
            return transportFailure("INVALID_ARGS", "Command args must not be empty.", cleanSession)
        }
        val origin = resolveInitialOrigin(config)
            ?: return if (config.normalizedEndpoint.isNotEmpty()) {
                transportFailure("INVALID_ENDPOINT", "Invalid Agent-VScreen URL: ${config.normalizedEndpoint}", cleanSession)
            } else if (!config.autoProbeLocalPorts) {
                transportFailure("VSCREEN_UNCONFIGURED", "Agent-VScreen endpoint is not configured.", cleanSession)
            } else {
                transportFailure("NOT_CONNECTED", "No local Agent-VScreen instance responded on ports 18765..18774.", cleanSession)
            }

        val firstAttempt = executeRunRequest(origin, config, args, cleanSession, requestId, lang, fetchScreenshot)
        if (firstAttempt != null) return firstAttempt

        // Network/connect error on a local endpoint: compare-and-clear cache and scan sibling local ports once.
        if (config.autoProbeLocalPorts && isLocalOrigin(origin)) {
            clearCachedLocalOriginIf(origin)
            val failedPort = runCatching { Url(origin).port }.getOrNull()
            val fallback = scanLocalPorts(skipPort = failedPort)
            if (fallback != null && fallback != origin) {
                val secondAttempt = executeRunRequest(fallback, config, args, cleanSession, requestId, lang, fetchScreenshot)
                if (secondAttempt != null) return secondAttempt
            }
        }
        return transportFailure(
            code = "TRANSPORT_ERROR",
            detail = "Could not reach Agent-VScreen at $origin.",
            session = cleanSession,
            resolvedOrigin = origin,
        )
    }

    /**
     * Sends `POST <origin>/v2/run`. Returns null ONLY on network/connect-refused exceptions so callers can
     * trigger local port fallback scan; HTTP non-2xx and timeouts return a concrete [VScreenRunResult]
     * without clearing [cachedLocalOrigin] or retrying non-idempotent commands.
     */
    private suspend fun executeRunRequest(
        origin: String,
        config: VScreenConfig,
        args: List<String>,
        session: String,
        requestId: String?,
        lang: String?,
        fetchScreenshot: Boolean,
    ): VScreenRunResult? {
        val cleanReqId = requestId?.trim()?.take(64)?.takeIf { it.isNotEmpty() }
        val cleanLang = lang?.trim()?.lowercase()?.takeIf { it == "zh" || it == "en" }
        val body = buildJsonObject {
            put("args", JsonArray(args.map(::JsonPrimitive)))
            put("session", session)
            if (cleanReqId != null) put("request_id", cleanReqId)
        }
        val response = try {
            httpClient.post("$origin/v2/run") {
                contentType(ContentType.Application.Json)
                accept(ContentType.Application.Json)
                header(HEADER_SESSION, session)
                config.token.trim().takeIf { it.isNotEmpty() }?.let { header(HttpHeaders.Authorization, "Bearer $it") }
                cleanReqId?.let { header(HEADER_REQUEST_ID, it) }
                cleanLang?.let { header(HEADER_LANG, it) }
                timeout {
                    connectTimeoutMillis = CONNECT_TIMEOUT_MS
                    socketTimeoutMillis = RUN_TIMEOUT_MS
                    requestTimeoutMillis = RUN_TIMEOUT_MS
                }
                setBody(HermesJson.encodeToString(JsonObject.serializer(), body))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: HttpRequestTimeoutException) {
            return transportFailure("TIMEOUT", "Agent-VScreen timed out waiting for ${args.first()}.", session, resolvedOrigin = origin)
        } catch (_: SocketTimeoutException) {
            return transportFailure("TIMEOUT", "Agent-VScreen socket timed out waiting for ${args.first()}.", session, resolvedOrigin = origin)
        } catch (_: ConnectTimeoutException) {
            return transportFailure("TIMEOUT", "Agent-VScreen connection timed out at $origin.", session, resolvedOrigin = origin)
        } catch (_: Exception) {
            // Connection refused / socket error: signal caller to try local port scan when eligible.
            return null
        }

        return parseRunResponse(origin, config, session, response, fetchScreenshot)
    }

    private suspend fun parseRunResponse(
        origin: String,
        config: VScreenConfig,
        session: String,
        response: HttpResponse,
        fetchScreenshot: Boolean,
    ): VScreenRunResult {
        val statusCode = response.status.value
        val isSuccessStatus = statusCode in 200..299
        val contentLen = response.contentLength() ?: 0L
        if (isSuccessStatus && contentLen > MAX_RUN_RESPONSE_BYTES) {
            return transportFailure(
                code = "RESPONSE_TOO_LARGE",
                detail = "Agent-VScreen response exceeded $MAX_RUN_RESPONSE_BYTES bytes.",
                session = session,
                resolvedOrigin = origin,
            )
        }

        val rawBytes = try {
            val readCap = if (isSuccessStatus) MAX_RUN_RESPONSE_BYTES + 1L else MAX_ERROR_RESPONSE_BYTES
            response.bodyAsChannel().readRemaining(readCap).readByteArray()
        } catch (e: CancellationException) {
            throw e
        } catch (_: HttpRequestTimeoutException) {
            return transportFailure("TIMEOUT", "Agent-VScreen timed out reading response.", session, resolvedOrigin = origin)
        } catch (_: SocketTimeoutException) {
            return transportFailure("TIMEOUT", "Agent-VScreen socket timed out reading response.", session, resolvedOrigin = origin)
        } catch (_: Exception) {
            ByteArray(0)
        }

        if (isSuccessStatus && rawBytes.size > MAX_RUN_RESPONSE_BYTES) {
            return transportFailure(
                code = "RESPONSE_TOO_LARGE",
                detail = "Agent-VScreen response exceeded $MAX_RUN_RESPONSE_BYTES bytes.",
                session = session,
                resolvedOrigin = origin,
            )
        }

        val rawBody = rawBytes.decodeToString()
        val parsedObj = runCatching { HermesJson.parseToJsonElement(rawBody) as? JsonObject }.getOrNull()

        if (statusCode == 401 || statusCode == 403) {
            val code = parsedObj?.string("code")?.uppercase() ?: "AUTH_FAILED"
            val detail = parsedObj?.string("text") ?: parsedObj?.string("error") ?: "Agent-VScreen rejected credentials (HTTP $statusCode)."
            return transportFailure(code, detail, session, resolvedOrigin = origin)
        }
        if (!isSuccessStatus) {
            val code = if (statusCode >= 400) {
                parsedObj?.string("code")?.uppercase() ?: "HTTP_$statusCode"
            } else {
                "HTTP_$statusCode"
            }
            val detail = parsedObj?.string("text") ?: parsedObj?.string("error") ?: "Agent-VScreen returned HTTP $statusCode."
            return transportFailure(code, detail, session, resolvedOrigin = origin)
        }
        if (parsedObj == null) {
            return transportFailure("BAD_RESPONSE", "Agent-VScreen returned non-JSON response.", session, resolvedOrigin = origin)
        }

        val ok = parsedObj.boolean("ok") == true
        val exitCode = parsedObj.int("exit") ?: if (ok) 0 else 1
        val code = parsedObj.string("code")?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
            ?: if (ok) "OK" else "STEP_MISSED"
        val resolvedSession = parsedObj.string("session")?.takeIf { it.isNotBlank() } ?: session
        val rawOutput = parsedObj.string("text") ?: parsedObj.string("error") ?: parsedObj.string("message") ?: ""
        val screenElement = parsedObj["screen"]
        val hasStructuredScreen = screenElement is JsonObject
        val normalizedScreen = screenElement?.takeUnless { it is JsonNull }
        val meanwhile = (parsedObj["meanwhile"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
            .orEmpty()
        val outcome = parsedObj.string("outcome")
        val nextFromServer = parsedObj.string("next")?.takeIf { it.isNotBlank() }

        // Extract inline or linked screenshot BEFORE error classification so recoverable UI failures keep screenshots.
        val inlineShot = extractInlineScreenshot(parsedObj)
        val shotPath = extractScreenshotPath(parsedObj)
        val fetchedShot = if (inlineShot == null && shotPath != null && fetchScreenshot) {
            fetchSameOriginScreenshot(origin, config, shotPath, resolvedSession)
        } else {
            null
        }
        val finalBase64 = inlineShot?.first ?: fetchedShot?.first
        val finalMime = inlineShot?.second ?: fetchedShot?.second

        val isFatal = !ok && VScreenCodes.isFatal(code)
        val isRecoverable = !ok && !isFatal && (
            VScreenCodes.isRecoverable(code) ||
                hasStructuredScreen ||
                finalBase64 != null ||
                shotPath != null
            )
        val next = nextFromServer ?: if (isRecoverable) "look" else "none"

        return VScreenRunResult(
            ok = ok,
            recoverable = isRecoverable,
            exitCode = exitCode,
            code = code,
            screen = normalizedScreen,
            meanwhile = meanwhile,
            next = next,
            screenshotBase64 = finalBase64,
            screenshotPath = shotPath,
            transportError = isFatal,
            rawOutput = rawOutput,
            session = resolvedSession,
            screenshotMime = finalMime,
            outcome = outcome,
            rawPayload = parsedObj,
            resolvedOrigin = origin,
        )
    }

    private suspend fun resolveInitialOrigin(config: VScreenConfig): String? {
        val configured = config.normalizedEndpoint
        if (configured.isNotEmpty()) return normalizeOrigin(configured)
        if (!config.autoProbeLocalPorts) return null
        getCachedLocalOrigin()?.let { return it }
        return scanLocalPorts(skipPort = null)
    }

    private suspend fun scanLocalPorts(skipPort: Int?): String? = discoveryLock.withLock {
        val existing = cachedLocalOrigin
        if (existing != null) {
            val existingPort = runCatching { Url(existing).port }.getOrNull()
            if (existingPort != skipPort && pingOrigin(existing)) {
                return@withLock existing
            }
        }
        for (port in LOCAL_PORT_RANGE) {
            if (port == skipPort) continue
            val candidate = "http://127.0.0.1:$port"
            if (pingOrigin(candidate)) {
                cachedLocalOrigin = candidate
                return@withLock candidate
            }
        }
        null
    }

    private suspend fun pingOrigin(origin: String): Boolean {
        return try {
            val response = httpClient.get("$origin/v2/ping") {
                accept(ContentType.Application.Json)
                timeout {
                    connectTimeoutMillis = PING_TIMEOUT_MS
                    socketTimeoutMillis = PING_TIMEOUT_MS
                    requestTimeoutMillis = PING_TIMEOUT_MS
                }
            }
            if (!response.status.isSuccess()) return false
            val body = response.bodyAsChannel().readRemaining(MAX_ERROR_RESPONSE_BYTES).readByteArray().decodeToString()
            val obj = HermesJson.parseToJsonElement(body) as? JsonObject ?: return false
            obj.boolean("ok") == true && obj.string("app") == "agent-vscreen"
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Port is unused, refused, or running a non-VScreen service.
            false
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun fetchSameOriginScreenshot(
        origin: String,
        config: VScreenConfig,
        imageRef: String,
        session: String,
    ): Pair<String, String>? {
        val resolved = resolveSameOriginUrl(origin, imageRef) ?: return null
        return try {
            val response = httpClient.get(resolved) {
                header(HEADER_SESSION, session)
                config.token.trim().takeIf { it.isNotEmpty() }?.let { header(HttpHeaders.Authorization, "Bearer $it") }
                timeout {
                    connectTimeoutMillis = CONNECT_TIMEOUT_MS
                    socketTimeoutMillis = SHOT_TIMEOUT_MS
                    requestTimeoutMillis = SHOT_TIMEOUT_MS
                }
            }
            if (!response.status.isSuccess()) return null
            if ((response.contentLength() ?: 0L) > MAX_SCREENSHOT_BYTES) return null
            val bytes = response.bodyAsChannel().readRemaining(MAX_SCREENSHOT_BYTES + 1L).readByteArray()
            if (bytes.isEmpty() || bytes.size > MAX_SCREENSHOT_BYTES) return null
            val encoded = Base64.encode(bytes)
            if (encoded.length > MAX_SCREENSHOT_BASE64_CHARS) return null
            val mime = detectImageMime(bytes, response.contentType()?.toString().orEmpty())
            encoded to mime
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Screenshot fetch is best-effort and must never turn a valid UI outcome into a crash.
            null
        }
    }

    private suspend fun getCachedLocalOrigin(): String? = discoveryLock.withLock { cachedLocalOrigin }

    private suspend fun setCachedLocalOrigin(origin: String?) = discoveryLock.withLock { cachedLocalOrigin = origin }

    private suspend fun clearCachedLocalOriginIf(failedOrigin: String) = discoveryLock.withLock {
        if (cachedLocalOrigin == failedOrigin) {
            cachedLocalOrigin = null
        }
    }

    private fun transportFailure(
        code: String,
        detail: String,
        session: String,
        resolvedOrigin: String? = null,
    ): VScreenRunResult =
        VScreenRunResult(
            ok = false,
            recoverable = false,
            exitCode = 3,
            code = code,
            transportError = true,
            rawOutput = detail,
            session = session,
            resolvedOrigin = resolvedOrigin,
        )

    companion object {
        val LOCAL_PORT_RANGE: IntRange = 18765..18774
        const val HEADER_SESSION = "X-VScreen-Session"
        const val HEADER_REQUEST_ID = "X-VScreen-Request-Id"
        const val HEADER_LANG = "X-VScreen-Lang"
        const val MAX_SCREENSHOT_BYTES = 1_200_000
        const val MAX_SCREENSHOT_BASE64_CHARS = 1_600_000
        const val MAX_RUN_RESPONSE_BYTES = 4 * 1024 * 1024
        private const val MAX_ERROR_RESPONSE_BYTES = 64 * 1024L
        private const val MAX_INLINE_BASE64_RAW_CHARS = MAX_SCREENSHOT_BASE64_CHARS + 64_000
        private const val PING_TIMEOUT_MS = 1_500L
        private const val CONNECT_TIMEOUT_MS = 5_000L
        private const val RUN_TIMEOUT_MS = 65_000L
        private const val SHOT_TIMEOUT_MS = 10_000L
        private val SESSION_REGEX = Regex("^[A-Za-z0-9_.:-]{1,64}$")
        private val SCHEME_REGEX = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
        private val AUTH_ERROR_CODES = setOf("UNAUTHORIZED", "AUTH_FAILED", "BAD_TOKEN", "BAD_SIGNATURE", "FORBIDDEN", "PEER_DENIED")

        /** Normalizes an Agent-VScreen base URL into `http(s)://host[:port]`, or null if malformed. */
        fun normalizeOrigin(raw: String): String? {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isEmpty()) return null
            val candidate = if (trimmed.contains("://")) trimmed else "http://$trimmed"
            val parsed = runCatching { Url(candidate) }.getOrNull() ?: return null
            if (parsed.protocol != URLProtocol.HTTP && parsed.protocol != URLProtocol.HTTPS) return null
            if (parsed.host.isBlank()) return null
            return "${parsed.protocol.name}://${parsed.hostWithPortIfSpecified}"
        }

        /** True when [origin] points to local loopback (`127.0.0.1`, `localhost`, or `::1`). */
        fun isLocalOrigin(origin: String): Boolean {
            val host = runCatching { Url(origin).host.lowercase() }.getOrNull() ?: return false
            return host == "127.0.0.1" || host == "localhost" || host == "::1"
        }

        /**
         * Resolves [imageRef] (absolute, root-relative, or relative path without leading `/`) against
         * `origin + "/"` and accepts it only when scheme, host, and port match [origin] strictly.
         */
        internal fun resolveSameOriginUrl(origin: String, imageRef: String): String? {
            val ref = imageRef.trim()
            if (ref.isEmpty() || ref.startsWith("//")) return null
            if (ref.any { it < ' ' || it == '\\' }) return null
            val cleanOrigin = origin.trimEnd('/')
            val base = runCatching { Url(cleanOrigin) }.getOrNull() ?: return null
            if (base.protocol != URLProtocol.HTTP && base.protocol != URLProtocol.HTTPS) return null

            val candidate = when {
                SCHEME_REGEX.containsMatchIn(ref) -> ref
                ref.startsWith("/") -> "$cleanOrigin$ref"
                else -> "$cleanOrigin/$ref"
            }
            val target = runCatching { Url(candidate) }.getOrNull() ?: return null
            val sameOrigin = base.protocol == target.protocol &&
                base.host.equals(target.host, ignoreCase = true) &&
                base.port == target.port &&
                target.user == null &&
                target.password == null
            return if (sameOrigin) target.toString() else null
        }

        fun sanitizeSession(raw: String?, fallback: String = VScreenConfig.DEFAULT_SESSION): String {
            val clean = raw?.trim().orEmpty()
            return if (SESSION_REGEX.matches(clean)) clean else fallback.takeIf { SESSION_REGEX.matches(it) } ?: VScreenConfig.DEFAULT_SESSION
        }

        private fun extractInlineScreenshot(obj: JsonObject): Pair<String, String>? {
            val raw = (obj.string("screenshot_b64") ?: obj.string("image_base64"))?.trim()?.takeIf { it.isNotEmpty() }
                ?: return null
            val explicitMime = obj.string("screenshot_mime") ?: obj.string("image_mime")
            if (raw.startsWith("data:image/")) {
                val comma = raw.indexOf(',')
                if (comma <= 0) return null
                val mime = raw.substring(5, comma).substringBefore(';').ifBlank { "image/jpeg" }
                val b64 = normalizeBoundedBase64(raw.substring(comma + 1)) ?: return null
                return b64 to mime
            }
            val b64 = normalizeBoundedBase64(raw) ?: return null
            return b64 to (explicitMime?.takeIf { it.isNotBlank() } ?: "image/jpeg")
        }

        private fun normalizeBoundedBase64(raw: String): String? {
            if (raw.isEmpty() || raw.length > MAX_INLINE_BASE64_RAW_CHARS) return null
            val compact = if (raw.any(Char::isWhitespace)) raw.filterNot(Char::isWhitespace) else raw
            if (compact.isEmpty() || compact.length > MAX_SCREENSHOT_BASE64_CHARS) return null
            val padding = when {
                compact.endsWith("==") -> 2
                compact.endsWith("=") -> 1
                else -> 0
            }
            val estimatedBytes = ((compact.length.toLong() * 3L) / 4L) - padding
            if (estimatedBytes !in 1L..MAX_SCREENSHOT_BYTES.toLong()) return null
            return compact
        }

        private fun extractScreenshotPath(obj: JsonObject): String? {
            val screenObj = obj["screen"] as? JsonObject
            val screenImg = screenObj?.string("image")?.trim()?.takeIf { it.isNotEmpty() }
            if (screenImg != null) return screenImg
            val images = obj["images"] as? JsonArray ?: return null
            for (item in images) {
                val imgObj = item as? JsonObject ?: continue
                val url = imgObj.string("url")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: imgObj.string("full_url")?.trim()?.takeIf { it.isNotEmpty() }
                if (url != null) return url
            }
            return null
        }

        private fun detectImageMime(bytes: ByteArray, contentTypeHeader: String): String {
            val ct = contentTypeHeader.substringBefore(';').trim().lowercase()
            if (ct in setOf("image/jpeg", "image/png", "image/webp")) return ct
            if (bytes.size >= 8 &&
                bytes[0] == 0x89.toByte() &&
                bytes[1] == 0x50.toByte() &&
                bytes[2] == 0x4E.toByte() &&
                bytes[3] == 0x47.toByte()
            ) {
                return "image/png"
            }
            if (bytes.size >= 12 &&
                bytes[0] == 'R'.code.toByte() &&
                bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() &&
                bytes[3] == 'F'.code.toByte() &&
                bytes[8] == 'W'.code.toByte() &&
                bytes[9] == 'E'.code.toByte() &&
                bytes[10] == 'B'.code.toByte() &&
                bytes[11] == 'P'.code.toByte()
            ) {
                return "image/webp"
            }
            return "image/jpeg"
        }

        private fun JsonObject.string(key: String): String? =
            (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

        private fun JsonObject.boolean(key: String): Boolean? =
            (this[key] as? JsonPrimitive)?.booleanOrNull

        private fun JsonObject.int(key: String): Int? =
            (this[key] as? JsonPrimitive)?.intOrNull
    }
}
