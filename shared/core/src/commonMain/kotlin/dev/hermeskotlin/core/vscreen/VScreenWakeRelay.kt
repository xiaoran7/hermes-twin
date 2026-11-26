package dev.hermeskotlin.core.vscreen

import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.push.PushApi
import dev.hermeskotlin.core.rpc.JsonRpcClient
import dev.hermeskotlin.core.rpc.RpcException
import dev.hermeskotlin.core.storage.KeyValueStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/** Structured outcome of relaying one [VScreenWakeEvent] to Cloud Hermes. */
data class VScreenRelayResult(
    val ok: Boolean,
    val error: String? = null,
)

/**
 * Relays Agent-VScreen `--keep wake` events to Cloud Hermes via `/herald-push vscreen-event <json>`
 * using the paired phone-tools identity stored in [KeyValueStore] and the authenticated gateway socket.
 *
 * Matches `cloud/hermes-phone-twin/phone_twin/vscreen_wake.py` and `PushApi`'s session-authority
 * hidden command chat convention without requiring changes to `PushApi.kt`.
 */
class VScreenWakeRelay(
    private val connection: GatewayConnection,
    private val gateways: GatewayRepository,
    private val store: KeyValueStore,
    private val identityProvider: (suspend () -> Pair<String, String>?)? = null,
) {
    @Serializable
    private data class PhoneIdentity(val id: String, val key: String)

    private val chatLock = Mutex()
    private var openChat: Pair<JsonRpcClient, String>? = null

    /**
     * Forwards [event] to Cloud Hermes. Returns true only when the plugin acknowledges `{"ok": true}`.
     * Defaults `notify = false` for self-relayed wake events unless explicitly requested.
     */
    suspend fun relay(event: VScreenWakeEvent, notify: Boolean = false): Boolean =
        relayWithResult(event, notify = notify).ok

    /**
     * Forwards [event] to Cloud Hermes and surfaces any gateway `reply["error"]` cleanly.
     */
    suspend fun relayWithResult(event: VScreenWakeEvent, notify: Boolean = false): VScreenRelayResult {
        val rpc = awaitConnectedClient()
            ?: return VScreenRelayResult(ok = false, error = "Gateway connection is not available.")
        val identity = identityProvider?.invoke()?.let { PhoneIdentity(it.first, it.second) }
            ?: loadPhoneIdentity()
            ?: return VScreenRelayResult(ok = false, error = "Phone identity is not paired.")
        val boundedEvent = event.payload?.let { raw ->
            if (raw.length > MAX_RELAY_PAYLOAD_CHARS) event.copy(payload = raw.take(MAX_RELAY_PAYLOAD_CHARS)) else event
        } ?: event
        val body = boundedEvent.toRelayJson(deviceId = identity.id, key = identity.key, notify = notify)
        val arg = "vscreen-event " + HermesJson.encodeToString(JsonObject.serializer(), body)
        val output = try {
            dispatchCommand(rpc, arg)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return VScreenRelayResult(ok = false, error = e.message ?: e::class.simpleName ?: "Relay dispatch failed.")
        } ?: return VScreenRelayResult(ok = false, error = "Gateway plugin did not accept vscreen-event.")

        val reply = runCatching { HermesJson.parseToJsonElement(output) as? JsonObject }.getOrNull()
            ?: return VScreenRelayResult(ok = false, error = "Gateway returned invalid JSON reply.")
        val ok = (reply["ok"] as? JsonPrimitive)?.booleanOrNull == true
        if (ok) return VScreenRelayResult(ok = true)
        val err = (reply["error"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: "Gateway rejected wake event."
        return VScreenRelayResult(ok = false, error = err)
    }

    private suspend fun loadPhoneIdentity(): PhoneIdentity? {
        val raw = store.get(KEY_PHONE_IDENTITY) ?: return null
        return runCatching { HermesJson.decodeFromString(PhoneIdentity.serializer(), raw) }
            .getOrNull()
            ?.takeIf { it.id.isNotBlank() && it.key.isNotBlank() }
    }

    private suspend fun awaitConnectedClient(): JsonRpcClient? {
        when (val current = connection.state.value) {
            is ConnectionState.Connected -> return current.client
            is ConnectionState.SessionExpired, is ConnectionState.Failed -> return null
            is ConnectionState.Reconnecting -> connection.retry()
            is ConnectionState.Idle -> {
                val gateway = gateways.current()?.gatewayUrl ?: return null
                connection.start(gateway)
            }
            is ConnectionState.Connecting -> Unit
        }
        val state = withTimeoutOrNull(CONNECT_TIMEOUT_MS) {
            connection.state.first {
                it is ConnectionState.Connected ||
                    it is ConnectionState.SessionExpired ||
                    it is ConnectionState.Failed
            }
        }
        return (state as? ConnectionState.Connected)?.client
    }

    private suspend fun dispatchCommand(rpc: JsonRpcClient, arg: String): String? {
        val authority = rpc.sessionAuthority
        val reply = try {
            if (authority) dispatchInChat(rpc, arg) else dispatch(rpc, arg, chat = null)
        } catch (e: RpcException) {
            if (e.code == NOT_A_COMMAND || (authority && (e.reason ?: e.message) == UNSUPPORTED_COMMAND)) {
                return null
            }
            throw e
        }
        val obj = reply as? JsonObject ?: return null
        val type = (obj["type"] as? JsonPrimitive)?.contentOrNull
        if (type != "plugin" && !(authority && type == "exec")) return null
        return (obj["output"] as? JsonPrimitive)?.contentOrNull
    }

    private suspend fun dispatch(rpc: JsonRpcClient, arg: String, chat: String?): JsonElement = rpc.request(
        "command.dispatch",
        buildJsonObject {
            if (chat != null) put("session_id", chat)
            put("name", PushApi.PLUGIN_COMMAND)
            put("arg", arg)
        },
        timeoutMs = DISPATCH_TIMEOUT_MS,
    )

    private suspend fun dispatchInChat(rpc: JsonRpcClient, arg: String): JsonElement {
        val chat = commandChat(rpc)
        return try {
            dispatch(rpc, arg, chat)
        } catch (e: RpcException) {
            if ((e.reason ?: e.message) != NOT_FOUND) throw e
            dispatch(rpc, arg, commandChat(rpc, gone = chat))
        }
    }

    private suspend fun commandChat(rpc: JsonRpcClient, gone: String? = null): String = chatLock.withLock {
        openChat?.takeIf { it.first === rpc && it.second != gone }?.second ?: run {
            val opened = rpc.request(
                "session.create",
                buildJsonObject {
                    put("title", PushApi.COMMAND_CHAT_TITLE)
                    put("hidden", true)
                },
                timeoutMs = DISPATCH_TIMEOUT_MS,
            ) as? JsonObject
            val id = (opened?.get("session_id") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
                ?: throw RpcException(0, "Gateway did not open command chat for vscreen-event relay.")
            openChat = rpc to id
            id
        }
    }

    companion object {
        /** Same key used by [dev.hermeskotlin.core.phone.PhoneToolsBridge] for paired device credentials. */
        const val KEY_PHONE_IDENTITY = "phone.identity"
        const val MAX_RELAY_PAYLOAD_CHARS = VScreenWakeEvent.MAX_RELAY_PAYLOAD_CHARS
        private const val CONNECT_TIMEOUT_MS = 12_000L
        private const val DISPATCH_TIMEOUT_MS = 12_000L
        private const val NOT_A_COMMAND = 4018
        private const val NOT_FOUND = "not_found"
        private const val UNSUPPORTED_COMMAND = "unsupported_command"
    }
}
