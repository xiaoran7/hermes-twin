package dev.hermeskotlin.core.vscreen

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Execution backend for phone screen automation. */
@Serializable
enum class VScreenBackendMode {
    /** Built-in Shizuku SDK + VirtualDisplay / main-screen automation (no external app required). */
    NATIVE_SHIZUKU,
    /** External Agent-VScreen HTTP companion app (advanced fallback). */
    EXTERNAL_AGENT_VSCREEN,
}

/** Target display strategy when running in [VScreenBackendMode.NATIVE_SHIZUKU] mode. */
@Serializable
enum class ShizukuDisplayMode {
    /** Experimental background Android VirtualDisplay (visual-only on most OEMs; falls back to main screen). */
    VIRTUAL_DISPLAY,
    /** Operate directly on the device's main screen (display 0; recommended default across Android 11–16). */
    MAIN_SCREEN,
}

/**
 * Persistent connection configuration for built-in Shizuku or external Agent-VScreen.
 * Stored via [dev.hermeskotlin.core.storage.KeyValueStore] (Android: AES-GCM Keystore encrypted).
 *
 * [armed] is strictly session-only (`@Transient`) and NEVER survives process restart or reboot.
 */
@Serializable
data class VScreenConfig(
    /** Agent-VScreen base URL, e.g. `http://127.0.0.1:18765`; blank auto-scans local ports when enabled. */
    val endpointUrl: String = "",
    /** Bearer token issued by Agent-VScreen. */
    val token: String = "",
    /** Scan local loopback ports `18765..18774` via `/v2/ping` when [endpointUrl] is blank or unreachable locally. */
    val autoProbeLocalPorts: Boolean = true,
    /**
     * Explicit biometric arming switch. Strictly session-only (`@Transient`) and fail-closed:
     * cloud `phone_vscreen_run` calls are refused unless true. Flipped to true only after
     * hardware-backed [PhoneControlGuard] verification; cleared immediately on kill-switch or restart.
     */
    @Transient
    val armed: Boolean = false,
    /** Whether Agent-VScreen has `event_target = dev.tanner.hermestwin` configured for `--keep wake` broadcasts. */
    val eventTargetConfigured: Boolean = false,
    /** Default Agent-VScreen session identifier. */
    val defaultSession: String = DEFAULT_SESSION,
    /** Optional shared secret required on incoming `com.kilon.agentvscreen.action.EVENT` broadcasts. */
    val eventSecret: String = "",
    /** Active screen automation backend; defaults to built-in Shizuku SDK. */
    val backendMode: VScreenBackendMode = VScreenBackendMode.NATIVE_SHIZUKU,
    /** Display target mode when [backendMode] is [VScreenBackendMode.NATIVE_SHIZUKU]; defaults to Main Screen. */
    val displayMode: ShizukuDisplayMode = ShizukuDisplayMode.MAIN_SCREEN,
) {
    /** Trimmed [endpointUrl] without trailing slashes. */
    val normalizedEndpoint: String
        get() = endpointUrl.trim().trimEnd('/')

    companion object {
        const val DEFAULT_SESSION = "default"
        const val DEFAULT_LOCAL_ENDPOINT = "http://127.0.0.1:18765"
        const val EVENT_TARGET_PACKAGE = "dev.tanner.hermestwin"
    }
}

/**
 * Structured outcome of one Agent-VScreen `POST /v2/run` command.
 *
 * Recoverable UI outcomes (e.g. `NOT_FOUND`, `AMBIGUOUS`, `STALE_ELEMENT`, `STEP_MISSED`, `NO_CHANGE`,
 * `USER_TAKEOVER`, `APP_PARKED`, `BUSY`, `APP_WITH_USER`) always have [recoverable] = true,
 * [transportError] = false, and preserve any returned screenshot data so the agent can inspect and recover.
 */
