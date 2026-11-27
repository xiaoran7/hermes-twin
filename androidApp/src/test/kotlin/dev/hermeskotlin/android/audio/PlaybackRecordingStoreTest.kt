package dev.hermeskotlin.android.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PlaybackRecordingStoreTest {
    @get:Rule val directory = TemporaryFolder()

    @Test
    fun preservesSilentPausesAndLastSampleInOneWav() {
        val store = PlaybackRecordingStore(directory.root)
        store.begin("com.example.player").apply {
            append(shortArrayOf(140, 0, 0, 0, -221), 5)
            finish(interrupted = false)
        }

        val recording = store.list().single()
        assertEquals("com.example.player", recording.packageName)
        assertFalse(recording.silent)
        assertFalse(recording.interrupted)
        assertFalse(recording.hasTranscript)
        val bytes = ByteBuffer.wrap(recording.file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(10, bytes.getInt(40))
        assertEquals(140, bytes.getShort(44).toInt())
        assertEquals(0, bytes.getShort(48).toInt())
        assertEquals(-221, bytes.getShort(52).toInt())
    }

    @Test
    fun recoversDraftAsInterruptedAndDetectsSilentDraft() {
        val store = PlaybackRecordingStore(directory.root)
        store.begin("com.example.player").apply {
            append(shortArrayOf(0), 1)
            finish(interrupted = false)
        }
        store.begin("com.example.player").use { draft -> draft.append(shortArrayOf(401), 1) }
        store.begin("com.example.silent").use { draft -> draft.append(shortArrayOf(0, 0, 0), 3) }
        val staleTmp = File(directory.root, "1700000000000-abcdef01-com.example.player-complete.transcript.tmp")
        staleTmp.writeText("stale", Charsets.UTF_8)

        val recordings = store.list(recover = true)
        assertEquals(3, recordings.size)
        assertFalse(staleTmp.exists())
        assertTrue(recordings.single { !it.interrupted }.silent)
        val recoveredAudio = recordings.single { it.interrupted && it.packageName == "com.example.player" }
        assertFalse(recoveredAudio.silent)
        assertEquals(2, ByteBuffer.wrap(recoveredAudio.file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).getInt(40))
        val recoveredSilent = recordings.single { it.interrupted && it.packageName == "com.example.silent" }
        assertTrue(recoveredSilent.silent)
        assertEquals(recordings.map { it.id }.toSet(), store.list(recover = true).map { it.id }.toSet())
    }

    @Test
    fun splitsRequestsWithoutDroppingTheEndOfLongRecordings() {
        val store = PlaybackRecordingStore(directory.root)
        val samples = ShortArray(PCM_SAMPLE_RATE / 5)
        store.begin("com.example.player").apply {
            repeat(120) { append(samples, samples.size) }
            append(shortArrayOf(123, 456), 2)
            finish(interrupted = false)
        }

        RandomAccessFile(store.list().single().file, "r").use { input ->
            input.seek(WAV_HEADER_SIZE)
            val first = input.readPlaybackChunkInfo()!!
            assertEquals(PCM_BYTES_PER_SECOND * 24 + WAV_HEADER_SIZE, first.wav.size.toLong())
            assertFalse(first.hasSpeech)
            val second = input.readPlaybackChunkInfo()!!
            assertTrue(second.hasSpeech)
            val last = ByteBuffer.wrap(second.wav).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(123, last.getShort(44).toInt())
            assertEquals(456, last.getShort(46).toInt())
            assertNull(input.readPlaybackChunkInfo())
        }
    }

    @Test
    fun prefersAPauseAndSendsEverySampleAcrossTheCut() {
        val store = PlaybackRecordingStore(directory.root)
        val samples = ShortArray(PCM_SAMPLE_RATE / 5) { 1200 }
        val silence = ShortArray(samples.size)
        store.begin("com.example.player").apply {
            repeat(110) { append(samples, samples.size) }
            repeat(3) { append(silence, silence.size) }
            repeat(12) { append(samples, samples.size) }
            finish(interrupted = false)
        }
        val recording = store.list().single()
        RandomAccessFile(recording.file, "r").use { input ->
            input.seek(WAV_HEADER_SIZE)
            val first = input.readPlaybackChunk()!!.drop(WAV_HEADER_SIZE.toInt()).toByteArray()
            val remaining = input.readPlaybackChunk()!!.drop(WAV_HEADER_SIZE.toInt()).toByteArray()
            assertTrue(first.size in PCM_BYTES_PER_SECOND * 22 until PCM_BYTES_PER_SECOND * 23)
            assertTrue(recording.file.readBytes().drop(WAV_HEADER_SIZE.toInt()).toByteArray().contentEquals(first + remaining))
            assertNull(input.readPlaybackChunk())
        }
    }

    @Test
    fun savesReadsAndDeletesTranscriptSidecarSafely() {
        val store = PlaybackRecordingStore(directory.root)
        store.begin("com.example.listening").apply {
            append(shortArrayOf(500, -500, 600), 3)
            finish(interrupted = false)
        }
        val initial = store.list().single()
        assertNull(store.readTranscript(initial))

        store.saveTranscript(initial, "  [0:00] First line\n\n[0:24] Second line  ")
        val updated = store.list().single()
        assertTrue(updated.hasTranscript)
        assertEquals("[0:00] First line\n\n[0:24] Second line", store.readTranscript(updated))

        // Deleting removes both the WAV and its sidecar transcript.
        assertTrue(store.delete(updated))
        assertTrue(store.list().isEmpty())
        assertEquals(0, directory.root.listFiles().orEmpty().size)

        // Outside path is rejected for delete and read.
        val outside = File(directory.root.parentFile, "1700000000000-abcdef01-com.example.x-complete.wav")
        outside.writeBytes(ByteArray(64))
        try {
            val forged = PlaybackRecording(outside, "com.example.x", 1700000000000L, interrupted = false, silent = false)
            assertFalse(store.delete(forged))
            assertTrue(outside.exists())
            assertNull(store.readTranscript(forged))
        } finally {
            outside.delete()
        }
    }
}
