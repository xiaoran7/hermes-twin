package dev.hermeskotlin.android.audio

import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

internal data class AudioAcousticProfile(
    val durationSeconds: Double,
    val activePercent: Int,
    val rmsDbfs: Double,
    val peakDbfs: Double,
    val dynamicRangeDb: Double,
    val estimatedBpm: Int?,
    val beatRegularity: Double,
    val tonalCenter: String?,
    val dominantNote: String?,
    val dominantHz: Int?,
    val bassPercent: Int,
    val midPercent: Int,
    val treblePercent: Int,
    val brightnessHz: Int,
    val contentKind: String,
) {
    fun summaryLine(): String = buildString {
        estimatedBpm?.let {
            append(it).append(" BPM · ")
        }
        tonalCenter?.let {
            append(it)
            dominantNote?.let { note -> append(" (").append(note).append(")") }
            append(" · ")
        }
        append(String.format(Locale.US, "RMS %.1f dBFS · Low %d%% / Mid %d%% / High %d%%", rmsDbfs, bassPercent, midPercent, treblePercent))
    }

    fun toPromptReport(appLabel: String, nowPlaying: ActiveMediaTrack?, transcript: String?): String = buildString {
        appendLine("## Audio & Music Perception Report ($appLabel)")
        if (nowPlaying != null) {
            append("- Active MediaSession: ").append(nowPlaying.displaySummary())
            append(" [").append(nowPlaying.state).append("]")
            nowPlaying.album?.let { append(" · Album: ").append(it) }
            nowPlaying.genre?.let { append(" · Genre: ").append(it) }
            appendLine()
        }
        appendLine(
            String.format(
                Locale.US,
                "- Duration & Activity: %.1f s (%d%% active signal), Loudness %.1f dBFS RMS (Peak %.1f dBFS, Dynamic Contrast %.1f dB)",
                durationSeconds,
                activePercent,
                rmsDbfs,
                peakDbfs,
                dynamicRangeDb,
            ),
        )
        val tempoText = if (estimatedBpm != null) {
            String.format(Locale.US, "%d BPM (pulse regularity %.2f)", estimatedBpm, beatRegularity)
        } else {
            "Free-time / speech-like (no steady musical pulse)"
        }
        appendLine("- Tempo & Rhythm: $tempoText")
        val pitchText = buildString {
            append(tonalCenter ?: "Uncertain key")
            if (dominantNote != null && dominantHz != null) {
                append(" · Dominant pitch ").append(dominantNote).append(" (~").append(dominantHz).append(" Hz)")
            }
        }
        appendLine("- Pitch & Harmony: $pitchText")
        appendLine("- Spectral Balance: Low (<250 Hz) $bassPercent% · Mid (250-2000 Hz) $midPercent% · High (>2000 Hz) $treblePercent% · Spectral Centroid ~${brightnessHz} Hz · Profile: $contentKind")
        if (!transcript.isNullOrBlank()) {
            appendLine()
            appendLine("## Transcribed Vocals / Speech")
            appendLine(transcript.trim())
        }
    }
}

/**
 * Deterministic pure-Kotlin DSP extractor for 16-bit mono PCM WAV captures.
 * Computes tempo (BPM), Krumhansl-Schmuckler tonal center, dominant musical note,
 * 3-band spectral balance, and loudness dynamics so any LLM can reason over music
 * and non-speech audio without hallucinating when raw audio tokens are unavailable.
 */
internal object PlaybackAudioAnalyzer {

    private const val MAX_ANALYZE_SECONDS = 90
    private const val HOP_SAMPLES = PCM_SAMPLE_RATE / 50 // 20 ms (50 Hz envelope)
    private const val FRAME_SAMPLES = 1024 // 64 ms at 16 kHz
    private val NOTE_NAMES = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")

    // Krumhansl-Kessler key profiles for C major / C minor rotated across 12 pitch classes.
    private val MAJOR_PROFILE = doubleArrayOf(6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88)
    private val MINOR_PROFILE = doubleArrayOf(6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17)