@Serializable
data class VScreenRunResult(
    val ok: Boolean = false,
    val recoverable: Boolean = false,
    val exitCode: Int = 0,
    val code: String = "",
    val screen: JsonElement? = null,
    val meanwhile: List<String> = emptyList(),
    val next: String = "none",
    val screenshotBase64: String? = null,
    val screenshotPath: String? = null,
    val transportError: Boolean = false,
    val rawOutput: String = "",
    val session: String = VScreenConfig.DEFAULT_SESSION,
    val screenshotMime: String? = null,
    val outcome: String? = null,
    val rawPayload: JsonObject? = null,
    val resolvedOrigin: String? = null,
) {
    /** Structured screen object on `launch` / `act` / `look` responses (null when `screen` is a string on `status`). */
    val screenObject: JsonObject?
        get() = screen as? JsonObject
}

/** Parsed Agent-VScreen / Shizuku readiness snapshot from `status` (or `/v2/ping` fallback). */
@Serializable
data class VScreenStatus(
    val reachable: Boolean = false,
    val ready: Boolean = false,
    val endpointUrl: String = "",
    val appVersion: String? = null,
    val privilege: String? = null,
    val connection: String? = null,
    val connectionError: String? = null,
    val accessibilityConnected: Boolean = false,
    val displayId: Int? = null,
    val currentApp: String? = null,
    val userTakeover: Boolean = false,
    val userStopped: Boolean = false,
    val activeKeeps: Int = 0,
    val blockingReasons: List<String> = emptyList(),
    val resumeHint: String? = null,
    val error: String? = null,
    val checkedAtMillis: Long = 0L,
)

/** One `--keep wake` or handback broadcast event received from `com.kilon.agentvscreen.action.EVENT`. */
@Serializable
data class VScreenWakeEvent(
    val seq: Long = 0L,
    val session: String = VScreenConfig.DEFAULT_SESSION,
    val kind: String = "wake",
    val name: String = "",
    val summary: String = "",
    val payload: String? = null,
    val atMillis: Long = 0L,
    val receivedAtMillis: Long = 0L,
    val relayed: Boolean = false,
    val relayError: String? = null,
    val localId: Long = 0L,
) {
    /**
     * Builds the exact JSON object accepted by Cloud Hermes `/herald-push vscreen-event <json>`
     * (`cloud/hermes-phone-twin/phone_twin/vscreen_wake.py`).
     */
    fun toRelayJson(deviceId: String, key: String, notify: Boolean = false): JsonObject {
        val cleanText = summary.trim().ifEmpty { name.trim().ifEmpty { kind } }.take(MAX_RELAY_TEXT_CHARS)
        val cleanName = name.trim().take(MAX_RELAY_NAME_CHARS)
        val cleanPayload = payload?.takeIf { it.isNotBlank() }?.let { raw ->
            if (raw.length > MAX_RELAY_PAYLOAD_CHARS) raw.take(MAX_RELAY_PAYLOAD_CHARS) else raw
        }
        val eventTime = if (atMillis > 0L) atMillis else receivedAtMillis
        return buildJsonObject {
            put("device_id", deviceId)
            put("key", key)
            put("session", session.ifBlank { VScreenConfig.DEFAULT_SESSION })
            put("kind", kind.ifBlank { "wake" })
            if (cleanName.isNotBlank()) put("name", cleanName)
            put("seq", seq.coerceAtLeast(0L))
            put("text", cleanText)
            if (eventTime > 0L) put("at", eventTime)
            if (cleanPayload != null) put("json", cleanPayload)
            put("notify", notify)
        }
    }

    companion object {
        const val MAX_RELAY_PAYLOAD_CHARS = 48_000
        private const val MAX_RELAY_TEXT_CHARS = 2_000
        private const val MAX_RELAY_NAME_CHARS = 128
    }
}

/** Audit entry for a recent VScreen command run shown in the Phone Control timeline. */
@Serializable
data class VScreenRunRecord(
    val id: String,
    val args: List<String>,
    val session: String = VScreenConfig.DEFAULT_SESSION,
    val ok: Boolean,
    val recoverable: Boolean = false,
    val transportError: Boolean = false,
    val code: String = "",
    val summary: String = "",
    val atMillis: Long = 0L,
    val durationMs: Long = 0L,
)

