package dev.hermeskotlin.android.shizuku

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.Process
import android.util.Log
import androidx.annotation.Keep
import androidx.core.graphics.scale
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPOutputStream
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.system.exitProcess

/**
 * Privileged Shizuku UserService running inside Shizuku's remote ADB/Root process (`app_process`).
 *
 * Security & IPC invariants:
 * 1. NEVER invokes a shell (`sh -c`). Enforces a strict UI-automation binary allowlist
 *    (`am`, `input`, `uiautomator`, `monkey`, `dumpsys`, `wm`, `cmd` with read-only `cmd package`
 *    subcommands) via [ProcessBuilder].
 * 2. Immediately closes child stdin (`process.outputStream`), drains stdout/stderr concurrently
 *    with bounded caps, and tracks active child [java.lang.Process] instances so [destroy] kills them.
 * 3. Keeps every Binder return payload strictly well below Android's 1 MiB Binder buffer:
 *    - `exec()` caps combined stdout+stderr to `<= 120_000` chars.
 *    - `screencap()` caps raw read at `24 MiB` (QHD+) and transcodes to full-resolution JPEG `<= 512 KB`
 *      first (preserving 1:1 tap coordinates), downscaling only if quality `22` still exceeds `512 KB`.
 *    - `dumpUiXml()` uses a PID-scoped file deleted before/after and returns gzipped XML `<= 512 KB`.
 */
@Keep
class ShizukuShellUserService : IShizukuShellService.Stub {

    private val appContext: Context?
    private val activeProcesses: MutableSet<java.lang.Process> = Collections.synchronizedSet(HashSet())
    private val destroying = AtomicBoolean(false)
    private val clipboardContext: Context? by lazy { appContext?.let(::resolveClipboardContext) }

    @Keep
    constructor() : super() {
        this.appContext = null
    }

    @Keep
    constructor(context: Context) : super() {
        this.appContext = context.applicationContext ?: context
    }

    override fun destroy() {
        destroying.set(true)
        val snapshot = synchronized(activeProcesses) { activeProcesses.toList() }
        for (proc in snapshot) {
            runCatching { proc.destroyForcibly() }
        }
        exitProcess(0)
    }

    override fun exec(argv: Array<String>?, timeoutMs: Long): String {
        val args = validateAndNormalizeArgv(argv)
            ?: return encodeResult(
                exitCode = -2,
                stdout = "",
                stderr = "Disallowed or invalid command argv: ${argv?.firstOrNull().orEmpty()}",
                timedOut = false,
            )

        val clampedTimeout = timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
        return try {
            val run = runBoundedProcess(
                args = args,
                timeoutMs = clampedTimeout,
                maxStdoutBytes = MAX_STREAM_BYTES,
                maxStderrBytes = MAX_STREAM_BYTES,
            )
            val (boundedStdout, boundedStderr) = clampForBinder(
                run.stdout.decodeToString(),
                run.stderr.decodeToString(),
            )
            encodeResult(
                exitCode = run.exitCode,
                stdout = boundedStdout,
                stderr = boundedStderr,
                timedOut = run.timedOut,
            )
        } catch (e: Exception) {
            safeLogWarn("exec failed for ${args.firstOrNull()}", e)
            encodeResult(
                exitCode = -1,
                stdout = "",
                stderr = "${e::class.simpleName}: ${e.message.orEmpty()}",
                timedOut = false,
            )
        }
    }

    override fun screencap(displayId: Int): ByteArray {
        // Logical VirtualDisplay IDs are NOT valid AOSP physical display IDs for `screencap -d`.
        if (displayId != 0) {
            return ByteArray(0)
        }
        val argv = listOf(resolveSystemBin("screencap"), "-p")
        return try {
            val run = runBoundedProcess(
                args = argv,
                timeoutMs = SCREENCAP_TIMEOUT_MS,
                maxStdoutBytes = MAX_SCREENCAP_RAW_BYTES,
                maxStderrBytes = MAX_SCREENCAP_ERR_BYTES,
            )
            if (run.timedOut || run.exitCode != 0 || run.stdout.isEmpty() || run.stdoutTruncated) {
                return ByteArray(0)
            }
            if (run.stdout.size <= MAX_BINDER_PAYLOAD_BYTES) {
                run.stdout
            } else {
                compressForBinder(run.stdout)
            }
        } catch (e: Exception) {
            safeLogWarn("screencap failed on display=$displayId", e)
            ByteArray(0)
        }
    }

