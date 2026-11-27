package dev.hermeskotlin.android.audio

import dev.hermeskotlin.core.voice.wav
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

internal data class PlaybackRecording(
    val file: File,
    val packageName: String,
    val createdAt: Long,
    val interrupted: Boolean,
    val silent: Boolean,
    val hasTranscript: Boolean = false,
) {
    val sizeBytes: Long get() = file.length().coerceAtLeast(0L)
    val durationSeconds: Long get() = (sizeBytes - WAV_HEADER_SIZE).coerceAtLeast(0L) / PCM_BYTES_PER_SECOND
    val id: String get() = file.name
}

internal data class PlaybackAudioChunk(
    val wav: ByteArray,
    val hasSpeech: Boolean,
)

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
            directory.listFiles().orEmpty().forEach { file ->
                when {
                    file.isFile && DRAFT_NAME.matches(file.name) -> {
                        // A failed recovery leaves the original draft available on the next launch.
                        runCatching {
                            val silent = !fileHasSignal(file)
                            finishDraft(file, interrupted = true, silent = silent)
                        }
                    }
                    file.isFile && TRANSCRIPT_TMP_NAME.matches(file.name) -> {
                        runCatching { Files.deleteIfExists(file.toPath()) }
                    }
                }
            }
        }
        return directory.listFiles().orEmpty().mapNotNull { file ->
            val match = RECORDING_NAME.matchEntire(file.name) ?: return@mapNotNull null
            if (!file.isFile || file.length() <= WAV_HEADER_SIZE) return@mapNotNull null
            val sidecar = transcriptFileFor(file)
            PlaybackRecording(
                file = file,
                packageName = match.groupValues[2],
                createdAt = match.groupValues[1].toLong(),
                interrupted = match.groupValues[3].startsWith("partial"),
                silent = match.groupValues[3].endsWith("silent"),
                hasTranscript = sidecar.isFile && sidecar.length() > 0L,
            )
        }.sortedByDescending { it.createdAt }
    }

    fun readTranscript(recording: PlaybackRecording): String? {
        val target = ownedRecordingFile(recording) ?: return null
        val sidecar = transcriptFileFor(target)
        if (!sidecar.isFile) return null
        return runCatching { sidecar.readText(Charsets.UTF_8).trim().ifEmpty { null } }.getOrNull()
    }

    fun saveTranscript(recording: PlaybackRecording, text: String) {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return
        val target = ownedRecordingFile(recording) ?: error("Recording is outside store directory")
        check(directory.isDirectory || directory.mkdirs())
        val temp = File(directory, "${target.nameWithoutExtension}.transcript.tmp")
        val sidecar = transcriptFileFor(target)
        try {
            val bytes = cleaned.toByteArray(Charsets.UTF_8)
            RandomAccessFile(temp, "rw").use { out ->
                out.setLength(0L)
                out.write(bytes)
                out.fd.sync()
            }
            moveReplacing(temp, sidecar)
        } catch (error: Exception) {
            runCatching { Files.deleteIfExists(temp.toPath()) }
            throw error
        }
    }

    fun delete(recording: PlaybackRecording): Boolean {
        val target = ownedRecordingFile(recording) ?: return false
        val sidecar = transcriptFileFor(target)
        val temp = File(directory, "${target.nameWithoutExtension}.transcript.tmp")
        runCatching { Files.deleteIfExists(temp.toPath()) }
        runCatching { Files.deleteIfExists(sidecar.toPath()) }
        return runCatching {
            Files.deleteIfExists(target.toPath())
            !target.exists()
        }.getOrDefault(false)
    }

    private fun ownedRecordingFile(recording: PlaybackRecording): File? {
        val name = recording.file.name
        if (!RECORDING_NAME.matches(name)) return null
        val rootPath = directory.toPath().toAbsolutePath().normalize()
        val candidate = recording.file.toPath().toAbsolutePath().normalize()
        if (candidate.parent != rootPath) return null
        return candidate.toFile()
    }

    private fun transcriptFileFor(recordingFile: File): File =
        File(directory, "${recordingFile.nameWithoutExtension}.transcript.txt")

    companion object {
        private val PACKAGE_NAME = Regex("[A-Za-z0-9_.]+")
        private const val STEM = """(\d{13})-[0-9a-f]{8}-([A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)*)"""
        private val DRAFT_NAME = Regex("""$STEM\.part""")
        private val RECORDING_NAME = Regex("""$STEM-(complete|partial|silent|partial-silent)\.wav""")
        private val TRANSCRIPT_TMP_NAME = Regex("""$STEM-(complete|partial|silent|partial-silent)\.transcript\.tmp""")
    }
}

internal class WavDraft(private val file: File) : AutoCloseable {
    private val output = RandomAccessFile(file, "rw")
    private val buffer = ByteBuffer.allocate(PCM_SAMPLE_RATE / 5 * 2).order(ByteOrder.LITTLE_ENDIAN)
    @Volatile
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
            if (sample > SIGNAL_SAMPLE_THRESHOLD || sample < -SIGNAL_SAMPLE_THRESHOLD) hasSignal = true
        }
        output.write(buffer.array(), 0, buffer.position())
    }

    override fun close() = output.close()

    fun finish(interrupted: Boolean) {
        close()
        finishDraft(file, interrupted, silent = !hasSignal)
    }
}

