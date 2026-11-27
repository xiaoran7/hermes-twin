package dev.hermeskotlin.android.vscreen

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log
import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.vscreen.VScreenBackendMode
import dev.hermeskotlin.core.vscreen.VScreenConfig
import dev.hermeskotlin.core.vscreen.VScreenController
import dev.hermeskotlin.core.vscreen.VScreenWakeEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import org.koin.core.context.GlobalContext
import java.security.MessageDigest

/**
 * Receives targeted wake/handback broadcasts (`com.kilon.agentvscreen.action.EVENT`) sent by
 * Agent-VScreen when `event_target = dev.tanner.hermestwin` is configured.
 *
 * Security & ANR guarantees:
 * 1. On API 34+, verifies [sentFromPackage] against trusted Agent-VScreen packages (or self-package).
 * 2. Enforces payload size cap (`<= 48_000` chars), strict `session`/`kind` validation, rate limiting
 *    (token bucket + strict `seq == 0` min-interval), and optional [VScreenConfig.eventSecret] matching.
 * 3. Never holds [goAsync] across cloud network calls: records the event locally within a `< 3s` budget,
 *    calls `pending.finish()` immediately, and fires cloud wake relay asynchronously on app [CoroutineScope].
 * 4. Never auto-flips `eventTargetConfigured = true` from an unverified broadcast.
 */
class VScreenEventReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_EVENT) return

        val senderVerifiedByPackage = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val caller = sentFromPackage
            if (!isTrustedSenderPackage(caller, context.packageName)) {
                Log.w(TAG, "Rejecting VScreen broadcast from untrusted package: ${caller ?: "<unknown>"}")
                return
            }
            true
        } else {
            false
        }

        val event = parseWakeEventIntent(intent) ?: return
        if (!allowBroadcast(event.seq)) {
            Log.w(TAG, "Rate-limited VScreen wake broadcast seq=${event.seq} session=${event.session}")
            return
        }

        val providedSecret = extractIntentSecret(intent)
        val koin = GlobalContext.getOrNull()
        val controller = koin?.getOrNull<VScreenController>()
        val scope = koin?.getOrNull<CoroutineScope>()
        if (controller == null || scope == null) {
            Log.w(TAG, "Ignoring VScreen event seq=${event.seq}: Koin/VScreenController not ready")
            return
        }

        val pending = goAsync()
        scope.launch {
            var eventToRelay: VScreenWakeEvent? = null
            try {
                withTimeoutOrNull(LOCAL_RECORD_BUDGET_MS) {
                    val cfg = controller.awaitConfigLoaded()
                    if (cfg.backendMode != VScreenBackendMode.EXTERNAL_AGENT_VSCREEN || !cfg.eventTargetConfigured) {
                        Log.w(TAG, "Ignoring VScreen broadcast: external Agent-VScreen event target not active")
                        return@withTimeoutOrNull
                    }
                    val expectedSecret = cfg.eventSecret.trim()
                    val secretVerified = if (expectedSecret.isNotEmpty()) {
                        if (!constantTimeEquals(expectedSecret, providedSecret)) {
                            Log.w(TAG, "Rejecting VScreen broadcast: eventSecret mismatch")
                            return@withTimeoutOrNull
                        }
                        true
                    } else {
                        false
                    }
                    val verified = if (expectedSecret.isNotEmpty()) {
                        secretVerified && (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || senderVerifiedByPackage)
                    } else {
                        senderVerifiedByPackage
                    }
                    if (!verified) {
                        Log.w(TAG, "Rejecting unverified VScreen broadcast seq=${event.seq} (API < 34 requires eventSecret)")
                        return@withTimeoutOrNull
                    }
                    val local = controller.recordWakeEventLocal(event, verified = true)
                    if (!local.deduplicated) {
                        eventToRelay = local.event
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Failed handling local VScreen wake event seq=${event.seq}", e)
            } finally {
                pending.finish()
            }
            eventToRelay?.let { controller.relayWakeEventAsync(it) }
        }
    }

    companion object {
        const val ACTION_EVENT = "com.kilon.agentvscreen.action.EVENT"
        const val EXTRA_SEQ = "seq"
        const val EXTRA_SESSION = "session"
        const val EXTRA_KIND = "kind"
        const val EXTRA_NAME = "name"
        const val EXTRA_SUMMARY = "summary"
        const val EXTRA_TEXT = "text"
        const val EXTRA_PAYLOAD = "payload"
        const val EXTRA_JSON = "json"
        const val EXTRA_AT = "at"
        const val EXTRA_SECRET = "secret"
        const val EXTRA_TOKEN = "token"
        const val MAX_PAYLOAD_CHARS = 48_000
        private const val MAX_TEXT_CHARS = 2_000
        private const val MAX_NAME_CHARS = 128
        private const val LOCAL_RECORD_BUDGET_MS = 2_500L
        private const val BURST_CAPACITY = 10
        private const val REFILL_MS_PER_TOKEN = 500L
        private const val SEQ_ZERO_MIN_INTERVAL_MS = 2_000L
        private const val TAG = "VScreenEventReceiver"

        private val TRUSTED_SENDER_PACKAGES = setOf("com.kilon.agentvscreen")
        private val SESSION_REGEX = Regex("^[A-Za-z0-9_.:-]{1,64}$")
        private val KIND_REGEX = Regex("^[A-Za-z0-9_.-]{1,32}$")

        private val rateLock = Any()
        private var tokens: Double = BURST_CAPACITY.toDouble()
        private var lastRefillMs: Long = Long.MIN_VALUE
        private var lastSeqZeroMs: Long = Long.MIN_VALUE

        internal fun isTrustedSenderPackage(caller: String?, selfPackage: String): Boolean =
            caller != null && (caller in TRUSTED_SENDER_PACKAGES || caller == selfPackage)

        internal fun allowBroadcast(seq: Long, nowElapsedMs: Long = SystemClock.elapsedRealtime()): Boolean =
            synchronized(rateLock) {
                if (lastRefillMs == Long.MIN_VALUE || nowElapsedMs < lastRefillMs) {
                    tokens = BURST_CAPACITY.toDouble()
                    lastRefillMs = nowElapsedMs
                } else {
                    val elapsed = nowElapsedMs - lastRefillMs
                    if (elapsed > 0L) {
                        tokens = (tokens + elapsed.toDouble() / REFILL_MS_PER_TOKEN)
                            .coerceAtMost(BURST_CAPACITY.toDouble())
                        lastRefillMs = nowElapsedMs
                    }
                }
                if (seq == 0L && lastSeqZeroMs != Long.MIN_VALUE && (nowElapsedMs - lastSeqZeroMs) in 0L until SEQ_ZERO_MIN_INTERVAL_MS) {
                    return@synchronized false
                }
                if (tokens < 1.0) {
                    return@synchronized false
                }
                tokens -= 1.0
                if (seq == 0L) {
                    lastSeqZeroMs = nowElapsedMs
                }
                true
            }

        internal fun extractIntentSecret(intent: Intent): String? =
            intent.getStringExtra(EXTRA_SECRET)?.trim()?.takeIf { it.isNotEmpty() }
                ?: intent.getStringExtra(EXTRA_TOKEN)?.trim()?.takeIf { it.isNotEmpty() }

        internal fun constantTimeEquals(expected: String, provided: String?): Boolean {
            if (provided.isNullOrEmpty()) return false
            return MessageDigest.isEqual(
                expected.toByteArray(Charsets.UTF_8),
                provided.toByteArray(Charsets.UTF_8),
            )
        }

        /**
         * Parses Agent-VScreen `EventHub` broadcast extras (`seq`, `session`, `kind`, `name`, `text`,
         * `json`) and alias extras (`summary`, `payload`) into a validated [VScreenWakeEvent].
         *
         * Precedence aligns with `cloud/hermes-phone-twin/phone_twin/vscreen_wake.py`:
         * structured JSON fields win over top-level extras when present.
         */
        internal fun parseWakeEventIntent(
            intent: Intent,
            receivedAtMillis: Long = System.currentTimeMillis(),
        ): VScreenWakeEvent? {
            val payloadExtra = intent.getStringExtra(EXTRA_PAYLOAD)?.takeIf { it.isNotBlank() }
            val jsonExtra = intent.getStringExtra(EXTRA_JSON)?.takeIf { it.isNotBlank() }
            if ((payloadExtra?.length ?: 0) > MAX_PAYLOAD_CHARS || (jsonExtra?.length ?: 0) > MAX_PAYLOAD_CHARS) {
                return null
            }
            val rawPayload = jsonExtra ?: payloadExtra
            val parsedRoot = rawPayload?.let {
                runCatching { HermesJson.parseToJsonElement(it) as? JsonObject }.getOrNull()
            }
            val srcObj = (parsedRoot?.get("event") as? JsonObject) ?: parsedRoot

            val extraSummary = intent.getStringExtra(EXTRA_SUMMARY)?.trim()?.takeIf { it.isNotEmpty() }
            val extraText = intent.getStringExtra(EXTRA_TEXT)?.trim()?.takeIf { it.isNotEmpty() }
            val extraName = intent.getStringExtra(EXTRA_NAME)?.trim()?.takeIf { it.isNotEmpty() }
            if ((extraSummary?.length ?: 0) > MAX_PAYLOAD_CHARS ||
                (extraText?.length ?: 0) > MAX_PAYLOAD_CHARS ||
                (extraName?.length ?: 0) > MAX_PAYLOAD_CHARS
            ) {
                return null
            }

            val seq = srcObj?.long(EXTRA_SEQ)
                ?: parsedRoot?.long(EXTRA_SEQ)
                ?: readLongExtra(intent, EXTRA_SEQ)
                ?: 0L
            if (seq < 0L) return null

            val session = srcObj?.string(EXTRA_SESSION)?.trim()?.takeIf { it.isNotEmpty() }
                ?: parsedRoot?.string(EXTRA_SESSION)?.trim()?.takeIf { it.isNotEmpty() }
                ?: intent.getStringExtra(EXTRA_SESSION)?.trim()?.takeIf { it.isNotEmpty() }
                ?: VScreenConfig.DEFAULT_SESSION
            if (!SESSION_REGEX.matches(session)) return null

            val kind = srcObj?.string(EXTRA_KIND)?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                ?: parsedRoot?.string(EXTRA_KIND)?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                ?: intent.getStringExtra(EXTRA_KIND)?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                ?: "wake"
            if (!KIND_REGEX.matches(kind)) return null

            val name = (
                srcObj?.string(EXTRA_NAME)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: parsedRoot?.string(EXTRA_NAME)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: extraName
                    ?: ""
                ).take(MAX_NAME_CHARS)

            val summary = (
                srcObj?.string(EXTRA_TEXT)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: srcObj?.string(EXTRA_SUMMARY)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: parsedRoot?.string(EXTRA_TEXT)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: parsedRoot?.string(EXTRA_SUMMARY)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: extraText
                    ?: extraSummary
                    ?: name
                ).take(MAX_TEXT_CHARS)

            val atMillis = srcObj?.long(EXTRA_AT)
                ?: parsedRoot?.long(EXTRA_AT)
                ?: readLongExtra(intent, EXTRA_AT)
                ?: receivedAtMillis

            if (summary.isBlank() && name.isBlank() && rawPayload.isNullOrBlank()) return null

            return VScreenWakeEvent(
                seq = seq,
                session = session,
                kind = kind,
                name = name,
                summary = summary,
                payload = rawPayload,
                atMillis = atMillis,
                receivedAtMillis = receivedAtMillis,
            )
        }

        private fun readLongExtra(intent: Intent, key: String): Long? {
            val extras = intent.extras ?: return null
            if (!extras.containsKey(key)) return null
            @Suppress("DEPRECATION")
            return when (val raw = extras.get(key)) {
                is Long -> raw
                is Int -> raw.toLong()
                is Number -> raw.toLong()
                is String -> raw.trim().toLongOrNull()
                else -> null
            }
        }

        private fun JsonObject.string(key: String): String? =
            (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

        private fun JsonObject.long(key: String): Long? =
            (this[key] as? JsonPrimitive)?.longOrNull
    }
}
