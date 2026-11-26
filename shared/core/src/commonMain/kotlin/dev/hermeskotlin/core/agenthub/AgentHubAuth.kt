package dev.hermeskotlin.core.agenthub

import io.ktor.http.URLBuilder
import io.ktor.http.URLProtocol
import io.ktor.http.encodedPath
import io.ktor.http.takeFrom
import io.ktor.util.date.getTimeMillis

/** Canonical cookie names issued by AgentHub `POST /v1/auth/login`. */
const val AGENTHUB_HOST_SESSION_COOKIE_NAME = "__Host-agent_pulse_session"
const val AGENTHUB_SESSION_COOKIE_NAME = "agent_pulse_session"

private val ALLOWED_SESSION_COOKIE_NAMES = setOf(
    AGENTHUB_HOST_SESSION_COOKIE_NAME,
    AGENTHUB_SESSION_COOKIE_NAME,
)

/** Result of authenticating with AgentHub via `POST /v1/auth/login`. */
data class AgentHubLoginResult(
    val sessionCookie: String,
    val email: String,
    val displayName: String? = null,
)

/** Account profile returned by `GET /v1/auth/me`. */
data class AgentHubAccountInfo(
    val email: String,
    val displayName: String? = null,
)

/**
 * Validated AgentHub gateway endpoint carrying normalized base URL and transport security flag.
 */
data class ValidatedAgentHubEndpoint(
    val baseUrl: String,
    val isHttps: Boolean,
    val host: String,
)

/**
 * Extracts ONLY `name=value` for `agent_pulse_session` or `__Host-agent_pulse_session` from HTTP
 * `Set-Cookie` headers following RFC 6265 §5.3 sequential semantics:
 * - Later headers for the same cookie name overwrite earlier ones (last-header-wins).
 * - Clearing headers (empty/blank value, `Max-Age <= 0`, or expired `Expires` date) clear any
 *   earlier value stored in that cookie's slot.
 * - Rejects whitespace, semicolon, comma, quote, backslash, or control-character cookie values.
 * - When [allowHostPrefix] is `true` (HTTPS), prefers `__Host-agent_pulse_session` over
 *   `agent_pulse_session`; when `false` (plain HTTP LAN/Tailnet), skips `__Host-` and selects
 *   `agent_pulse_session` if present.
 */
fun parseAgentHubSessionCookie(
    setCookieHeaders: List<String>,
    allowHostPrefix: Boolean = true,
    nowEpochMs: Long = getTimeMillis(),
): String? {
    var hostCookie: String? = null
    var plainCookie: String? = null

    for (rawHeader in setCookieHeaders) {
        if (rawHeader.isBlank()) continue
        val segments = rawHeader.split(';')
        val pair = segments.firstOrNull()?.trim().orEmpty()
        if (pair.isEmpty()) continue
        val eqIdx = pair.indexOf('=')
        if (eqIdx <= 0) continue

        val name = pair.substring(0, eqIdx).trim()
        if (name !in ALLOWED_SESSION_COOKIE_NAMES) continue

        val value = pair.substring(eqIdx + 1)
        if (value.trim().isEmpty() || isExpiredCookieAttribute(segments, nowEpochMs)) {
            if (name == AGENTHUB_HOST_SESSION_COOKIE_NAME) {
                hostCookie = null
            } else {
                plainCookie = null
            }
            continue
        }
        if (!isValidCookieValue(value)) continue

        val normalized = "$name=$value"
        if (name == AGENTHUB_HOST_SESSION_COOKIE_NAME) {
            hostCookie = normalized
        } else {
            plainCookie = normalized
        }
    }

    return if (allowHostPrefix) {
        hostCookie ?: plainCookie
    } else {
        plainCookie
    }
}

/**
 * Validates and normalizes a stored `name=value` session cookie pair (no attributes or semicolons).
 * Returns an empty string if the cookie name or value is invalid.
 */
internal fun sanitizeAgentHubSessionCookie(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || ';' in trimmed) return ""
    val eqIdx = trimmed.indexOf('=')
    if (eqIdx <= 0) return ""
    val name = trimmed.substring(0, eqIdx)
    if (name !in ALLOWED_SESSION_COOKIE_NAMES) return ""
    val value = trimmed.substring(eqIdx + 1)
    if (!isValidCookieValue(value)) return ""
    return "$name=$value"
}

/** True when [cookie] carries the RFC 6265bis `__Host-` prefix and MUST only be sent over HTTPS. */
internal fun isHostPrefixedSessionCookie(cookie: String): Boolean =
    cookie.trim().startsWith("__Host-")

/**
 * Computes a normalized `scheme://host:effectivePort` origin key for [rawUrl], or `null` if [rawUrl]
 * is empty or cannot be parsed as an HTTP(S) URL. Used to prevent cross-origin cookie leakage.
 */
internal fun agentHubOriginKey(rawUrl: String): String? {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty()) return null
    val builder = runCatching { URLBuilder().takeFrom(trimmed) }.getOrNull() ?: return null
    val scheme = builder.protocol.name.lowercase()
    if (scheme != "http" && scheme != "https") return null
    val host = builder.host.trim().lowercase().trimEnd('.')
    if (host.isEmpty()) return null
    val port = if (builder.port in 1..65535) builder.port else builder.protocol.defaultPort
    return "$scheme://$host:$port"
}