private fun fileHasSignal(file: File): Boolean {
    val totalBytes = ((file.length() - WAV_HEADER_SIZE).coerceAtLeast(0L) / 2) * 2
    if (totalBytes <= 0L) return false
    val chunk = ByteArray(PCM_BYTES_PER_SECOND)
    RandomAccessFile(file, "r").use { input ->
        input.seek(WAV_HEADER_SIZE)
        var remaining = totalBytes
        while (remaining > 0L) {
            val toRead = remaining.coerceAtMost(chunk.size.toLong()).toInt()
            input.readFully(chunk, 0, toRead)
            for (offset in 0 until toRead step 2) {
                val sample = ((chunk[offset].toInt() and 0xff) or (chunk[offset + 1].toInt() shl 8)).toShort()
                if (sample > SIGNAL_SAMPLE_THRESHOLD || sample < -SIGNAL_SAMPLE_THRESHOLD) return true
            }
            remaining -= toRead
        }
    }
    return false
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
    moveReplacing(file, File(file.parentFile, name))
}

private fun moveReplacing(source: File, destination: File) {
    try {
        Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(source.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
}

internal const val PCM_SAMPLE_RATE = 16_000
internal const val PCM_BYTES_PER_SECOND = PCM_SAMPLE_RATE * 2
internal const val WAV_HEADER_SIZE = 44L
internal const val MAX_WAV_DATA = 0xffff_ffdaL
private const val SIGNAL_SAMPLE_THRESHOLD = 8
private const val SPEECH_CHUNK_RMS_THRESHOLD = 40L
private const val QUIET_RMS_THRESHOLD = 120L

/** Reads one bounded WAV chunk along with whether it contains speech-level audio energy. */
internal fun RandomAccessFile.readPlaybackChunkInfo(): PlaybackAudioChunk? {
    val start = filePointer
    val remaining = length() - start
    val count = ((remaining.coerceIn(0, PCM_BYTES_PER_SECOND * 24L) / 2) * 2).toInt()
    if (count == 0) return null
    val pcm = ByteArray(count)
    readFully(pcm)
    val end = if (remaining > count) quietCut(pcm) else count
    if (end < count) seek(start + end)
    val slice = if (end == count) pcm else pcm.copyOf(end)
    return PlaybackAudioChunk(
        wav = wav(slice, PCM_SAMPLE_RATE),
        hasSpeech = hasSpeechEnergy(slice),
    )
}

/** Reads one bounded WAV, preferring a quiet cut near the end when there is more audio. */
internal fun RandomAccessFile.readPlaybackChunk(): ByteArray? = readPlaybackChunkInfo()?.wav

/** Returns true if any 20 ms window (or trailing remainder) exceeds the speech RMS floor. */
internal fun hasSpeechEnergy(pcm: ByteArray): Boolean {
    if (pcm.size < 2) return false
    val window = PCM_BYTES_PER_SECOND / 50
    var start = 0
    while (start < pcm.size) {
        val end = (start + window).coerceAtMost(pcm.size)
        val sampleCount = (end - start) / 2
        if (sampleCount > 0) {
            var sumSquares = 0L
            for (offset in start until start + sampleCount * 2 step 2) {
                val sample = ((pcm[offset].toInt() and 0xff) or (pcm[offset + 1].toInt() shl 8)).toShort().toLong()
                sumSquares += sample * sample
            }
            if (sumSquares > SPEECH_CHUNK_RMS_THRESHOLD * SPEECH_CHUNK_RMS_THRESHOLD * sampleCount) return true
        }
        start = end
    }
    return false
}

/** Find the last 320 ms pause in the last four seconds, using 20 ms windows. */
private fun quietCut(pcm: ByteArray): Int {
    val window = PCM_BYTES_PER_SECOND / 50
    if (pcm.size < window) return pcm.size
    val silence = window * 16
    val searchStart = (pcm.size - PCM_BYTES_PER_SECOND * 4).coerceAtLeast(0)
    var quietBytes = 0
    for (start in pcm.size - window downTo searchStart step window) {
        var sumSquares = 0L
        for (offset in start until start + window step 2) {
            val sample = ((pcm[offset].toInt() and 0xff) or (pcm[offset + 1].toInt() shl 8)).toShort().toLong()
            sumSquares += sample * sample
        }
        quietBytes = if (sumSquares <= QUIET_RMS_THRESHOLD * QUIET_RMS_THRESHOLD * (window / 2)) quietBytes + window else 0
        if (quietBytes >= silence) {
            // A pause extending through the normal boundary needs no adjustment.
            return if (start + quietBytes == pcm.size) pcm.size else start + quietBytes / 2
        }
    }
    return pcm.size
}