/** Cryptographic ECDSA P-256 signature proof produced by per-use StrongBox/TEE biometric confirmation. */
@Serializable
data class BiometricProof(
    val action: String,
    val detail: String,
    val epochSec: Long,
    val signatureBase64: String,
    val publicKeyBase64: String? = null,
    val strongBoxBacked: Boolean = false,
)

/** Outcome of requesting biometric/device-credential authorization from [PhoneControlGuard]. */
sealed interface GuardResult {
    data class Approved(val proof: BiometricProof) : GuardResult
    data class Cancelled(val reason: String = "Authentication cancelled.") : GuardResult
    data class Unavailable(val reason: String) : GuardResult
    data class Error(val reason: String) : GuardResult
}

/**
 * Hardware-backed biometric/credential gate for arming background virtual display control
 * and signing high-risk confirmations.
 */
interface PhoneControlGuard {
    /** True when the platform has strong biometric or device credential authentication configured. */
    fun isAvailable(): Boolean

    /**
     * Prompts the user with per-use hardware-bound signing over `"<action>\n<detail>\n<epochSec>"`.
     * Returns [GuardResult.Approved] with a DER-encoded base64 signature proof only on success.
     */
    suspend fun authorize(action: String, detail: String, title: String? = null): GuardResult
}

/** Fail-closed default guard when no platform biometric implementation is attached. */
object UnavailablePhoneControlGuard : PhoneControlGuard {
    override fun isAvailable(): Boolean = false

    override suspend fun authorize(action: String, detail: String, title: String?): GuardResult =
        GuardResult.Unavailable("Biometric authentication is not available on this device.")
}

/** Classification tables matching Agent-VScreen `Codes.kt` and cloud `vscreen_tools.py`. */
object VScreenCodes {
    /** Recoverable UI outcomes that MUST stay non-fatal and preserve screenshots. */
    val RECOVERABLE_UI_CODES: Set<String> = setOf(
        "NOT_FOUND",
        "AMBIGUOUS",
        "STALE_ELEMENT",
        "STEP_MISSED",
        "NO_CHANGE",
        "USER_TAKEOVER",
        "APP_PARKED",
        "BUSY",
        "APP_WITH_USER",
        "TYPE_FAILED",
        "FOCUS_ELSEWHERE",
        "CONTROL_CHANGED",
        "REREAD_REQUIRED",
        "CONFIRM_PENDING",
        "CONFIRM_REQUIRED",
        "ASK_PENDING",
        "USER_DENIED",
        "USER_STOPPED",
        "ASK_DECLINED",
        "QUEUE_TIMEOUT",
        "CHECKPOINT",
        "UNPROVEN",
        "SCREEN_RESUMED",
        "APP_IN_USE",
        "APP_READ_ONLY",
        "USER_FEEDBACK",
        "NOT_AT_START",
        "NO_FRAME",
        "STALE_SCREEN",
        "LAUNCH_FAILED",
        "LAUNCH_NOT_ON_TOP",
        "INPUT_FAILED",
        "VIRTUAL_DISPLAY_INPUT_FAILED",
        "UNSUPPORTED_ACTION",
        "HANDOFF_UNSUPPORTED",
        "PHONE_SCREEN_NOT_ARMED",
        "NO_SHOT",
    )

    /** Fatal auth, scope, privilege, or server transport codes. */
    val FATAL_CODES: Set<String> = setOf(
        "UNAUTHORIZED",
        "AUTH_FAILED",
        "BAD_TOKEN",
        "BAD_SIGNATURE",
        "FORBIDDEN",
        "SCOPE_DENIED",
        "PEER_DENIED",
        "RATE_LIMITED",
        "SIGNATURE_REQUIRED",
        "NOT_ALLOWED",
        "SERVER_BUSY",
        "NOT_READY",
        "NOT_CONNECTED",
        "CONNECTION_LOST",
        "DISABLED",
    )

    fun isRecoverable(code: String): Boolean = code.trim().uppercase() in RECOVERABLE_UI_CODES

    fun isFatal(code: String): Boolean = code.trim().uppercase() in FATAL_CODES
}