    override fun dumpUiXml(displayId: Int): ByteArray {
        if (displayId != 0) {
            return errBytes("UNSUPPORTED_DISPLAY")
        }
        val dumpFile = File("/data/local/tmp/ht_ui_${Process.myPid()}.xml")
        val uiautomatorBin = resolveSystemBin("uiautomator")
        try {
            var lastFailure = "UI_DUMP_FAILED"
            for (attempt in 0..1) {
                runCatching { dumpFile.delete() }
                val run = runBoundedProcess(
                    args = listOf(uiautomatorBin, "dump", "--compressed", dumpFile.absolutePath),
                    timeoutMs = UI_DUMP_TIMEOUT_MS,
                    maxStdoutBytes = MAX_UI_DUMP_LOG_BYTES,
                    maxStderrBytes = MAX_UI_DUMP_LOG_BYTES,
                )
                if (run.timedOut) {
                    return errBytes("UI_DUMP_TIMEOUT")
                }
                val stdoutText = run.stdout.decodeToString()
                val stderrText = run.stderr.decodeToString()
                if (attempt == 0 && stderrText.contains("could not get idle state", ignoreCase = true)) {
                    runCatching { dumpFile.delete() }
                    runCatching { Thread.sleep(IDLE_RETRY_DELAY_MS) }
                    continue
                }

                val hasDumpedBanner = stdoutText.contains("dumped to:", ignoreCase = true)
                val hasStderrError = stderrText.contains("ERROR:", ignoreCase = true)
                val fileLength = if (dumpFile.exists()) dumpFile.length() else 0L
                if (run.exitCode != 0 || !hasDumpedBanner || hasStderrError || fileLength <= 0L) {
                    lastFailure = stderrText.ifBlank { stdoutText }.trim().take(200)
                        .ifBlank { "exit=${run.exitCode}" }
                    break
                }
                if (fileLength > MAX_UI_XML_RAW_BYTES) {
                    return errBytes("UI_XML_TOO_LARGE")
                }

                val xmlBytes = dumpFile.readBytes()
                val gzipped = ByteArrayOutputStream(32 * 1024).use { bos ->
                    GZIPOutputStream(bos).use { gz -> gz.write(xmlBytes) }
                    bos.toByteArray()
                }
                if (gzipped.size > MAX_BINDER_PAYLOAD_BYTES) {
                    return errBytes("UI_XML_GZIP_TOO_LARGE")
                }
                return gzipped
            }
            return errBytes(lastFailure)
        } catch (e: Exception) {
            safeLogWarn("dumpUiXml failed on display=$displayId", e)
            return errBytes("${e::class.simpleName}: ${e.message.orEmpty().take(120)}")
        } finally {
            runCatching { dumpFile.delete() }
        }
    }

