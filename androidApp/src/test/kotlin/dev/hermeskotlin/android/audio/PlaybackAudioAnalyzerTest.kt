package dev.hermeskotlin.android.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackAudioAnalyzerTest {

    @Test
    fun detectsA4ConcertPitchAndTonalProfile() {
        val sr = 16_000
        val seconds = 4
        // Synthesize an A minor triad (A4=440 Hz, C5=523.25 Hz, E5=659.25 Hz) with steady 120 BPM (2 Hz) pulses.
        val samples = ShortArray(sr * seconds) { i ->
            val t = i.toDouble() / sr
            val beatPhase = (t * 2.0) % 1.0 // 120 BPM = 2 beats/sec
            val env = if (beatPhase < 0.25) 1.0 - (beatPhase * 2.5) else 0.15
            val wave = (
                0.60 * sin(2.0 * PI * 440.0 * t) +
                    0.25 * sin(2.0 * PI * 523.25 * t) +
                    0.20 * sin(2.0 * PI * 659.25 * t)
                ) * env
            (wave * 18_000.0).toInt().coerceIn(-32767, 32767).toShort()
        }

        val profile = PlaybackAudioAnalyzer.analyzeSamples(samples, sr)
        assertNotNull(profile)
        val nonNullProfile = profile!!
        assertEquals("A4", nonNullProfile.dominantNote)
        assertNotNull(nonNullProfile.dominantHz)
        assertTrue("Expected ~440 Hz, got ${nonNullProfile.dominantHz}", abs(nonNullProfile.dominantHz!! - 440) <= 16)
        assertNotNull(nonNullProfile.estimatedBpm)
        assertTrue("Expected ~120 BPM, got ${nonNullProfile.estimatedBpm}", abs(nonNullProfile.estimatedBpm!! - 120) <= 4)
        assertEquals("rhythmic_music", nonNullProfile.contentKind)

        val report = nonNullProfile.toPromptReport("MusicPlayer", null, "[0:00] La la la")
        assertTrue("120 BPM" in report || "${nonNullProfile.estimatedBpm} BPM" in report)
        assertTrue("A4" in report)
        assertTrue("La la la" in report)
    }

    @Test
    fun handlesNearSilenceWithoutFalseTempo() {
        val sr = 16_000
        val silentSamples = ShortArray(sr * 3) { 0 }
        val profile = PlaybackAudioAnalyzer.analyzeSamples(silentSamples, sr)
        assertNotNull(profile)
        val nonNullProfile = profile!!
        assertEquals(0, nonNullProfile.activePercent)
        assertNull(nonNullProfile.estimatedBpm)
        assertEquals("near_silence", nonNullProfile.contentKind)
    }

    @Test
    fun analyzeWavFileSkipsLongLeadingSetupSilenceToFindActiveAudioWindow() {
        val dir = java.nio.file.Files.createTempDirectory("wav-lead-silence").toFile()
        try {
            val store = PlaybackRecordingStore(dir)
            val sr = PCM_SAMPLE_RATE
            val block = sr / 5
            store.begin("com.chaoxing.mobile").apply {
                // 100 seconds of setup silence (> 90s MAX_ANALYZE_SECONDS!) followed by 6 seconds of A4 120 BPM music.
                val silentBlock = ShortArray(block) { 0 }
                repeat(100 * 5) { append(silentBlock, silentBlock.size) }
                for (step in 0 until 6 * 5) {
                    val activeBlock = ShortArray(block) { j ->
                        val sampleIdx = step * block + j
                        val t = sampleIdx.toDouble() / sr
                        val env = if ((t * 2.0) % 1.0 < 0.25) 1.0 else 0.2
                        (sin(2.0 * PI * 440.0 * t) * env * 16_000.0).toInt().toShort()
                    }
                    append(activeBlock, activeBlock.size)
                }
                finish(interrupted = false)
            }
            val rec = store.list().single()
            val profile = PlaybackAudioAnalyzer.analyzeWavFile(rec.file, sr)
            assertNotNull(profile)
            val p = profile!!
            assertTrue("Expected total duration ~106s, got ${p.durationSeconds}", abs(p.durationSeconds - 106.0) < 1.0)
            assertTrue("Expected active RMS > -25 dBFS, got ${p.rmsDbfs}", p.rmsDbfs > -25.0)
            assertEquals("A4", p.dominantNote)
            assertTrue("Expected whole-file activePercent in 4..8%, got ${p.activePercent}", p.activePercent in 4..8)
        } finally {
            dir.deleteRecursively()
        }
    }
}
