package dev.hermeskotlin.android.vscreen

import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.phone.PhoneToolException
import dev.hermeskotlin.core.vscreen.VScreenClient
import dev.hermeskotlin.core.vscreen.VScreenCodes
import dev.hermeskotlin.core.vscreen.VScreenController
import dev.hermeskotlin.core.vscreen.VScreenRunResult
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Handles cloud `phone_vscreen_run` tool calls bridged through [dev.hermeskotlin.core.phone.PhoneToolsBridge].
 *
 * Security & wire contract:
 * 1. Fail-closed: when `controller.config.value.armed` is false, returns a structured recoverable
 *    `PHONE_SCREEN_NOT_ARMED` JSON payload (never throwing [PhoneToolException] / fatal `BRIDGE_ERROR`).
 * 2. Executes through [VScreenController.runControlled] so the emergency kill-switch (`disarmAndStop`)
 *    immediately cancels in-flight cloud calls.
 * 3. Returns the exact JSON payload expected by `cloud/hermes-phone-twin/phone_twin/vscreen_tools.py`
 *    (`_run_bridge` -> `_extract_inline_image` -> `_format_result`), preserving recoverable UI outcomes
 *    (`ok = false, recoverable = true`) AND inline `screenshot_b64` / `screenshot_mime` while keeping
 *    serialized bridge payloads `<= 1_900_000` chars.
 */
