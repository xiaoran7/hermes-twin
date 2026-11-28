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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.RandomAccessFile
import java.util.UUID
import kotlin.coroutines.coroutineContext

internal enum class CapturePhase { Loading, Idle, Starting, Recording, Saving }
internal enum class CaptureIssue { PermissionDenied, CaptureFailed, SaveFailed, ExportFailed, DeleteFailed }
internal enum class TranscriptIssue { NoGateway, GatewayFailed, NoSpeech, Cancelled }

internal data class CaptureState(
    val phase: CapturePhase = CapturePhase.Loading,
    val requestId: String? = null,
    val packageName: String? = null,
    val seconds: Long = 0,
    val hasSignal: Boolean = false,
    val recordings: List<PlaybackRecording> = emptyList(),
    val issue: CaptureIssue? = null,
)

internal data class TranscriptState(
    val recordingId: String,
    val busy: Boolean = true,
    val processedSeconds: Long = 0,
    val text: String? = null,
    val partial: Boolean = false,
    val resumable: Boolean = false,
    val issue: TranscriptIssue? = null,
)

internal data class AnalysisState(
    val recordingId: String,
    val busy: Boolean = true,
    val profile: AudioAcousticProfile? = null,
    val failed: Boolean = false,
)

internal fun interface PlaybackCaptureStarter {
    fun start(id: String, packageName: String, consent: Intent)
}

internal fun interface PlaybackCaptureStopper {
    fun stop(id: String)
}

internal data class PlaybackGatewayTarget(
    val gateway: GatewayUrl,
    val profile: String?,
)

internal interface PlaybackTranscriber {
    suspend fun resolveTarget(): PlaybackGatewayTarget?
    suspend fun transcribe(target: PlaybackGatewayTarget, wavBytes: ByteArray): ApiResult<String>
}

private class GatewayPlaybackTranscriber(
    private val audio: AudioApi,
    private val gateways: GatewayRepository,
    private val profiles: ProfileStore,
) : PlaybackTranscriber {
    override suspend fun resolveTarget(): PlaybackGatewayTarget? {
        val gateway = gateways.current()?.gatewayUrl ?: return null
        return PlaybackGatewayTarget(gateway, profiles.get(gateway))
    }

    override suspend fun transcribe(target: PlaybackGatewayTarget, wavBytes: ByteArray): ApiResult<String> =
        audio.transcribe(target.gateway, wavBytes, "audio/wav", target.profile)
}

