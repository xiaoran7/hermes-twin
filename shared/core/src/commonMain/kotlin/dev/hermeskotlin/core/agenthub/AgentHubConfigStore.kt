package dev.hermeskotlin.core.agenthub

import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.storage.KeyValueStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import kotlin.concurrent.Volatile

/**
 * Persists [AgentHubConfig] (gateway URL, bearer token, optional Cloudflare Access service token,
 * and polling interval) inside Kyllene's Keystore-encrypted [KeyValueStore].
 */
class AgentHubConfigStore(
    private val store: KeyValueStore,
    private val scope: CoroutineScope? = null,
) {
    private val _config = MutableStateFlow(AgentHubConfig())
    val config: StateFlow<AgentHubConfig> = _config.asStateFlow()

    private val _isLoaded = MutableStateFlow(false)
    val isLoaded: StateFlow<Boolean> = _isLoaded.asStateFlow()

    private val ioMutex = Mutex()
    @Volatile
    private var locallyModified = false

    init {
        scope?.launch { load() }
    }

    /** Loads the persisted config from encrypted storage unless a newer local save already occurred. */
    suspend fun load(): AgentHubConfig = ioMutex.withLock {
        if (locallyModified) {
            _isLoaded.value = true
            return@withLock _config.value
        }
        val raw = store.get(STORAGE_KEY)
        val parsed = if (raw.isNullOrBlank()) {
            AgentHubConfig()
        } else {
            try {
                sanitizePersistedSession(HermesJson.decodeFromString(AgentHubConfig.serializer(), raw))
            } catch (_: SerializationException) {
                // Corrupted or incompatible stored JSON falls back to a clean unconfigured state
                // rather than crashing app startup; user can re-enter credentials in the config sheet.
                AgentHubConfig()
            } catch (_: IllegalArgumentException) {
                // Defensive fallback for truncated/invalid UTF payloads from legacy storage.
                AgentHubConfig()
            }
        }
        _config.value = parsed
        _isLoaded.value = true
        parsed
    }

    /**
     * Sanitizes and persists [next] synchronously under [ioMutex].
     *
     * Security invariant: when `baseUrl` origin changes, clears [AgentHubConfig.sessionCookie] and
     * [AgentHubConfig.accountEmail] unless explicitly replaced by a fresh login for the new server
     * ([replaceSessionForNewOrigin] = true or a brand-new session cookie value).
     */
    suspend fun save(
        next: AgentHubConfig,
        replaceSessionForNewOrigin: Boolean = false,
    ): AgentHubConfig = ioMutex.withLock {
        val clean = enforceOriginBoundary(
            previous = _config.value,
            candidate = next,
            replaceSessionForNewOrigin = replaceSessionForNewOrigin,
        )
        locallyModified = true
        _config.value = clean
        _isLoaded.value = true
        persistLocked(clean)
        clean
    }

    /** Applies [transform] immediately in memory and persists asynchronously on [scope]. */
    fun update(transform: (AgentHubConfig) -> AgentHubConfig): AgentHubConfig {
        locallyModified = true
        _isLoaded.value = true
        val next = _config.updateAndGet { prev ->
            enforceOriginBoundary(previous = prev, candidate = transform(prev))
        }
        scope?.launch {
            ioMutex.withLock {
                // Only write if no newer state superseded this snapshot while waiting for the lock.
                if (_config.value == next) {
                    persistLocked(next)
                }
            }
        }
        return next
    }

    /** Clears stored AgentHub credentials and resets to defaults. */
    suspend fun clear() = ioMutex.withLock {
        locallyModified = true
        _config.value = AgentHubConfig()
        _isLoaded.value = true
        store.remove(STORAGE_KEY)
    }

    private fun sanitizePersistedSession(raw: AgentHubConfig): AgentHubConfig {
        val clean = raw.sanitized()
        if (clean.sessionCookie.isBlank()) return clean
        val validCookie = sanitizeAgentHubSessionCookie(clean.sessionCookie)
        if (validCookie.isEmpty()) {
            return clean.copy(sessionCookie = "", accountEmail = "")
        }
        if (isHostPrefixedSessionCookie(validCookie) && !isHttpsAgentHubUrl(clean.baseUrl)) {
            return clean.copy(sessionCookie = "", accountEmail = "")
        }
        return if (validCookie != clean.sessionCookie) clean.copy(sessionCookie = validCookie) else clean
    }

    private fun enforceOriginBoundary(
        previous: AgentHubConfig,
        candidate: AgentHubConfig,
        replaceSessionForNewOrigin: Boolean = false,
    ): AgentHubConfig {
        val clean = sanitizePersistedSession(candidate)
        val prevOrigin = agentHubOriginKey(previous.baseUrl)
        val nextOrigin = agentHubOriginKey(clean.baseUrl)
        val originChanged = prevOrigin != null && nextOrigin != prevOrigin
        if (!originChanged) return clean

        if (clean.sessionCookie.isBlank()) {
            val staleEmailCarriedOver = clean.accountEmail.isNotBlank() &&
                !replaceSessionForNewOrigin &&
                clean.accountEmail.equals(previous.accountEmail, ignoreCase = true)
            return if (staleEmailCarriedOver) clean.copy(accountEmail = "") else clean
        }

        if (!replaceSessionForNewOrigin && clean.sessionCookie == previous.sessionCookie) {
            return clean.copy(sessionCookie = "", accountEmail = "")
        }
        return clean
    }

    private suspend fun persistLocked(value: AgentHubConfig) {
        if (
            !value.isConfigured &&
            !value.hasCloudflareAccess &&
            value.baseUrl.isBlank() &&
            value.sessionCookie.isBlank() &&
            value.bearerToken.isBlank()
        ) {
            store.remove(STORAGE_KEY)
        } else {
            store.put(STORAGE_KEY, HermesJson.encodeToString(AgentHubConfig.serializer(), value))
        }
    }

    companion object {
        const val STORAGE_KEY = "agenthub.config.v1"
    }
}
