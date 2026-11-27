package dev.hermeskotlin.core.vscreen

import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.storage.KeyValueStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Reactive persistence for [VScreenConfig] backed by [KeyValueStore] (encrypted at rest on Android).
 * Concurrent loads and updates are serialized through [lock]. Every [update] always calls
 * [ensureLoadedLocked] first so a cold-start update can never wipe persisted credentials with defaults,
 * and [VScreenConfig.armed] is strictly session-only (always forced `false` on load).
 */
class VScreenConfigStore(
    private val store: KeyValueStore,
    private val scope: CoroutineScope,
) {
    private val _config = MutableStateFlow(VScreenConfig())
    val config: StateFlow<VScreenConfig> = _config.asStateFlow()

    private val _loaded = MutableStateFlow(false)
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

    private val lock = Mutex()

    init {
        scope.launch {
            try {
                load()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Storage read errors keep fail-closed defaults (armed = false) and still mark loaded.
                _loaded.value = true
            }
        }
    }

    /** Loads the persisted config once under [lock], always forcing session-only `armed = false`. */
    suspend fun load(): VScreenConfig = lock.withLock {
        ensureLoadedLocked()
    }

    /** Immediately flips in-memory `armed = false` without waiting for encrypted disk I/O. */
    fun disarmImmediate(): VScreenConfig {
        var next = _config.value.copy(armed = false)
        _config.update {
            next = it.copy(armed = false)
            next
        }
        return next
    }

    /** Atomically loads persisted state first, then transforms and persists [VScreenConfig]. */
    suspend fun update(transform: (VScreenConfig) -> VScreenConfig): VScreenConfig = lock.withLock {
        val current = ensureLoadedLocked()
        val next = transform(current)
        _config.value = next
        store.put(KEY, HermesJson.encodeToString(VScreenConfig.serializer(), next))
        next
    }

    /** Non-suspending helper for UI fire-and-forget updates. */
    fun updateAsync(transform: (VScreenConfig) -> VScreenConfig) {
        scope.launch { update(transform) }
    }

    /** Must only be called while holding [lock]. */
    private suspend fun ensureLoadedLocked(): VScreenConfig {
        if (_loaded.value) return _config.value
        val decoded = try {
            store.get(KEY)?.let { raw ->
                runCatching { HermesJson.decodeFromString(VScreenConfig.serializer(), raw) }.getOrNull()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        _config.value = (decoded ?: _config.value).copy(armed = false)
        _loaded.value = true
        return _config.value
    }

    companion object {
        const val KEY = "vscreen.config.v1"
    }
}
