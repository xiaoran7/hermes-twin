package dev.hermeskotlin.android.audio

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.profiles.ProfileStore
import dev.hermeskotlin.core.voice.AudioApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.RandomAccessFile
import java.util.UUID

internal enum class CapturePhase { Loading, Idle, Starting, Recording, Saving }
internal enum class CaptureIssue { PermissionDenied, CaptureFailed, SaveFailed, ExportFailed }
internal enum class TranscriptIssue { NoGateway, GatewayFailed, NoSpeech }

internal data class CaptureState(
    val phase: CapturePhase = CapturePhase.Loading,
    val requestId: String? = null,
    val packageName: String? = null,
    val seconds: Long = 0,
    val recordings: List<PlaybackRecording> = emptyList(),
    val issue: CaptureIssue? = null,
)

internal data class TranscriptState(
    val recordingId: String,
    val busy: Boolean = true,
    val processedSeconds: Long = 0,
    val text: String? = null,
    val issue: TranscriptIssue? = null,
)

/** Owns recording status across activity recreation. Upload happens only after an explicit transcription request. */
internal class PlaybackCaptureController(
    private val context: Context,
    private val store: PlaybackRecordingStore,
    private val scope: CoroutineScope,
    private val audio: AudioApi,
    private val gateways: GatewayRepository,
    private val profiles: ProfileStore,
) {
    private val _state = MutableStateFlow(CaptureState())
    val state = _state.asStateFlow()
    private val _transcript = MutableStateFlow<TranscriptState?>(null)
    val transcript = _transcript.asStateFlow()
    private var checkpoint: TranscriptCheckpoint? = null

    init {
        scope.launch(Dispatchers.IO) {
            val recordings = store.list(recover = true)
            _state.value = CaptureState(phase = CapturePhase.Idle, recordings = recordings)
        }
    }

    fun start(packageName: String, consent: Intent) {
        val previous = _state.value
        if (previous.phase != CapturePhase.Idle) return
        val id = UUID.randomUUID().toString()
        _state.value = previous.copy(
            phase = CapturePhase.Starting,
            requestId = id,
            packageName = packageName,
            seconds = 0,
            issue = null,
        )
        try {
            ContextCompat.startForegroundService(context, PlaybackCaptureService.startIntent(context, id, packageName, consent))
        } catch (error: RuntimeException) {
            Log.w(TAG, "Could not start playback capture service", error)
            setIdle(id, previous.recordings, CaptureIssue.CaptureFailed)
        }
    }

    fun stop() {
        val id = state.value.requestId ?: return
        try {
            context.startService(PlaybackCaptureService.stopIntent(context, id))
        } catch (error: RuntimeException) {
            Log.w(TAG, "Could not send playback capture stop", error)
            notice(CaptureIssue.CaptureFailed)
        }
    }

    fun notice(issue: CaptureIssue) = _state.update { it.copy(issue = issue) }

    fun progress(id: String, phase: CapturePhase, seconds: Long = 0) {
        _state.update { if (it.requestId == id) it.copy(phase = phase, seconds = seconds) else it }
    }

    fun setIdle(id: String, recordings: List<PlaybackRecording>, issue: CaptureIssue?) {
        _state.update {
            if (it.requestId == id) CaptureState(phase = CapturePhase.Idle, recordings = recordings, issue = issue)
            else it
        }
    }

    fun transcribe(recording: PlaybackRecording) {
        if (_transcript.value?.busy == true || recording.silent) return
        val initial = TranscriptState(recording.id)
        _transcript.value = initial
        scope.launch(Dispatchers.IO) {
            try {
                val gateway = gateways.current()?.gatewayUrl
                if (gateway == null) {
                    _transcript.value = initial.copy(busy = false, issue = TranscriptIssue.NoGateway)
                    return@launch
                }
                val profile = profiles.get(gateway)
                val saved = checkpoint?.takeIf {
                    it.recordingId == recording.id && it.gateway == gateway && it.profile == profile
                } ?: TranscriptCheckpoint(recording.id, gateway, profile)
                checkpoint = saved
                val text = saved.text
                RandomAccessFile(recording.file, "r").use { input ->
                    input.seek(saved.nextByte)
                    _transcript.value = initial.copy(processedSeconds = elapsedSeconds(saved.nextByte))
                    while (true) {
                        val start = elapsedSeconds(input.filePointer)
                        val chunk = input.readPlaybackChunk() ?: break
                        when (val result = audio.transcribe(gateway, chunk, "audio/wav", profile)) {
                            is ApiResult.Success -> if (result.value.isNotBlank()) {
                                if (text.isNotEmpty()) text.append("\n\n")
                                text.append("[")
                                    .append(start / 60)
                                    .append(":")
                                    .append((start % 60).toString().padStart(2, '0'))
                                    .append("] ")
                                    .append(result.value)
                            }
                            else -> {
                                _transcript.value = initial.copy(
                                    busy = false,
                                    processedSeconds = elapsedSeconds(saved.nextByte),
                                    issue = TranscriptIssue.GatewayFailed,
                                )
                                return@launch
                            }
                        }
                        saved.nextByte = input.filePointer
                        _transcript.value = initial.copy(processedSeconds = elapsedSeconds(saved.nextByte))
                    }
                }
                checkpoint = null
                _transcript.value = if (text.isNotEmpty()) initial.copy(busy = false, text = text.toString())
                else initial.copy(busy = false, issue = TranscriptIssue.NoSpeech)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(TAG, "Playback transcription failed", error)
                _transcript.value = initial.copy(busy = false, issue = TranscriptIssue.GatewayFailed)
            }
        }
    }

    private fun elapsedSeconds(position: Long) = (position - WAV_HEADER_SIZE) / PCM_BYTES_PER_SECOND

    private data class TranscriptCheckpoint(
        val recordingId: String,
        val gateway: GatewayUrl,
        val profile: String?,
        var nextByte: Long = WAV_HEADER_SIZE,
        val text: StringBuilder = StringBuilder(),
    )

    companion object {
        private const val TAG = "PlaybackCapture"
    }
}
