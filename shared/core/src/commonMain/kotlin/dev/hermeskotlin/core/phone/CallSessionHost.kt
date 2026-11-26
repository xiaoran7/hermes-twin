package dev.hermeskotlin.core.phone

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.profiles.ProfileStore
import dev.hermeskotlin.core.sessions.SessionsApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.concurrent.atomics.updateAndFetch

/** The chat for a picked-up phone call: [Ready] with what the call runs in, or [Failed] with why not. */
sealed interface CallChat {
    data class Ready(val session: ChatSession, val gateway: GatewayUrl, val profile: String?) : CallChat
    data class Failed(val message: String) : CallChat
}

/**
 * Holds a side [ChatSession] for a picked-up call-for-an-answer (`PhoneCallActivity`), keeping the gateway
 * connection alive and suppressing duplicate notifications for that chat while the call is on.
 */
@OptIn(ExperimentalAtomicApi::class)
class CallSessionHost(
    private val gateways: GatewayRepository,
    private val auth: AuthApi,
    private val profiles: ProfileStore,
    private val connection: GatewayConnection,
    private val sessions: SessionsApi,
    private val host: ChatHost,
    appScope: CoroutineScope,
) {
    private val scope = CoroutineScope(appScope.coroutineContext + SupervisorJob(appScope.coroutineContext[Job]))
    private val calls = AtomicInt(0)
    private val lock = Mutex()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    val onCall: Boolean get() = calls.load() > 0

    private val _session = MutableStateFlow<ChatSession?>(null)
    val session: StateFlow<ChatSession?> = _session.asStateFlow()

    private var sessionGateway: GatewayUrl? = null
    private var sessionProfile: String? = null
    private var sessionScope: CoroutineScope? = null
    private var heldChat: String? = null
    private var releaseLater: Job? = null

    fun callStarted() {
        calls.incrementAndFetch()
        refreshBusy()
        scope.launch { lock.withLock { releaseLater?.cancel() } }
    }

    fun callChat(storedId: String) {
        scope.launch { lock.withLock { if (heldChat != storedId) holdChat(storedId) } }
    }

    fun callEnded() {
        val left = calls.updateAndFetch { (it - 1).coerceAtLeast(0) }
        refreshBusy()
        if (left == 0) scope.launch { lock.withLock { releaseHeldChatLater() } }
    }

    suspend fun chatForCall(chatId: String?): CallChat {
        val saved = gateways.current()
        if (saved == null || !auth.hasStoredSession(saved.gatewayUrl) || connection.state.value is ConnectionState.SessionExpired) {
            return CallChat.Failed("Sign in to your gateway in Hermes Twin first.")
        }
        val gateway = saved.gatewayUrl
        val profile = profiles.get(gateway)
        connection.start(gateway)
        if (withTimeoutOrNull(CONNECT_MS) { connection.state.first { it is ConnectionState.Connected } } == null) {
            connection.retry()
            return CallChat.Failed("Hermes Twin can't reach your gateway right now.")
        }
        val session = lock.withLock {
            if (calls.load() > 1) return CallChat.Failed("Another call is already on.")
            sessionFor(gateway, profile, chatId)
        }
        withTimeoutOrNull(CONNECT_MS) { session.state.first { it.historyLoaded } }
        return CallChat.Ready(session, gateway, profile)
    }

    fun close() {
        _session.value?.let { closeSession(it) }
        heldChat?.let(host::releaseSideChat)
        scope.cancel()
    }

    private fun refreshBusy() {
        _busy.value = calls.load() > 0
    }

    private fun holdChat(storedId: String) {
        heldChat?.let(host::releaseSideChat)
        heldChat = storedId
        host.holdSideChat(storedId)
    }

    private fun releaseHeldChatLater() {
        releaseLater?.cancel()
        val id = heldChat ?: return
        releaseLater = scope.launch {
            delay(RELEASE_AFTER_MS)
            lock.withLock {
                if (calls.load() == 0 && heldChat == id) {
                    host.releaseSideChat(id)
                    heldChat = null
                }
            }
        }
    }

    private fun sessionFor(gateway: GatewayUrl, profile: String?, chatId: String?): ChatSession {
        val current = _session.value
        if (current != null && chatId != null && sessionGateway == gateway && sessionProfile == profile &&
            current.state.value.storedSessionId == chatId
        ) {
            return current
        }
        current?.let { closeSession(it) }
        val childScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
        sessionScope = childScope
        sessionGateway = gateway
        sessionProfile = profile
        return ChatSession(gateway, chatId, null, connection, sessions, childScope, profile, startInstruction = host.startInstruction).also {
            it.start()
            _session.value = it
        }
    }

    private fun closeSession(session: ChatSession) {
        session.stop()
        sessionScope?.cancel()
        sessionScope = null
        _session.update { if (it === session) null else it }
    }

    private companion object {
        const val CONNECT_MS = 10_000L
        const val RELEASE_AFTER_MS = 30_000L
    }
}