/** Owns recording status across activity recreation. Upload happens only after an explicit transcription request. */
internal class PlaybackCaptureController internal constructor(
    private val store: PlaybackRecordingStore,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val starter: PlaybackCaptureStarter,
    private val stopper: PlaybackCaptureStopper,
    private val transcriber: PlaybackTranscriber,
    private val logWarn: (String, Throwable) -> Unit = { message, error -> Log.w(TAG, message, error) },
) {
    constructor(
        context: Context,
        store: PlaybackRecordingStore,
        scope: CoroutineScope,
        audio: AudioApi,
        gateways: GatewayRepository,
        profiles: ProfileStore,
    ) : this(
        store = store,
        scope = scope,
        ioDispatcher = Dispatchers.IO,
        starter = PlaybackCaptureStarter { id, packageName, consent ->
            ContextCompat.startForegroundService(context, PlaybackCaptureService.startIntent(context, id, packageName, consent))
        },
        stopper = PlaybackCaptureStopper { id ->
            context.startService(PlaybackCaptureService.stopIntent(context, id))
        },
        transcriber = GatewayPlaybackTranscriber(audio, gateways, profiles),
    )

    private val _state = MutableStateFlow(CaptureState())
    val state = _state.asStateFlow()
    private val _transcript = MutableStateFlow<TranscriptState?>(null)
    val transcript = _transcript.asStateFlow()
    private val _analysis = MutableStateFlow<AnalysisState?>(null)
    val analysis = _analysis.asStateFlow()

    private val transcriptionLock = Any()
    private var checkpoint: TranscriptCheckpoint? = null
    private var transcriptionJob: Job? = null
    private var analysisJob: Job? = null
    private var activeRunToken: String? = null
    private var cancelRequestedToken: String? = null

    init {
        scope.launch(ioDispatcher) {
            val recordings = store.list(recover = true)
            _state.update { current ->
                if (current.phase == CapturePhase.Loading) {
                    CaptureState(phase = CapturePhase.Idle, recordings = recordings)
                } else {
                    current
                }
            }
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
            hasSignal = false,
            issue = null,
        )
        try {
            starter.start(id, packageName, consent)
        } catch (error: RuntimeException) {
            logWarn("Could not start playback capture service", error)
            setIdle(id, previous.recordings, CaptureIssue.CaptureFailed)
        }
    }

    fun stop() {
        val snapshot = state.value
        val id = snapshot.requestId ?: return
        if (snapshot.phase == CapturePhase.Starting) {
            setIdle(id, snapshot.recordings, null)
        }
        try {
            stopper.stop(id)
        } catch (error: RuntimeException) {
            logWarn("Could not send playback capture stop", error)
            if (snapshot.phase != CapturePhase.Starting) {
                notice(CaptureIssue.CaptureFailed)
            }
        }
    }

    fun notice(issue: CaptureIssue) = _state.update { it.copy(issue = issue) }

    fun progress(id: String, phase: CapturePhase, seconds: Long = 0, hasSignal: Boolean = false) {
        _state.update {
            if (it.requestId == id) it.copy(phase = phase, seconds = seconds, hasSignal = it.hasSignal || hasSignal)
            else it
        }
    }

    fun setIdle(id: String, recordings: List<PlaybackRecording>, issue: CaptureIssue?) {
        _state.update {
            if (it.requestId == id) CaptureState(phase = CapturePhase.Idle, recordings = recordings, issue = issue)
            else it
        }
    }

    fun loadSavedTranscript(recording: PlaybackRecording) {
        val restoredFromCheckpoint = synchronized(transcriptionLock) {
            if (transcriptionJob?.isActive == true) return
            val saved = checkpoint?.takeIf { it.recordingId == recording.id } ?: return@synchronized null
            val partialText = saved.text.toString().ifBlank { null }
            TranscriptState(
                recordingId = recording.id,
                busy = false,
                processedSeconds = elapsedSeconds(saved.nextByte),
                text = partialText,
                partial = partialText != null,
                resumable = saved.nextByte > WAV_HEADER_SIZE || saved.lastIssue != null,
                issue = saved.lastIssue,
            )
        }
        if (restoredFromCheckpoint != null) {
            _transcript.value = restoredFromCheckpoint
            return
        }
        val current = _transcript.value
        if (current?.recordingId == recording.id) return
        if (!recording.hasTranscript) return
        scope.launch(ioDispatcher) {
            val savedText = store.readTranscript(recording) ?: return@launch
            synchronized(transcriptionLock) {
                if (transcriptionJob?.isActive == true || checkpoint?.recordingId == recording.id) return@launch
                val existing = _transcript.value
                if (existing?.busy == true || existing?.recordingId == recording.id) return@launch
                _transcript.value = TranscriptState(
                    recordingId = recording.id,
                    busy = false,
                    processedSeconds = recording.durationSeconds,
                    text = savedText,
                    partial = false,
                    resumable = false,
                    issue = null,
                )
            }
        }
    }

    fun cancelTranscription() {
        val jobToCancel = synchronized(transcriptionLock) {
            val job = transcriptionJob
            if (job?.isActive == true) {
                cancelRequestedToken = activeRunToken
                job
            } else {
                null
            }
        }
        jobToCancel?.cancel()
    }

    fun deleteRecording(recording: PlaybackRecording) {
        if (_state.value.phase != CapturePhase.Idle) return
        val jobToCancel = synchronized(transcriptionLock) {
            if (checkpoint?.recordingId == recording.id) checkpoint = null
            val sameTranscript = _transcript.value?.recordingId == recording.id
            val job = if (sameTranscript && transcriptionJob?.isActive == true) {
                activeRunToken = null
                cancelRequestedToken = null
                transcriptionJob
            } else {
                null
            }
            if (sameTranscript) _transcript.value = null
            if (_analysis.value?.recordingId == recording.id) {
                analysisJob?.cancel()
                analysisJob = null
                _analysis.value = null
            }
            job
        }
        jobToCancel?.cancel()
        scope.launch(ioDispatcher) {
            val deleted = store.delete(recording)
            val refreshed = store.list()
            _state.update { current ->
                if (current.phase == CapturePhase.Idle) {
                    current.copy(
                        recordings = refreshed,
                        issue = if (deleted) null else CaptureIssue.DeleteFailed,
                    )
                } else {
                    current
                }
            }
        }
    }

    fun analyzeAudio(recording: PlaybackRecording) {
        if (recording.silent) return
        val jobToCancel = synchronized(transcriptionLock) {
            val current = _analysis.value
            if (current?.recordingId == recording.id && current.busy && analysisJob?.isActive == true) {
                return
            }
            val prevJob = analysisJob
            _analysis.value = AnalysisState(recordingId = recording.id, busy = true)
            analysisJob = scope.launch(ioDispatcher) {
                val profile = runCatching { PlaybackAudioAnalyzer.analyzeWavFile(recording.file) }
                    .onFailure { logWarn("Playback audio analysis failed", it) }
                    .getOrNull()
                synchronized(transcriptionLock) {
                    if (_analysis.value?.recordingId == recording.id) {
                        _analysis.value = AnalysisState(
                            recordingId = recording.id,
                            busy = false,
                            profile = profile,
                            failed = profile == null,
                        )
                    }
                }
            }
            prevJob
        }
        jobToCancel?.cancel()
    }

    fun transcribe(recording: PlaybackRecording, forceRestart: Boolean = false) {
        if (recording.silent) return
        val runToken = UUID.randomUUID().toString()
        val initial = TranscriptState(recording.id)
        synchronized(transcriptionLock) {
            if (transcriptionJob?.isActive == true) return
            if (forceRestart && checkpoint?.recordingId == recording.id) {
                checkpoint = null
            }
            activeRunToken = runToken
            cancelRequestedToken = null
            _transcript.value = initial
            transcriptionJob = scope.launch(ioDispatcher) {
                runTranscription(recording, runToken, initial)
            }
        }
    }

    private suspend fun runTranscription(
        recording: PlaybackRecording,
        runToken: String,
        initial: TranscriptState,
    ) {
        var activeCheckpoint: TranscriptCheckpoint? = null
        try {
            val target = transcriber.resolveTarget()
            if (target == null) {
                publishIfActive(runToken) { initial.copy(busy = false, issue = TranscriptIssue.NoGateway) }
                return
            }
            val saved = synchronized(transcriptionLock) {
                checkpoint?.takeIf {
                    it.recordingId == recording.id && it.target == target
                } ?: TranscriptCheckpoint(recording.id, target).also { checkpoint = it }
            }
            activeCheckpoint = saved
            val text = saved.text
            RandomAccessFile(recording.file, "r").use { input ->
                input.seek(saved.nextByte)
                publishIfActive(runToken) {
                    initial.copy(
                        processedSeconds = elapsedSeconds(saved.nextByte),
                        text = text.toString().ifBlank { null },
                        partial = text.isNotEmpty(),
                    )
                }
                while (true) {
                    coroutineContext.ensureActive()
                    val start = elapsedSeconds(input.filePointer)
                    val chunk = input.readPlaybackChunkInfo() ?: break
                    if (chunk.hasSpeech) {
                        when (val result = transcriber.transcribe(target, chunk.wav)) {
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
                                saved.lastIssue = TranscriptIssue.GatewayFailed
                                val partialText = text.toString().ifBlank { null }
                                publishIfActive(runToken) {
                                    initial.copy(
                                        busy = false,
                                        processedSeconds = elapsedSeconds(saved.nextByte),
                                        text = partialText,
                                        partial = partialText != null,
                                        resumable = true,
                                        issue = TranscriptIssue.GatewayFailed,
                                    )
                                }
                                return
                            }
                        }
                    }
                    saved.nextByte = input.filePointer
                    saved.lastIssue = null
                    publishIfActive(runToken) {
                        initial.copy(
                            processedSeconds = elapsedSeconds(saved.nextByte),
                            text = text.toString().ifBlank { null },
                            partial = text.isNotEmpty(),
                        )
                    }
                }
            }
            synchronized(transcriptionLock) {
                if (checkpoint === saved) checkpoint = null
            }
            val completedText = text.toString().trim()
            if (completedText.isNotEmpty()) {
                runCatching { store.saveTranscript(recording, completedText) }
                    .onFailure { logWarn("Could not persist playback transcript", it) }
                markHasTranscript(recording.id)
                publishIfActive(runToken) {
                    initial.copy(
                        busy = false,
                        processedSeconds = recording.durationSeconds,
                        text = completedText,
                        partial = false,
                        resumable = false,
                        issue = null,
                    )
                }
            } else {
                publishIfActive(runToken) {
                    initial.copy(
                        busy = false,
                        processedSeconds = recording.durationSeconds,
                        text = null,
                        partial = false,
                        resumable = false,
                        issue = TranscriptIssue.NoSpeech,
                    )
                }
            }
        } catch (error: CancellationException) {
            val userCancelled = synchronized(transcriptionLock) { cancelRequestedToken == runToken }
            if (userCancelled) {
                val saved = activeCheckpoint
                saved?.lastIssue = TranscriptIssue.Cancelled
                val partialText = saved?.text?.toString()?.ifBlank { null }
                val nextByte = saved?.nextByte ?: WAV_HEADER_SIZE
                publishIfActive(runToken) {
                    initial.copy(
                        busy = false,
                        processedSeconds = elapsedSeconds(nextByte),
                        text = partialText,
                        partial = partialText != null,
                        resumable = nextByte > WAV_HEADER_SIZE,
                        issue = TranscriptIssue.Cancelled,
                    )
                }
            }
            throw error
        } catch (error: Exception) {
            logWarn("Playback transcription failed", error)
            val saved = activeCheckpoint
            saved?.lastIssue = TranscriptIssue.GatewayFailed
            val partialText = saved?.text?.toString()?.ifBlank { null }
            val nextByte = saved?.nextByte ?: WAV_HEADER_SIZE
            publishIfActive(runToken) {
                initial.copy(
                    busy = false,
                    processedSeconds = elapsedSeconds(nextByte),
                    text = partialText,
                    partial = partialText != null,
                    resumable = true,
                    issue = TranscriptIssue.GatewayFailed,
                )
            }
        } finally {
            synchronized(transcriptionLock) {
                if (activeRunToken == runToken) {
                    activeRunToken = null
                    cancelRequestedToken = null
                    transcriptionJob = null
                }
            }
        }
    }

    private fun publishIfActive(runToken: String, build: () -> TranscriptState) {
        synchronized(transcriptionLock) {
            if (activeRunToken == runToken) {
                _transcript.value = build()
            }
        }
    }

    private fun markHasTranscript(recordingId: String) {
        _state.update { current ->
            current.copy(
                recordings = current.recordings.map { item ->
                    if (item.id == recordingId) item.copy(hasTranscript = true) else item
                },
            )
        }
    }

    private fun elapsedSeconds(position: Long) = (position - WAV_HEADER_SIZE).coerceAtLeast(0L) / PCM_BYTES_PER_SECOND

    private data class TranscriptCheckpoint(
        val recordingId: String,
        val target: PlaybackGatewayTarget,
        var nextByte: Long = WAV_HEADER_SIZE,
        var lastIssue: TranscriptIssue? = null,
        val text: StringBuilder = StringBuilder(),
    )

    companion object {
        private const val TAG = "PlaybackCapture"
    }
}