/** True when [rawUrl] parses as an `https://` URL with a non-empty host. */
internal fun isHttpsAgentHubUrl(rawUrl: String): Boolean {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty()) return false
    val builder = runCatching { URLBuilder().takeFrom(trimmed) }.getOrNull() ?: return false
    return builder.protocol == URLProtocol.HTTPS && builder.host.trim().isNotEmpty()
}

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

private fun isValidCookieValue(value: String): Boolean {
    if (value.isEmpty()) return false
    for (ch in value) {
        val code = ch.code
        if (ch.isISOControl() || ch.isWhitespace()) return false
        if (code < 0x21 || code >= 0x7f) return false
        if (ch == ';' || ch == ',' || ch == '"' || ch == '\\') return false
    }
    return true
}

private fun isExpiredCookieAttribute(segments: List<String>, nowEpochMs: Long): Boolean {
    var maxAge: Long? = null
    var expiresYearAndMs: Pair<Int, Long>? = null
    for (i in 1 until segments.size) {
        val attr = segments[i].trim()
        val eq = attr.indexOf('=')
        if (eq <= 0) continue
        val attrName = attr.substring(0, eq).trim()
        val attrVal = attr.substring(eq + 1).trim()
        when {
            attrName.equals("Max-Age", ignoreCase = true) -> {
                attrVal.toLongOrNull()?.let { maxAge = it }
            }
            attrName.equals("Expires", ignoreCase = true) -> {
                parseCookieExpiresDate(attrVal)?.let { expiresYearAndMs = it }
            }
        }
    }
    // RFC 6265 §5.3: Max-Age takes precedence over Expires when both are present.
    maxAge?.let { return it <= 0L }
    expiresYearAndMs?.let { (year, epochMs) ->
        return year <= 1970 || epochMs <= nowEpochMs
    }
    return false
}

/**
 * Pure-Kotlin RFC 6265 §5.1.1 / HTTP date parser supporting RFC 1123, RFC 850, Netscape,
 * and asctime `Expires` values. Returns `(year, utcEpochMillis)` or `null` if unparseable.
 */
private fun parseCookieExpiresDate(raw: String): Pair<Int, Long>? {
    val tokens = raw.split(COOKIE_DATE_DELIMITERS).filter { it.isNotEmpty() }
    var hour: Int? = null
    var minute: Int? = null
    var second: Int? = null
    var day: Int? = null
    var month: Int? = null
    var year: Int? = null

    for (token in tokens) {
        if (hour == null && ':' in token) {
            val parts = token.split(':')
            if (parts.size == 3) {
                val h = parts[0].toIntOrNull()
                val m = parts[1].toIntOrNull()
                val s = parts[2].toIntOrNull()
                if (h != null && m != null && s != null) {
                    hour = h
                    minute = m
                    second = s
                    continue
                }
            }
        }
        if (month == null && token.length >= 3) {
            val parsedMonth = COOKIE_MONTH_PREFIXES[token.substring(0, 3).lowercase()]
            if (parsedMonth != null) {
                month = parsedMonth
                continue
            }
        }
        val num = token.toIntOrNull() ?: continue
        when {
            token.length == 4 && year == null -> year = num
            day == null && token.length in 1..2 -> day = num
            year == null && token.length == 2 -> year = if (num in 70..99) 1900 + num else 2000 + num
        }
    }

    val y = year ?: return null
    val mo = month ?: return null
    val d = day ?: return null
    val h = hour ?: return null
    val mi = minute ?: return null
    val s = second ?: return null
    if (y < 1601 || mo !in 1..12 || d !in 1..31 || h !in 0..23 || mi !in 0..59 || s !in 0..59) {
        return null
    }
    return y to utcEpochMillis(y, mo, d, h, mi, s)
}

private fun utcEpochMillis(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int): Long {
    val y = year.toLong() - if (month <= 2) 1L else 0L
    val era = if (y >= 0L) y / 400L else (y - 399L) / 400L
    val yoe = y - era * 400L
    val doy = (153L * (month + if (month > 2) -3 else 9) + 2L) / 5L + day - 1L
    val doe = yoe * 365L + yoe / 4L - yoe / 100L + doy
    val daysSinceEpoch = era * 146097L + doe - 719468L
    return ((daysSinceEpoch * 86_400L) + hour * 3_600L + minute * 60L + second) * 1_000L
}

private val COOKIE_DATE_DELIMITERS = Regex("[\\t ,\\-]+")
private val COOKIE_MONTH_PREFIXES = mapOf(
    "jan" to 1,
    "feb" to 2,
    "mar" to 3,
    "apr" to 4,
    "may" to 5,
    "jun" to 6,
    "jul" to 7,
    "aug" to 8,
    "sep" to 9,
    "oct" to 10,
    "nov" to 11,
    "dec" to 12,
)
private val PLAIN_HTTP_SUFFIXES = listOf(".ts.net", ".local", ".lan", ".localhost", ".internal")
private val STRICT_IPV4_OCTET = Regex("^(0|[1-9][0-9]{0,2})$")
private val IPV6_HEXTET_REGEX = Regex("^[0-9a-f]{1,4}$")
private val IPV6_ZONE_REGEX = Regex("^[0-9a-zA-Z._%-]+$")
