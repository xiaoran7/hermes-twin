package dev.hermeskotlin.android.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.DeadObjectException
import android.os.IBinder
import android.os.RemoteException
import android.os.TransactionTooLargeException
import android.util.Log
import dev.hermeskotlin.android.BuildConfig
import dev.hermeskotlin.core.vscreen.NativeShizukuState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream

/** Parsed result of one `IShizukuShellService.exec(...)` invocation. */
data class ShizukuExecOutput(
    val exitCode: Int,
    val stdout: String = "",
    val stderr: String = "",
    val timedOut: Boolean = false,
    val binderError: String? = null,
) {
    val ok: Boolean
        get() = binderError == null && !timedOut && exitCode == 0
}

/** Decoded result of `IShizukuShellService.dumpUiXml(...)`. */
data class ShizukuUiDumpOutput(
    val xml: String = "",
    val error: String? = null,
) {
    val ok: Boolean get() = error == null && xml.isNotEmpty()
}

/**
 * Manages the Shizuku SDK binder lifecycle, runtime permission requests, and bounded binding
 * to [ShizukuShellUserService] with race-safe connection/death-recipient guards and
 * idempotency-aware retry handling.
 */
class ShizukuManager(
    private val context: Context,
) {
    private val _state = MutableStateFlow(NativeShizukuState())
    val state: StateFlow<NativeShizukuState> = _state.asStateFlow()

    private val bindMutex = Mutex()
    private val serviceLock = Any()

    @Volatile
    private var boundService: IShizukuShellService? = null

    @Volatile
    private var activeBinder: IBinder? = null

    @Volatile
    private var activeDeathRecipient: IBinder.DeathRecipient? = null

    @Volatile
    private var activeConnection: ServiceConnection? = null

    @Volatile
    private var pendingBind: CompletableDeferred<IShizukuShellService?>? = null

    @Volatile
    private var pendingConnection: ServiceConnection? = null

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(context.packageName, ShizukuShellUserService::class.java.name),
        )
            .tag(SERVICE_TAG)
            .daemon(false)
            .processNameSuffix(PROCESS_SUFFIX)
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshState()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        clearBoundService("Shizuku binder disconnected.")
        refreshState()
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == PERMISSION_REQUEST_CODE) {
            val granted = grantResult == PackageManager.PERMISSION_GRANTED
            refreshState()
            if (!granted) {
                _state.update { it.copy(lastError = "Shizuku permission was denied.") }
            }
        }
    }

    init {
        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
        }.onFailure { e ->
            safeLogWarn("Shizuku listeners could not be registered in this environment", e)
        }
        refreshState()
    }

    /** Re-reads Shizuku manager availability, binder liveness, UID/version, and permission status. */
    fun refreshState(): NativeShizukuState {
        val installed = isShizukuInstalled()
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!binderAlive) {
            clearBoundService(null)
            val next = _state.value.copy(
                available = installed,
                binderAlive = false,
                permissionGranted = false,
                serviceBound = false,
                shizukuVersion = 0,
                shizukuUid = -1,
                lastError = if (installed) {
                    "Shizuku service is not running. Start Shizuku via Wireless debugging or ADB."
                } else {
                    "Shizuku is not installed or not running."
                },
            )
            _state.value = next
            return next
        }

        val version = runCatching { Shizuku.getVersion() }.getOrDefault(0)
        val uid = runCatching { Shizuku.getUid() }.getOrDefault(-1)
        val preV11 = runCatching { Shizuku.isPreV11() }.getOrDefault(false)
        val granted = !preV11 && runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        val serviceAlive = synchronized(serviceLock) {
            boundService?.asBinder()?.isBinderAlive == true
        }
        val err = when {
            preV11 -> "Shizuku version is too old (v11+ required)."
            !granted -> "Shizuku permission has not been granted yet."
            else -> null
        }

        val next = _state.value.copy(
            available = true,
            binderAlive = true,
            permissionGranted = granted,
            serviceBound = serviceAlive,
            shizukuVersion = version,
            shizukuUid = uid,
            lastError = err,
        )
        _state.value = next
        return next
    }

    /** Updates the currently managed VirtualDisplay ID shown in live state. */
    fun setVirtualDisplayId(displayId: Int?) {
        _state.update { it.copy(virtualDisplayId = displayId) }
    }

    /** Requests Shizuku runtime permission; returns true when already granted or request was dispatched. */
    fun requestPermission(): Boolean {
        val current = refreshState()
        if (!current.binderAlive) return false
        if (current.permissionGranted) return true
        val preV11 = runCatching { Shizuku.isPreV11() }.getOrDefault(false)
        if (preV11) {
            _state.update { it.copy(lastError = "Shizuku version is too old (v11+ required).") }
            return false
        }
        return runCatching {
            Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
            true
        }.onFailure { e ->
            safeLogWarn("Shizuku.requestPermission failed", e)
            _state.update { it.copy(lastError = "Failed to request Shizuku permission: ${e.message ?: e::class.simpleName}") }
        }.getOrDefault(false)
    }

    /** Returns an active [IShizukuShellService] binder, binding on demand with an 8s timeout. */
    suspend fun getService(): IShizukuShellService? {
        synchronized(serviceLock) {
            boundService?.takeIf { it.asBinder().isBinderAlive }?.let { return it }
        }
        return bindMutex.withLock {
            synchronized(serviceLock) {
                boundService?.takeIf { it.asBinder().isBinderAlive }?.let { return@withLock it }
            }
            val st = refreshState()
            if (!st.binderAlive || !st.permissionGranted) {
                return@withLock null
            }

            val deferred = CompletableDeferred<IShizukuShellService?>()
            val connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    val iface = service?.let { IShizukuShellService.Stub.asInterface(it) }
                    val alive = iface != null && service.isBinderAlive
                    val recipient = if (alive) {
                        IBinder.DeathRecipient {
                            clearBoundServiceIfMatches(
                                expectedBinder = service,
                                expectedConnection = this,
                                error = "Shizuku UserService binder died.",
                            )
                        }
                    } else {
                        null
                    }

                    var staleCallback = false
                    var accepted = false
                    var oldBinder: IBinder? = null
                    var oldDeath: IBinder.DeathRecipient? = null

                    synchronized(serviceLock) {
                        if (pendingBind !== deferred) {
                            staleCallback = true
                        } else if (!alive || recipient == null) {
                            pendingBind = null
                            pendingConnection = null
                        } else {
                            oldBinder = activeBinder
                            oldDeath = activeDeathRecipient
                            boundService = iface
                            activeBinder = service
                            activeDeathRecipient = recipient
                            activeConnection = this
                            pendingBind = null
                            pendingConnection = null
                            accepted = true
                        }
                    }

                    val unlinkBinder = oldBinder
                    val unlinkDeath = oldDeath
                    if (unlinkBinder != null && unlinkDeath != null) {
                        runCatching { unlinkBinder.unlinkToDeath(unlinkDeath, 0) }
                    }

                    if (staleCallback) {
                        runCatching { Shizuku.unbindUserService(userServiceArgs, this, false) }
                        deferred.complete(null)
                        return
                    }
                    if (!accepted || service == null || recipient == null) {
                        _state.update {
                            it.copy(
                                serviceBound = false,
                                lastError = "Shizuku UserService connected with dead binder.",
                            )
                        }
                        deferred.complete(null)
                        return
                    }

                    val linked = runCatching {
                        service.linkToDeath(recipient, 0)
                        true
                    }.getOrDefault(false)
                    if (!linked) {
                        clearBoundServiceIfMatches(
                            expectedBinder = service,
                            expectedConnection = this,
                            error = "Shizuku UserService binder died during linkToDeath.",
                        )
                        deferred.complete(null)
                        return
                    }

                    val stillActive = synchronized(serviceLock) {
                        activeBinder === service && activeConnection === this
                    }
                    if (!stillActive) {
                        runCatching { service.unlinkToDeath(recipient, 0) }
                        runCatching { Shizuku.unbindUserService(userServiceArgs, this, false) }
                        deferred.complete(null)
                        return
                    }

                    _state.update { it.copy(serviceBound = true, lastError = null) }
                    deferred.complete(iface)
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    clearBoundServiceIfMatches(
                        expectedBinder = null,
                        expectedConnection = this,
                        error = "Shizuku UserService disconnected.",
                    )
                    deferred.complete(null)
                }
            }

            synchronized(serviceLock) {
                pendingBind = deferred
                pendingConnection = connection
            }

            val bindStarted = runCatching {
                Shizuku.bindUserService(userServiceArgs, connection)
                true
            }.onFailure { e ->
                safeLogWarn("Shizuku.bindUserService failed", e)
                synchronized(serviceLock) {
                    if (pendingBind === deferred) {
                        pendingBind = null
                        pendingConnection = null
                    }
                }
                _state.update {
                    it.copy(
                        serviceBound = false,
                        lastError = "Failed to bind Shizuku UserService: ${e.message ?: e::class.simpleName}",
                    )
                }
            }.getOrDefault(false)

            if (!bindStarted) return@withLock null

            val resolved = try {
                withTimeoutOrNull(BIND_TIMEOUT_MS) { deferred.await() }
            } catch (e: CancellationException) {
                synchronized(serviceLock) {
                    if (pendingBind === deferred) {
                        pendingBind = null
                        pendingConnection = null
                    }
                }
                runCatching { Shizuku.unbindUserService(userServiceArgs, connection, true) }
                throw e
            }

            if (resolved == null) {
                synchronized(serviceLock) {
                    if (pendingBind === deferred) {
                        pendingBind = null
                        pendingConnection = null
                    }
                }
                runCatching { Shizuku.unbindUserService(userServiceArgs, connection, true) }
                _state.update {
                    it.copy(
                        serviceBound = false,
                        lastError = "Timed out binding Shizuku UserService (${BIND_TIMEOUT_MS}ms).",
                    )
                }
            }
            resolved
        }
    }

    /**
     * Executes [argv] directly via [ShizukuShellUserService].
     * Rebind-and-retry on [DeadObjectException] is ONLY permitted when [idempotent] is true
     * (never auto-retries `tap`, `swipe`, `keyevent`, `text`, or `am start`, and never retries
     * [TransactionTooLargeException]).
     */
    suspend fun exec(
        argv: List<String>,
        timeoutMs: Long = DEFAULT_EXEC_TIMEOUT_MS,
        idempotent: Boolean = false,
    ): ShizukuExecOutput = withContext(Dispatchers.IO) {
        if (argv.isEmpty()) {
            return@withContext ShizukuExecOutput(exitCode = -2, stderr = "Empty argv", binderError = "EMPTY_ARGV")
        }
        val array = argv.toTypedArray()
        val maxAttempts = if (idempotent) 2 else 1
        for (attempt in 0 until maxAttempts) {
            val svc = getService()
                ?: return@withContext ShizukuExecOutput(
                    exitCode = -1,
                    stderr = _state.value.lastError ?: "Shizuku UserService is unavailable.",
                    binderError = "SERVICE_UNAVAILABLE",
                )
            val svcBinder = runCatching { svc.asBinder() }.getOrNull()
            try {
                val rawJson = svc.exec(array, timeoutMs)
                return@withContext parseExecJson(rawJson)
            } catch (e: TransactionTooLargeException) {
                safeLogWarn("Shizuku TransactionTooLargeException during exec", e)
                return@withContext ShizukuExecOutput(
                    exitCode = -1,
                    stderr = "Shizuku IPC payload exceeded Binder limit.",
                    binderError = "TRANSACTION_TOO_LARGE",
                )
            } catch (e: DeadObjectException) {
                safeLogWarn("Shizuku binder died during exec (attempt=$attempt, idempotent=$idempotent)", e)
                clearBoundServiceIfMatches(svcBinder, null, "Shizuku UserService died.")
                if (attempt + 1 >= maxAttempts) {
                    return@withContext ShizukuExecOutput(
                        exitCode = -1,
                        stderr = "Shizuku UserService binder died.",
                        binderError = "BINDER_DEAD",
                    )
                }
            } catch (e: RemoteException) {
                safeLogWarn("Shizuku RemoteException during exec (attempt=$attempt, idempotent=$idempotent)", e)
                clearBoundServiceIfMatches(svcBinder, null, "Shizuku RemoteException: ${e.message}")
                if (attempt + 1 >= maxAttempts) {
                    return@withContext ShizukuExecOutput(
                        exitCode = -1,
                        stderr = "Shizuku IPC failed: ${e.message ?: e::class.simpleName}",
                        binderError = "REMOTE_ERROR",
                    )
                }
            } catch (e: Exception) {
                return@withContext ShizukuExecOutput(
                    exitCode = -1,
                    stderr = "Shizuku exec error: ${e.message ?: e::class.simpleName}",
                    binderError = "EXEC_ERROR",
                )
            }
        }
        ShizukuExecOutput(exitCode = -1, stderr = "Shizuku exec failed.", binderError = "EXEC_ERROR")
    }

    /** Captures a PNG/JPEG screenshot via `screencap` on display 0 (rejects logical virtual displays). */
    suspend fun screencap(displayId: Int): ByteArray = withContext(Dispatchers.IO) {
        if (displayId != 0) return@withContext ByteArray(0)
        for (attempt in 0..1) {
            val svc = getService() ?: return@withContext ByteArray(0)
            val svcBinder = runCatching { svc.asBinder() }.getOrNull()
            try {
                return@withContext svc.screencap(displayId) ?: ByteArray(0)
            } catch (e: TransactionTooLargeException) {
                safeLogWarn("Shizuku screencap exceeded Binder limit", e)
                return@withContext ByteArray(0)
            } catch (e: DeadObjectException) {
                safeLogWarn("Shizuku binder died during screencap (attempt=$attempt)", e)
                clearBoundServiceIfMatches(svcBinder, null, "Shizuku UserService died during screencap.")
            } catch (e: RemoteException) {
                safeLogWarn("Shizuku RemoteException during screencap (attempt=$attempt)", e)
                clearBoundServiceIfMatches(svcBinder, null, "Shizuku RemoteException during screencap.")
                return@withContext ByteArray(0)
            } catch (e: Exception) {
                safeLogWarn("Shizuku screencap failed", e)
                return@withContext ByteArray(0)
            }
        }
        ByteArray(0)
    }

    /** Captures and gunzips Display-0 UI hierarchy XML via [ShizukuShellUserService.dumpUiXml]. */
    suspend fun dumpUiXml(displayId: Int): ShizukuUiDumpOutput = withContext(Dispatchers.IO) {
        if (displayId != 0) {
            return@withContext ShizukuUiDumpOutput(error = "UNSUPPORTED_DISPLAY")
        }
        for (attempt in 0..1) {
            val svc = getService()
                ?: return@withContext ShizukuUiDumpOutput(
                    error = _state.value.lastError ?: "SERVICE_UNAVAILABLE",
                )
            val svcBinder = runCatching { svc.asBinder() }.getOrNull()
            try {
                val payload = svc.dumpUiXml(displayId) ?: ByteArray(0)
                return@withContext decodeUiDumpPayload(payload)
            } catch (e: TransactionTooLargeException) {
                safeLogWarn("Shizuku dumpUiXml exceeded Binder limit", e)
                return@withContext ShizukuUiDumpOutput(error = "TRANSACTION_TOO_LARGE")
            } catch (e: DeadObjectException) {
                safeLogWarn("Shizuku binder died during dumpUiXml (attempt=$attempt)", e)
                clearBoundServiceIfMatches(svcBinder, null, "Shizuku UserService died during dumpUiXml.")
            } catch (e: RemoteException) {
                safeLogWarn("Shizuku RemoteException during dumpUiXml", e)
                clearBoundServiceIfMatches(svcBinder, null, "Shizuku RemoteException during dumpUiXml.")
                return@withContext ShizukuUiDumpOutput(error = "REMOTE_ERROR")
            } catch (e: Exception) {
                safeLogWarn("Shizuku dumpUiXml failed", e)
                return@withContext ShizukuUiDumpOutput(error = e.message ?: e::class.simpleName)
            }
        }
        ShizukuUiDumpOutput(error = "BINDER_DEAD")
    }

    /** Writes [text] to the system clipboard from privileged `uid=2000` / `uid=0` with readback verification. */
    suspend fun setClipboardText(text: String): Boolean = withContext(Dispatchers.IO) {
        for (attempt in 0..1) {
            val svc = getService() ?: return@withContext false
            val svcBinder = runCatching { svc.asBinder() }.getOrNull()
            try {
                return@withContext svc.setClipboardText(text)
            } catch (e: TransactionTooLargeException) {
                safeLogWarn("Shizuku setClipboardText exceeded Binder limit", e)
                return@withContext false
            } catch (e: DeadObjectException) {
                safeLogWarn("Shizuku binder died during setClipboardText (attempt=$attempt)", e)
                clearBoundServiceIfMatches(svcBinder, null, "Shizuku UserService died during clipboard write.")
            } catch (e: RemoteException) {
                safeLogWarn("Shizuku RemoteException during setClipboardText", e)
                clearBoundServiceIfMatches(svcBinder, null, "Shizuku RemoteException during clipboard write.")
                return@withContext false
            } catch (e: Exception) {
                safeLogWarn("Shizuku setClipboardText failed", e)
                return@withContext false
            }
        }
        false
    }

    /** Reads current plain-text clipboard via privileged `uid=2000` / `uid=0` UserService, or null if empty/unavailable. */
    suspend fun getClipboardText(): String? = withContext(Dispatchers.IO) {
        for (attempt in 0..1) {
            val svc = getService() ?: return@withContext null
            val svcBinder = runCatching { svc.asBinder() }.getOrNull()
            try {
                return@withContext svc.getClipboardText()
            } catch (e: TransactionTooLargeException) {
                safeLogWarn("Shizuku getClipboardText exceeded Binder limit", e)
                return@withContext null
            } catch (e: DeadObjectException) {
                safeLogWarn("Shizuku binder died during getClipboardText (attempt=$attempt)", e)
                clearBoundServiceIfMatches(svcBinder, null, "Shizuku UserService died during clipboard read.")
            } catch (e: RemoteException) {
                safeLogWarn("Shizuku RemoteException during getClipboardText", e)
                clearBoundServiceIfMatches(svcBinder, null, "Shizuku RemoteException during clipboard read.")
                return@withContext null
            } catch (e: Exception) {
                safeLogWarn("Shizuku getClipboardText failed", e)
                return@withContext null
            }
        }
        null
    }

    /** Cleanly unbinds the active [ShizukuShellUserService] connection and unlinks death recipients. */
    fun unbind() {
        val (conn, pendingConn, pendingDeferred, oldBinder, oldDeath) = detachServiceState()
        if (oldBinder != null && oldDeath != null) {
            runCatching { oldBinder.unlinkToDeath(oldDeath, 0) }
        }
        pendingDeferred?.complete(null)
        if (conn != null) {
            runCatching { Shizuku.unbindUserService(userServiceArgs, conn, true) }
        }
        if (pendingConn != null && pendingConn !== conn) {
            runCatching { Shizuku.unbindUserService(userServiceArgs, pendingConn, true) }
        }
        _state.update { it.copy(serviceBound = false) }
    }

    /**
     * Emergency kill-switch hook: immediately unbinds and destroys `:shizuku_shell` (`remove = true`)
     * so any blocking Binder command aborts promptly.
     */
    fun forceUnbindOnKill() {
        unbind()
    }

    /** Unregisters all static Shizuku SDK listeners and unbinds any active UserService. */
    fun close() {
        runCatching { Shizuku.removeBinderReceivedListener(binderReceivedListener) }
        runCatching { Shizuku.removeBinderDeadListener(binderDeadListener) }
        runCatching { Shizuku.removeRequestPermissionResultListener(permissionResultListener) }
        unbind()
    }

    private data class DetachedState(
        val activeConn: ServiceConnection?,
        val pendingConn: ServiceConnection?,
        val pendingDeferred: CompletableDeferred<IShizukuShellService?>?,
        val binder: IBinder?,
        val deathRecipient: IBinder.DeathRecipient?,
    )

    private fun detachServiceState(): DetachedState = synchronized(serviceLock) {
        val snapshot = DetachedState(
            activeConn = activeConnection,
            pendingConn = pendingConnection,
            pendingDeferred = pendingBind,
            binder = activeBinder,
            deathRecipient = activeDeathRecipient,
        )
        boundService = null
        activeBinder = null
        activeDeathRecipient = null
        activeConnection = null
        pendingBind = null
        pendingConnection = null
        snapshot
    }

    private fun clearBoundService(error: String?) {
        val detached = detachServiceState()
        if (detached.binder != null && detached.deathRecipient != null) {
            runCatching { detached.binder.unlinkToDeath(detached.deathRecipient, 0) }
        }
        detached.pendingDeferred?.complete(null)
        _state.update {
            it.copy(
                serviceBound = false,
                lastError = error ?: it.lastError,
            )
        }
    }

    private fun clearBoundServiceIfMatches(
        expectedBinder: IBinder?,
        expectedConnection: ServiceConnection?,
        error: String?,
    ) {
        var binderToUnlink: IBinder? = null
        var deathToUnlink: IBinder.DeathRecipient? = null
        var cleared = false
        synchronized(serviceLock) {
            val binderMatches = expectedBinder == null || activeBinder === expectedBinder
            val connMatches = expectedConnection == null || activeConnection === expectedConnection
            if (binderMatches && connMatches && (boundService != null || activeBinder != null || activeConnection != null)) {
                binderToUnlink = activeBinder
                deathToUnlink = activeDeathRecipient
                boundService = null
                activeBinder = null
                activeDeathRecipient = null
                activeConnection = null
                cleared = true
            }
        }
        val unlinkBinder = binderToUnlink
        val unlinkDeath = deathToUnlink
        if (unlinkBinder != null && unlinkDeath != null) {
            runCatching { unlinkBinder.unlinkToDeath(unlinkDeath, 0) }
        }
        if (cleared) {
            _state.update {
                it.copy(
                    serviceBound = false,
                    lastError = error ?: it.lastError,
                )
            }
        }
    }

    private fun decodeUiDumpPayload(payload: ByteArray): ShizukuUiDumpOutput {
        if (payload.isEmpty()) {
            return ShizukuUiDumpOutput(error = "EMPTY_UI_DUMP")
        }
        if (payload.size >= 2 && payload[0] == GZIP_MAGIC_0 && payload[1] == GZIP_MAGIC_1) {
            return runCatching {
                val out = ByteArrayOutputStream(32 * 1024)
                val chunk = ByteArray(8 * 1024)
                var total = 0
                GZIPInputStream(ByteArrayInputStream(payload)).use { gz ->
                    while (true) {
                        val read = gz.read(chunk)
                        if (read < 0) break
                        total += read
                        if (total > MAX_DECOMPRESSED_XML_BYTES) {
                            return@runCatching ShizukuUiDumpOutput(error = "XML_DECOMPRESS_LIMIT")
                        }
                        out.write(chunk, 0, read)
                    }
                }
                ShizukuUiDumpOutput(xml = out.toByteArray().decodeToString())
            }.getOrElse { e ->
                safeLogWarn("Failed to gunzip UI dump XML", e)
                ShizukuUiDumpOutput(error = "GZIP_DECODE_FAILED")
            }
        }
        val text = payload.decodeToString()
        val reason = if (text.startsWith("ERR:")) text.removePrefix("ERR:") else "INVALID_UI_DUMP_PAYLOAD"
        return ShizukuUiDumpOutput(error = reason.ifBlank { "UI_DUMP_FAILED" })
    }

    private fun parseExecJson(raw: String?): ShizukuExecOutput {
        if (raw.isNullOrBlank()) {
            return ShizukuExecOutput(exitCode = -1, stderr = "Empty response from Shizuku UserService.", binderError = "EMPTY_RESPONSE")
        }
        return try {
            val obj = JSONObject(raw)
            ShizukuExecOutput(
                exitCode = obj.optInt("exitCode", -1),
                stdout = obj.optString("stdout", ""),
                stderr = obj.optString("stderr", ""),
                timedOut = obj.optBoolean("timedOut", false),
            )
        } catch (e: Exception) {
            ShizukuExecOutput(exitCode = -1, stderr = "Malformed exec JSON: ${e.message}", binderError = "BAD_JSON")
        }
    }

    private fun isShizukuInstalled(): Boolean = runCatching {
        val pm = context.packageManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(SHIZUKU_PACKAGE, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(SHIZUKU_PACKAGE, 0)
        }
        true
    }.getOrDefault(false)

    private fun safeLogWarn(message: String, tr: Throwable? = null) {
        runCatching {
            if (tr != null) Log.w(TAG, message, tr) else Log.w(TAG, message)
        }
    }

    companion object {
        private const val TAG = "ShizukuManager"
        private const val SERVICE_TAG = "hermes_shizuku_shell"
        private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val PROCESS_SUFFIX = "shizuku_shell"
        private const val PERMISSION_REQUEST_CODE = 0x4854
        private const val BIND_TIMEOUT_MS = 8_000L
        private const val DEFAULT_EXEC_TIMEOUT_MS = 15_000L
        private const val MAX_DECOMPRESSED_XML_BYTES = 4 * 1024 * 1024
        private const val GZIP_MAGIC_0 = 0x1F.toByte()
        private const val GZIP_MAGIC_1 = 0x8B.toByte()
    }
}