class AndroidVScreenToolHandler(
    private val controller: VScreenController,
) {
    /**
     * Executes a bridged `phone_vscreen_run` invocation with [args] (`args`, `session`, `request_id`, `lang`).
     * Returns structured recoverable `PHONE_SCREEN_NOT_ARMED` JSON when disarmed; throws [PhoneToolException]
     * only on malformed arguments or non-recoverable transport errors.
     */
    suspend fun execute(args: JsonObject, session: String): JsonElement {
        val loaded = controller.awaitConfigLoaded()
        if (!loaded.armed) {
            return buildNotArmedJson()
        }

        val argv = parseArgv(args)
        val requestedSession = args.optionalString("session")
        val resolvedSession = VScreenClient.sanitizeSession(
            raw = requestedSession ?: session.takeIf { it.isNotBlank() },
            fallback = loaded.defaultSession,
        )
        val requestId = args.optionalString("request_id")?.take(64)
        val lang = args.optionalString("lang")?.lowercase()?.takeIf { it == "zh" || it == "en" }
        val fetchScreenshot = argv.firstOrNull()?.lowercase() !in NO_SCREENSHOT_COMMANDS

        val result = controller.runControlled(
            args = argv,
            session = resolvedSession,
            requestId = requestId,
            lang = lang,
            fetchScreenshot = fetchScreenshot,
            requireArmed = true,
        )

        if (result.transportError) {
            if (result.code == VScreenController.CODE_DISARMED) {
                return buildNotArmedJson()
            }
            if (result.code in CLOUD_FATAL_CODES) {
                return buildJsonObject {
                    put("ok", false)
                    put("code", result.code)
                    put("session", result.session)
                    put("error", result.rawOutput.ifBlank { result.code })
                }
            }
            val detail = result.rawOutput.ifBlank { "Screen control command failed (${result.code})." }
            throw PhoneToolException(detail)
        }

        return formatBridgeResult(result)
    }

    internal fun buildNotArmedJson(): JsonObject = buildJsonObject {
        put("ok", false)
        put("recoverable", true)
        put("code", CODE_PHONE_SCREEN_NOT_ARMED)
        put(
            "message",
            "Phone screen control is not armed. Open Hermes Twin -> Phone Control and unlock with biometrics first.",
        )
        put("next", "ask_user")
    }

    private fun parseArgv(args: JsonObject): List<String> {
        val rawArgs = args["args"] as? JsonArray
            ?: throw PhoneToolException("args must be a non-empty list of Agent-VScreen command arguments.")
        if (rawArgs.isEmpty() || rawArgs.size > MAX_ARGS) {
            throw PhoneToolException("args must contain between 1 and $MAX_ARGS items.")
        }
        val out = ArrayList<String>(rawArgs.size)
        for (item in rawArgs) {
            val primitive = item as? JsonPrimitive
            if (primitive == null || !primitive.isString) {
                throw PhoneToolException("Every item in args must be a string.")
            }
            val value = primitive.content
            if (value.length > MAX_ARG_CHARS) {
                throw PhoneToolException("Command argument exceeds maximum length ($MAX_ARG_CHARS).")
            }
            out.add(value)
        }
        if (out.first().isBlank()) {
            throw PhoneToolException("First command argument must not be blank.")
        }
        return out
    }

    /**
     * Shapes [result] to match `cloud/hermes-phone-twin/phone_twin/vscreen_tools.py` (`_run_bridge`):
     * copies all structured VScreen fields (`steps`, `screen`, `notes`, `done`, `meanwhile`, `ready`,
     * `remote`, `host`, `apps`, `events`, `keeps`, `handoff`, `outcome`, `text`, `next`) and attaches
     * inline `screenshot_b64` + `screenshot_mime` when within [MAX_BRIDGE_JSON_CHARS].
     * If serialized JSON exceeds [MAX_BRIDGE_JSON_CHARS], omits screenshot fields and adds a note
     * while preserving `screen` elements intact.
     */
    internal fun formatBridgeResult(result: VScreenRunResult): JsonObject {
        val full = buildBridgeJson(result, includeScreenshot = true, oversizedNote = null)
        val encoded = HermesJson.encodeToString(JsonObject.serializer(), full)
        if (encoded.length <= MAX_BRIDGE_JSON_CHARS) {
            return full
        }
        return buildBridgeJson(
            result = result,
            includeScreenshot = false,
            oversizedNote = "Screenshot omitted because bridged response exceeded $MAX_BRIDGE_JSON_CHARS chars.",
        )
    }

    private fun buildBridgeJson(
        result: VScreenRunResult,
        includeScreenshot: Boolean,
        oversizedNote: String?,
    ): JsonObject {
        val raw = result.rawPayload
        return buildJsonObject {
            put("ok", result.ok)
            put("recoverable", result.recoverable)
            put("exit", result.exitCode)
            put("code", result.code)
            put("session", result.session)
            if (result.next.isNotBlank()) put("next", result.next)
            result.outcome?.takeIf { it.isNotBlank() }?.let { put("outcome", it) }

            result.screen?.takeUnless { it is JsonNull }?.let { put("screen", it) }
            if (result.meanwhile.isNotEmpty()) {
                put("meanwhile", JsonArray(result.meanwhile.map(::JsonPrimitive)))
            }
            if (raw != null) {
                for (key in PASSTHROUGH_KEYS) {
                    if (key == "notes" && oversizedNote != null) continue
                    val value = raw[key]
                    if (value != null && value !is JsonNull) {
                        put(key, value)
                    }
                }
            }
            if (oversizedNote != null) {
                val existingNotes = (raw?.get("notes") as? JsonArray)?.toList().orEmpty()
                val noteObj = buildJsonObject {
                    put("code", "SCREENSHOT_OMITTED")
                    put("text", oversizedNote)
                }
                put("notes", JsonArray(existingNotes + noteObj))
                put("screenshot_omitted", true)
            }
            if (result.rawOutput.isNotBlank()) {
                put("text", result.rawOutput)
            }
            if (includeScreenshot && !result.screenshotBase64.isNullOrBlank()) {
                put("screenshot_b64", result.screenshotBase64)
                put("screenshot_mime", result.screenshotMime ?: "image/jpeg")
            }
        }
    }

    private fun JsonObject.optionalString(key: String): String? {
        val value = this[key] ?: return null
        if (value is JsonNull) return null
        val primitive = value as? JsonPrimitive
            ?: throw PhoneToolException("$key must be a string.")
        if (!primitive.isString) throw PhoneToolException("$key must be a string.")
        return primitive.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    }

    companion object {
        internal const val CODE_PHONE_SCREEN_NOT_ARMED = "PHONE_SCREEN_NOT_ARMED"
        private const val MAX_ARGS = 64
        private const val MAX_ARG_CHARS = 2_500
        internal const val MAX_BRIDGE_JSON_CHARS = 1_900_000
        private val NO_SCREENSHOT_COMMANDS = setOf("status", "apps", "events", "keep", "stop", "release", "done", "sound", "ask")

        /** Synced with all 15 fatal codes in [VScreenCodes.FATAL_CODES]. */
        internal val CLOUD_FATAL_CODES: Set<String> = VScreenCodes.FATAL_CODES

        /** Structured fields forwarded directly to `vscreen_tools.py`'s `_format_result`. */
        private val PASSTHROUGH_KEYS = listOf(
            "steps",
            "notes",
            "done",
            "ready",
            "remote",
            "host",
            "apps",
            "events",
            "keeps",
            "handoff",
            "message",
            "fallback_reason",
        )
    }
}