    override fun setClipboardText(text: String?): Boolean {
        if (text == null || text.length > MAX_CLIPBOARD_CHARS) return false
        val ctx = clipboardContext ?: return false

        return runOnMainLooper(false) {
            runCatching {
                val cm = ctx.getSystemService(ClipboardManager::class.java) ?: return@runCatching false
                if (text.isEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    cm.clearPrimaryClip()
                    return@runCatching readPrimaryClipText(ctx, cm).isNullOrEmpty()
                }
                val clip = ClipData.newPlainText("hermes_input", text)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    clip.description.extras = PersistableBundle().apply {
                        putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                    }
                }
                cm.setPrimaryClip(clip)
                val primary = runCatching { cm.primaryClip }.getOrNull()
                if (primary == null) {
                    // Root (UID 0) may succeed on setPrimaryClip while primaryClip returns null due to READ_CLIPBOARD_IN_BACKGROUND.
                    Process.myUid() == 0
                } else if (primary.itemCount > 0) {
                    val readback = primary.getItemAt(0)
                        ?.let { item -> (item.text ?: item.coerceToText(ctx))?.toString() }
                    readback == text
                } else {
                    text.isEmpty()
                }
            }.onFailure { e ->
                safeLogWarn("Privileged setClipboardText failed", e)
            }.getOrDefault(false)
        }
    }

    override fun getClipboardText(): String? {
        val ctx = clipboardContext ?: return null
        return runOnMainLooper(null) {
            runCatching {
                val cm = ctx.getSystemService(ClipboardManager::class.java) ?: return@runCatching null
                readPrimaryClipText(ctx, cm)?.take(MAX_CLIPBOARD_CHARS)
            }.onFailure { e ->
                safeLogWarn("Privileged getClipboardText failed", e)
            }.getOrNull()
        }
    }

    private fun readPrimaryClipText(ctx: Context, cm: ClipboardManager): String? =
        cm.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.let { item -> (item.text ?: item.coerceToText(ctx))?.toString() }

    private fun <T> runOnMainLooper(default: T, block: () -> T): T {
        val mainLooper = Looper.getMainLooper()
        if (mainLooper == null || Looper.myLooper() === mainLooper) {
            return block()
        }
        val result = AtomicReference(default)
        val latch = CountDownLatch(1)
        val posted = Handler(mainLooper).post {
            try {
                result.set(block())
            } finally {
                latch.countDown()
            }
        }
        if (!posted) return default
        val completed = runCatching { latch.await(CLIPBOARD_MAIN_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
            .getOrDefault(false)
        return if (completed) result.get() else default
    }

    private fun resolveClipboardContext(base: Context): Context =
        when (Process.myUid()) {
            Process.SHELL_UID -> runCatching {
                base.createPackageContext(SHELL_PACKAGE, 0)
            }.getOrElse {
                packageContextWrapper(base, SHELL_PACKAGE)
            }
            0 -> packageContextWrapper(base, ROOT_PACKAGE)
            else -> base
        }

    private fun packageContextWrapper(base: Context, pkg: String): Context =
        object : ContextWrapper(base) {
            override fun getPackageName(): String = pkg
            override fun getOpPackageName(): String = pkg
        }

    private data class ProcessRunResult(
        val exitCode: Int,
        val stdout: ByteArray,
        val stderr: ByteArray,
        val stdoutTruncated: Boolean,
        val timedOut: Boolean,
    )

    private fun runBoundedProcess(
        args: List<String>,
        timeoutMs: Long,
        maxStdoutBytes: Int,
        maxStderrBytes: Int,
    ): ProcessRunResult {
        val process = ProcessBuilder(args).start()
        activeProcesses.add(process)
        try {
            if (destroying.get()) {
                terminateProcess(process)
            }
            // Close stdin immediately so commands that probe stdin never hang waiting for EOF.
            runCatching { process.outputStream.close() }

            val stdoutCapture = BoundedStreamCapture(maxStdoutBytes)
            val stderrCapture = BoundedStreamCapture(maxStderrBytes)

            val outThread = Thread({ stdoutCapture.drain(process.inputStream) }, "ht-shizuku-out").apply {
                isDaemon = true
                start()
            }
            val errThread = Thread({ stderrCapture.drain(process.errorStream) }, "ht-shizuku-err").apply {
                isDaemon = true
                start()
            }

            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            val timedOut = !finished
            if (timedOut) {
                terminateProcess(process)
            }

            outThread.join(STREAM_JOIN_MS)
            errThread.join(STREAM_JOIN_MS)

            val exitCode = if (timedOut) -1 else runCatching { process.exitValue() }.getOrDefault(-1)
            return ProcessRunResult(
                exitCode = exitCode,
                stdout = stdoutCapture.toByteArray(),
                stderr = stderrCapture.toByteArray(),
                stdoutTruncated = stdoutCapture.truncated,
                timedOut = timedOut,
            )
        } finally {
            activeProcesses.remove(process)
            if (process.isAlive) {
                terminateProcess(process)
            }
        }
    }

    private fun validateAndNormalizeArgv(argv: Array<String>?): List<String>? {
        if (argv == null || argv.isEmpty() || argv.size > MAX_ARGS) return null
        val rawBin = argv[0].trim()
        if (rawBin.isEmpty()) return null
        for (item in argv) {
            if (item.length > MAX_ARG_CHARS || item.indexOf('\u0000') >= 0) return null
        }

        val bareBin = when {
            rawBin.startsWith(SYSTEM_BIN_PREFIX) -> rawBin.removePrefix(SYSTEM_BIN_PREFIX)
            rawBin.contains('/') -> return null
            else -> rawBin
        }
        if (bareBin !in ALLOWED_BINARIES) return null

        if (bareBin == "cmd") {
            if (argv.size < 2) return null
            val service = argv[1].trim()
            if (service !in ALLOWED_CMD_SERVICES) return null
            if (service == "package") {
                if (argv.size < 3) return null
                val subcmd = argv[2].trim()
                if (subcmd !in ALLOWED_CMD_PACKAGE_SUBCOMMANDS) return null
            }
        }

        val out = ArrayList<String>(argv.size)
        out.add(resolveSystemBin(bareBin))
        for (i in 1 until argv.size) {
            out.add(argv[i])
        }
        return out
    }

    private fun resolveSystemBin(bareName: String): String {
        val candidate = "$SYSTEM_BIN_PREFIX$bareName"
        return if (File(candidate).exists()) candidate else bareName
    }

    private fun terminateProcess(process: java.lang.Process) {
        runCatching { process.destroy() }
        runCatching { process.waitFor(DESTROY_GRACE_MS, TimeUnit.MILLISECONDS) }
        runCatching {
            if (process.isAlive) {
                process.destroyForcibly()
            }
        }
    }

    private fun clampForBinder(stdout: String, stderr: String): Pair<String, String> {
        val combined = stdout.length + stderr.length
        if (combined <= MAX_COMBINED_TEXT_CHARS) return stdout to stderr
        val keepErr = stderr.take(MAX_ERR_CHARS_ON_CLAMP)
        val keepOut = stdout.take((MAX_COMBINED_TEXT_CHARS - keepErr.length).coerceAtLeast(0))
        return keepOut to keepErr
    }

    private fun compressForBinder(rawPng: ByteArray): ByteArray {
        val decoded = runCatching { BitmapFactory.decodeByteArray(rawPng, 0, rawPng.size) }.getOrNull()
            ?: return ByteArray(0)
        var scaled: Bitmap? = null
        return try {
            // Preserve native pixel dimensions first so main-screen visual coordinates match `input tap` 1:1.
            for (maxEdge in intArrayOf(Int.MAX_VALUE, MAX_TRANSCODE_EDGE_PX, FALLBACK_TRANSCODE_EDGE_PX)) {
                scaled?.takeIf { it !== decoded }?.let { runCatching { it.recycle() } }
                scaled = null
                val edge = max(decoded.width, decoded.height)
                val target = if (edge > maxEdge) {
                    val ratio = maxEdge.toFloat() / edge.toFloat()
                    val w = (decoded.width * ratio).roundToInt().coerceAtLeast(1)
                    val h = (decoded.height * ratio).roundToInt().coerceAtLeast(1)
                    decoded.scale(w, h).also { scaled = it }
                } else {
                    decoded
                }
                for (quality in intArrayOf(75, 60, 45, 32, 22)) {
                    val out = ByteArrayOutputStream(96 * 1024)
                    target.compress(Bitmap.CompressFormat.JPEG, quality, out)
                    val bytes = out.toByteArray()
                    if (bytes.isNotEmpty() && bytes.size <= MAX_BINDER_PAYLOAD_BYTES) {
                        return bytes
                    }
                }
            }
            ByteArray(0)
        } catch (e: Exception) {
            safeLogWarn("Failed to transcode oversized screencap for Binder", e)
            ByteArray(0)
        } finally {
            scaled?.takeIf { it !== decoded }?.let { runCatching { it.recycle() } }
            runCatching { decoded.recycle() }
        }
    }

    private fun errBytes(reason: String): ByteArray =
        "ERR:${reason.trim().ifBlank { "UNKNOWN" }}".toByteArray(Charsets.UTF_8)

    private fun encodeResult(exitCode: Int, stdout: String, stderr: String, timedOut: Boolean): String =
        JSONObject().apply {
            put("exitCode", exitCode)
            put("stdout", stdout)
            put("stderr", stderr)
            put("timedOut", timedOut)
        }.toString()

    private fun safeLogWarn(message: String, tr: Throwable? = null) {
        runCatching {
            if (tr != null) Log.w(TAG, message, tr) else Log.w(TAG, message)
        }
    }

    private class BoundedStreamCapture(private val maxBytes: Int) {
        private val buffer = ByteArrayOutputStream()

        @Volatile
        var truncated: Boolean = false
            private set

        fun drain(stream: InputStream) {
            val chunk = ByteArray(8 * 1024)
            var captured = 0
            try {
                stream.use { input ->
                    while (true) {
                        val read = input.read(chunk)
                        if (read < 0) break
                        if (captured < maxBytes) {
                            val toWrite = minOf(read, maxBytes - captured)
                            buffer.write(chunk, 0, toWrite)
                            captured += toWrite
                            if (toWrite < read) {
                                truncated = true
                            }
                        } else {
                            truncated = true
                        }
                    }
                }
            } catch (_: Exception) {
                // Stream closed during forced termination.
            }
        }

        fun toByteArray(): ByteArray = buffer.toByteArray()
    }

    companion object {
        private const val TAG = "ShizukuShellService"
        private const val SHELL_PACKAGE = "com.android.shell"
        private const val ROOT_PACKAGE = "root"
        private const val SYSTEM_BIN_PREFIX = "/system/bin/"
        private const val MAX_ARGS = 64
        private const val MAX_ARG_CHARS = 4_096
        private const val MAX_CLIPBOARD_CHARS = 8_192
        private const val MIN_TIMEOUT_MS = 1_000L
        private const val MAX_TIMEOUT_MS = 45_000L
        private const val SCREENCAP_TIMEOUT_MS = 15_000L
        private const val UI_DUMP_TIMEOUT_MS = 12_000L
        private const val IDLE_RETRY_DELAY_MS = 250L
        private const val CLIPBOARD_MAIN_TIMEOUT_MS = 2_000L
        private const val DESTROY_GRACE_MS = 200L
        private const val STREAM_JOIN_MS = 500L
        private const val MAX_STREAM_BYTES = 256 * 1024
        private const val MAX_COMBINED_TEXT_CHARS = 120_000
        private const val MAX_ERR_CHARS_ON_CLAMP = 16_000
        private const val MAX_SCREENCAP_RAW_BYTES = 24 * 1024 * 1024
        private const val MAX_SCREENCAP_ERR_BYTES = 16 * 1024
        private const val MAX_UI_DUMP_LOG_BYTES = 64 * 1024
        private const val MAX_UI_XML_RAW_BYTES = 4 * 1024 * 1024
        private const val MAX_BINDER_PAYLOAD_BYTES = 512 * 1024
        private const val MAX_TRANSCODE_EDGE_PX = 1080
        private const val FALLBACK_TRANSCODE_EDGE_PX = 720

        /** Strict UI automation binary allowlist — shells (`sh`/`bash`/`su`) and `pm`/`cat`/`rm` are NEVER allowed. */
        private val ALLOWED_BINARIES = setOf(
            "am",
            "input",
            "uiautomator",
            "monkey",
            "dumpsys",
            "wm",
            "cmd",
        )

        private val ALLOWED_CMD_SERVICES = setOf(
            "activity",
            "window",
            "package",
            "statusbar",
            "input_method",
        )

        /** Strictly read-only `cmd package` subcommands (NEVER `install`, `uninstall`, or `clear`). */
        private val ALLOWED_CMD_PACKAGE_SUBCOMMANDS = setOf(
            "resolve-activity",
            "list",
            "path",
            "dump",
        )
    }
}