    fun analyzeWavFile(file: File, sampleRate: Int = PCM_SAMPLE_RATE): AudioAcousticProfile? {
        val totalPcmBytes = ((file.length() - WAV_HEADER_SIZE).coerceAtLeast(0L) / 2L) * 2L
        if (totalPcmBytes < sampleRate) return null // Need at least 0.5 s of 16-bit PCM.
        val maxBytes = (sampleRate.toLong() * 2L * MAX_ANALYZE_SECONDS).coerceAtMost(totalPcmBytes).toInt()
        val raw = ByteArray(maxBytes)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(WAV_HEADER_SIZE)
            raf.readFully(raw)
        }
        val samples = ShortArray(maxBytes / 2)
        for (i in samples.indices) {
            val lo = raw[i * 2].toInt() and 0xff
            val hi = raw[i * 2 + 1].toInt() shl 8
            samples[i] = (lo or hi).toShort()
        }
        return analyzeSamples(samples, sampleRate, totalDurationSeconds = totalPcmBytes.toDouble() / (sampleRate * 2.0))
    }

    fun analyzeSamples(
        samples: ShortArray,
        sampleRate: Int = PCM_SAMPLE_RATE,
        totalDurationSeconds: Double = samples.size.toDouble() / sampleRate.toDouble(),
    ): AudioAcousticProfile? {
        if (samples.size < sampleRate / 2 || sampleRate <= 0) return null

        var sumSq = 0.0
        var peakAbs = 1
        val hop = (sampleRate / 50).coerceAtLeast(64)
        val numHops = samples.size / hop
        if (numHops < 10) return null

        val hopRms = DoubleArray(numHops)
        var activeHops = 0
        val activeDbList = ArrayList<Double>(numHops)

        for (h in 0 until numHops) {
            val base = h * hop
            var localSq = 0.0
            for (i in 0 until hop) {
                val s = samples[base + i].toInt()
                val a = abs(s)
                if (a > peakAbs) peakAbs = a
                val norm = s / 32768.0
                localSq += norm * norm
            }
            sumSq += localSq
            val r = sqrt(localSq / hop)
            hopRms[h] = r
            if (r > 0.0025) { // ~ -52 dBFS
                activeHops++
                activeDbList.add(20.0 * log10(r.coerceAtLeast(1e-6)))
            }
        }

        val overallRms = sqrt(sumSq / (numHops * hop))
        val rmsDbfs = (20.0 * log10(overallRms.coerceAtLeast(1e-5))).coerceIn(-90.0, 0.0)
        val peakDbfs = (20.0 * log10((peakAbs / 32768.0).coerceAtLeast(1e-5))).coerceIn(-90.0, 0.0)
        val dynamicRangeDb = if (activeDbList.size >= 4) {
            activeDbList.sort()
            val p90 = activeDbList[(activeDbList.size * 0.90).toInt().coerceIn(0, activeDbList.lastIndex)]
            val p10 = activeDbList[(activeDbList.size * 0.10).toInt().coerceIn(0, activeDbList.lastIndex)]
            (p90 - p10).coerceAtLeast(0.0)
        } else {
            (peakDbfs - rmsDbfs).coerceAtLeast(0.0)
        }
        val activePercent = ((activeHops * 100.0) / numHops).roundToInt().coerceIn(0, 100)

        val (bpm, regularity) = estimateTempo(hopRms, envelopeHz = sampleRate.toDouble() / hop)
        val spectral = analyzeSpectrumAndPitch(samples, sampleRate, hopRms, hop)

        val contentKind = when {
            activePercent < 5 -> "near_silence"
            bpm != null && regularity >= 0.32 -> "rhythmic_music"
            spectral.tonality >= 0.55 -> "tonal_melody"
            spectral.midPercent >= 58 && dynamicRangeDb >= 8.0 -> "speech_or_vocals"
            else -> "mixed_audio"
        }

        return AudioAcousticProfile(
            durationSeconds = totalDurationSeconds,
            activePercent = activePercent,
            rmsDbfs = rmsDbfs,
            peakDbfs = peakDbfs,
            dynamicRangeDb = dynamicRangeDb,
            estimatedBpm = bpm,
            beatRegularity = regularity,
            tonalCenter = spectral.tonalCenter,
            dominantNote = spectral.dominantNote,
            dominantHz = spectral.dominantHz,
            bassPercent = spectral.bassPercent,
            midPercent = spectral.midPercent,
            treblePercent = spectral.treblePercent,
            brightnessHz = spectral.centroidHz,
            contentKind = contentKind,
        )
    }

    private fun estimateTempo(hopRms: DoubleArray, envelopeHz: Double): Pair<Int?, Double> {
        if (hopRms.size < (envelopeHz * 3).toInt()) return null to 0.0
        val onset = DoubleArray(hopRms.size)
        var mean = 0.0
        for (i in 1 until hopRms.size) {
            val diff = (hopRms[i] - hopRms[i - 1]).coerceAtLeast(0.0)
            onset[i] = diff
            mean += diff
        }
        mean /= hopRms.size
        var energy = 0.0
        for (i in onset.indices) {
            onset[i] = (onset[i] - mean).coerceAtLeast(0.0)
            energy += onset[i] * onset[i]
        }
        if (energy <= 1e-12) return null to 0.0

        val minLag = (envelopeHz * 60.0 / 190.0).roundToInt().coerceAtLeast(2)
        val maxLag = (envelopeHz * 60.0 / 60.0).roundToInt().coerceAtMost(onset.size / 2)
        if (minLag >= maxLag) return null to 0.0

        var bestLag = minLag
        var bestScore = 0.0
        for (lag in minLag..maxLag) {
            var corr = 0.0
            for (i in 0 until onset.size - lag) {
                corr += onset[i] * onset[i + lag]
            }
            val norm = corr / energy
            // Mild perceptual preference toward 80..155 BPM to avoid half/double-tempo octave flips.
            val candidateBpm = 60.0 * envelopeHz / lag
            val weight = if (candidateBpm in 78.0..158.0) 1.08 else 0.95
            val weighted = norm * weight
            if (weighted > bestScore) {
                bestScore = weighted
                bestLag = lag
            }
        }
        val rawRegularity = (bestScore / 1.08).coerceIn(0.0, 1.0)
        if (rawRegularity < 0.22) return null to rawRegularity
        val bpm = (60.0 * envelopeHz / bestLag).roundToInt().coerceIn(60, 190)
        return bpm to rawRegularity
    }

    private data class SpectralSummary(
        val tonalCenter: String?,
        val dominantNote: String?,
        val dominantHz: Int?,
        val bassPercent: Int,
        val midPercent: Int,
        val treblePercent: Int,
        val centroidHz: Int,
        val tonality: Double,
    )

    private fun analyzeSpectrumAndPitch(
        samples: ShortArray,
        sampleRate: Int,
        hopRms: DoubleArray,
        hop: Int,
    ): SpectralSummary {
        val frameSize = FRAME_SAMPLES
        if (samples.size < frameSize) {
            return SpectralSummary(null, null, null, 33, 34, 33, 1000, 0.0)
        }
        // Pick up to 24 loud frames spread across the recording for fast, representative spectral analysis.
        val candidateStarts = ArrayList<Pair<Int, Double>>()
        val stepHops = ((hopRms.size / 48).coerceAtLeast(1))
        var h = 0
        while (h < hopRms.size) {
            val startSample = h * hop
            if (startSample + frameSize <= samples.size && hopRms[h] > 0.003) {
                candidateStarts.add(startSample to hopRms[h])
            }
            h += stepHops
        }
        if (candidateStarts.isEmpty()) {
            return SpectralSummary(null, null, null, 34, 33, 33, 0, 0.0)
        }
        candidateStarts.sortByDescending { it.second }
        val selected = candidateStarts.take(24)

        val window = DoubleArray(frameSize) { i -> 0.5 * (1.0 - cos(2.0 * PI * i / (frameSize - 1))) }
        val halfBins = frameSize / 2
        val binHz = sampleRate.toDouble() / frameSize
        val avgMag = DoubleArray(halfBins)

        // Precompute cosine/sine tables for exact 512-bin real DFT across <=24 frames (~24 * 512 * 1024 ops -> ~12M mul-adds, ~15ms on JVM/ART).
        val frameBuf = DoubleArray(frameSize)
        for ((start, _) in selected) {
            for (n in 0 until frameSize) {
                frameBuf[n] = (samples[start + n] / 32768.0) * window[n]
            }
            for (k in 1 until halfBins) {
                val omega = 2.0 * PI * k / frameSize
                val coeff = 2.0 * cos(omega)
                var s1 = 0.0
                var s2 = 0.0
                for (n in 0 until frameSize) {
                    val s0 = frameBuf[n] + coeff * s1 - s2
                    s2 = s1
                    s1 = s0
                }
                val real = s1 - s2 * cos(omega)
                val imag = s2 * sin(omega)
                avgMag[k] += sqrt(real * real + imag * imag)
            }
        }

        var bassEnergy = 0.0
        var midEnergy = 0.0
        var trebleEnergy = 0.0
        var weightedFreq = 0.0
        var totalMag = 0.0
        val chroma = DoubleArray(12)
        var bestMusicalBin = 0
        var bestMusicalMag = 0.0

        for (k in 1 until halfBins) {
            val freq = k * binHz
            val mag = avgMag[k] / selected.size
            val power = mag * mag
            totalMag += mag
            weightedFreq += freq * mag
            when {
                freq < 250.0 -> bassEnergy += power
                freq <= 2000.0 -> midEnergy += power
                freq <= 7500.0 -> trebleEnergy += power
            }
            if (freq in 65.0..1600.0) {
                if (mag > bestMusicalMag) {
                    bestMusicalMag = mag
                    bestMusicalBin = k
                }
                val midi = (69.0 + 12.0 * (ln(freq / 440.0) / ln(2.0))).roundToInt()
                val pc = ((midi % 12) + 12) % 12
                chroma[pc] += mag
            }
        }

        val totalBand = (bassEnergy + midEnergy + trebleEnergy).coerceAtLeast(1e-12)
        val bassPct = ((bassEnergy * 100.0) / totalBand).roundToInt().coerceIn(0, 100)
        val midPct = ((midEnergy * 100.0) / totalBand).roundToInt().coerceIn(0, 100)
        val treblePct = (100 - bassPct - midPct).coerceIn(0, 100)
        val centroid = if (totalMag > 1e-9) (weightedFreq / totalMag).roundToInt() else 0

        val (tonalCenter, keyCorr) = estimateKey(chroma)
        val (domNote, domHz) = if (bestMusicalBin > 0 && bestMusicalMag > 1e-4) {
            val hz = (bestMusicalBin * binHz).roundToInt()
            val midi = (69.0 + 12.0 * (ln((bestMusicalBin * binHz) / 440.0) / ln(2.0))).roundToInt()
            val pc = ((midi % 12) + 12) % 12
            val octave = (midi / 12) - 1
            "${NOTE_NAMES[pc]}$octave" to hz
        } else {
            null to null
        }

        return SpectralSummary(
            tonalCenter = tonalCenter.takeIf { keyCorr >= 0.40 },
            dominantNote = domNote,
            dominantHz = domHz,
            bassPercent = bassPct,
            midPercent = midPct,
            treblePercent = treblePct,
            centroidHz = centroid,
            tonality = keyCorr,
        )
    }

    private fun estimateKey(chroma: DoubleArray): Pair<String, Double> {
        val chromaMean = chroma.average()
        var chromaVar = 0.0
        for (v in chroma) chromaVar += (v - chromaMean).pow(2)
        if (chromaVar <= 1e-12) return "Unknown" to 0.0

        fun corrWith(profile: DoubleArray, shift: Int): Double {
            val pMean = profile.average()
            var pVar = 0.0
            var cov = 0.0
            for (i in 0 until 12) {
                val c = chroma[(i + shift) % 12] - chromaMean
                val p = profile[i] - pMean
                cov += c * p
                pVar += p * p
            }
            return cov / sqrt(chromaVar * pVar)
        }

        var bestName = "C major"
        var bestCorr = -1.0
        for (pc in 0 until 12) {
            val maj = corrWith(MAJOR_PROFILE, pc)
            if (maj > bestCorr) {
                bestCorr = maj
                bestName = "${NOTE_NAMES[pc]} major"
            }
            val min = corrWith(MINOR_PROFILE, pc)
            if (min > bestCorr) {
                bestCorr = min
                bestName = "${NOTE_NAMES[pc]} minor"
            }
        }
        return bestName to bestCorr.coerceIn(0.0, 1.0)
    }
}
