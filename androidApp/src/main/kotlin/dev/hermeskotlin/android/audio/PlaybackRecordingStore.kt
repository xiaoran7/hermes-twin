package dev.hermeskotlin.android.audio

import dev.hermeskotlin.core.voice.wav
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

internal data class PlaybackRecording(
    val file: File,
    val packageName: String,
    val createdAt: Long,
    val interrupted: Boolean,
    val silent: Boolean,
) {
    val durationSeconds: Long get() = (file.length() - WAV_HEADER_SIZE).coerceAtLeast(0) / PCM_BYTES_PER_SECOND
    val id: String get() = file.name
}

/** Every capture has its own draft. Recovery finalizes drafts without overwriting earlier recordings. */
internal class PlaybackRecordingStore(private val directory: File) {
    fun begin(packageName: String): WavDraft {
        require(PACKAGE_NAME.matches(packageName))
        check(directory.isDirectory || directory.mkdirs())
        val stem = "${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(8)}-$packageName"
        return WavDraft(File(directory, "$stem.part"))
    }

    fun list(recover: Boolean = false): List<PlaybackRecording> {
        if (recover) {
            directory.listFiles().orEmpty().filter { it.isFile && DRAFT_NAME.matches(it.name) }.forEach { file ->
                // A failed recovery leaves the original draft available on the next launch.
                runCatching { finishDraft(file, interrupted = true, silent = false) }
            }
        }
        return directory.listFiles().orEmpty().mapNotNull { file ->
            val match = RECORDING_NAME.matchEntire(file.name) ?: return@mapNotNull null
            if (!file.isFile || file.length() <= WAV_HEADER_SIZE) return@mapNotNull null
            PlaybackRecording(
                file = file,
                packageName = match.groupValues[2],
                createdAt = match.groupValues[1].toLong(),
                interrupted = match.groupValues[3].startsWith("partial"),
                silent = match.groupValues[3].endsWith("silent"),
            )
        }.sortedByDescending { it.createdAt }
    }

    companion object {
        private val PACKAGE_NAME = Regex("[A-Za-z0-9_.]+")
        private const val STEM = """(\d{13})-[0-9a-f]{8}-([A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)*)"""
        private val DRAFT_NAME = Regex("""$STEM\.part""")
        private val RECORDING_NAME = Regex("""$STEM-(complete|partial|silent|partial-silent)\.wav""")
    }
}

internal class WavDraft(private val file: File) : AutoCloseable {
    private val output = RandomAccessFile(file, "rw")
    private val buffer = ByteBuffer.allocate(PCM_SAMPLE_RATE / 5 * 2).order(ByteOrder.LITTLE_ENDIAN)
    var hasSignal: Boolean = false
        private set

    init {
        try {
            output.write(wav(ByteArray(0), PCM_SAMPLE_RATE))
        } catch (e: Exception) {
            output.close()
            throw e
        }
    }

    fun append(samples: ShortArray, count: Int) {
        buffer.clear()
        for (index in 0 until count) {
            val sample = samples[index]
            buffer.putShort(sample)
            if (sample > 8 || sample < -8) hasSignal = true
        }
        output.write(buffer.array(), 0, buffer.position())
    }

    override fun close() = output.close()

    fun finish(interrupted: Boolean) {
        close()
        finishDraft(file, interrupted, silent = !hasSignal)
    }
}

private fun finishDraft(file: File, interrupted: Boolean, silent: Boolean) {
    val bytes = ((file.length() - WAV_HEADER_SIZE).coerceAtLeast(0) / 2) * 2
    if (bytes == 0L) {
        Files.deleteIfExists(file.toPath())
        return
    }
    require(bytes <= MAX_WAV_DATA)
    RandomAccessFile(file, "rw").use { wave ->
        wave.setLength(WAV_HEADER_SIZE + bytes)
        wave.seek(4)
        wave.writeInt(Integer.reverseBytes((36 + bytes).toInt()))
        wave.seek(40)
        wave.writeInt(Integer.reverseBytes(bytes.toInt()))
        wave.fd.sync()
    }
    val kind = when {
        interrupted && silent -> "partial-silent"
        interrupted -> "partial"
        silent -> "silent"
        else -> "complete"
    }
    val name = "${file.nameWithoutExtension}-$kind.wav"
    Files.move(file.toPath(), File(file.parentFile, name).toPath(), StandardCopyOption.ATOMIC_MOVE)
}

internal const val PCM_SAMPLE_RATE = 16_000
internal const val PCM_BYTES_PER_SECOND = PCM_SAMPLE_RATE * 2
internal const val WAV_HEADER_SIZE = 44L
internal const val MAX_WAV_DATA = 0xffff_ffdaL

/** Reads one bounded WAV, preferring a quiet cut near the end when there is more audio. */
internal fun RandomAccessFile.readPlaybackChunk(): ByteArray? {
    val start = filePointer
    val remaining = length() - start
    val count = remaining.coerceIn(0, PCM_BYTES_PER_SECOND * 24L).toInt()
    if (count == 0) return null
    val pcm = ByteArray(count)
    readFully(pcm)
    val end = if (remaining > count) quietCut(pcm) else count
    if (end < count) seek(start + end)
    return wav(if (end == count) pcm else pcm.copyOf(end), PCM_SAMPLE_RATE)
}

/** Find the last 320 ms pause in the last four seconds, using 20 ms windows. */
private fun quietCut(pcm: ByteArray): Int {
    val window = PCM_BYTES_PER_SECOND / 50
    val silence = window * 16
    val searchStart = pcm.size - PCM_BYTES_PER_SECOND * 4
    var quietBytes = 0
    for (start in pcm.size - window downTo searchStart step window) {
        var sumSquares = 0L
        for (offset in start until start + window step 2) {
            val sample = ((pcm[offset].toInt() and 0xff) or (pcm[offset + 1].toInt() shl 8)).toShort().toLong()
            sumSquares += sample * sample
        }
        quietBytes = if (sumSquares <= 120L * 120 * (window / 2)) quietBytes + window else 0
        if (quietBytes >= silence) {
            // A pause extending through the normal boundary needs no adjustment.
            return if (start + quietBytes == pcm.size) pcm.size else start + quietBytes / 2
        }
    }
    return pcm.size
}
