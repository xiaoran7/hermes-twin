package dev.hermeskotlin.android.audio

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.composeunstyled.Text
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.android.R
import dev.hermeskotlin.android.shizuku.ShizukuDeviceHelper
import dev.hermeskotlin.core.chat.ChatLinks
import dev.hermeskotlin.core.chat.ComposeDraft
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.heading
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.surface2
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.phonecontrol.PlaybackCaptureContent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

internal class PlaybackCapturePanel(
    private val controller: PlaybackCaptureController,
    private val chats: ChatLinks,
) : PlaybackCaptureContent {
    @Composable
    override fun Content() {
        val state by controller.state.collectAsState()
        val transcript by controller.transcript.collectAsState()
        val analysis by controller.analysis.collectAsState()
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        var selectedPackage by rememberSaveable { mutableStateOf<String?>(null) }
        var pendingPackage by rememberSaveable { mutableStateOf<String?>(null) }
        var nowPlaying by remember { mutableStateOf<ActiveMediaTrack?>(null) }
        val newestId = state.recordings.firstOrNull()?.id
        var selectedRecording by rememberSaveable(newestId) { mutableStateOf(newestId) }
        val recording = state.recordings.firstOrNull { it.id == selectedRecording } ?: state.recordings.firstOrNull()

        LaunchedEffect(state.phase, state.recordings.size, selectedPackage) {
            if (state.phase == CapturePhase.Idle) {
                nowPlaying = withContext(Dispatchers.IO) {
                    NowPlayingReader(context).snapshot().primary
                }
            }
        }

        LaunchedEffect(recording?.id, recording?.hasTranscript, state.phase) {
            if (recording != null && state.phase == CapturePhase.Idle) {
                controller.loadSavedTranscript(recording)
            }
        }

        val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val target = pendingPackage
            val permission = result.data
            pendingPackage = null
            if (result.resultCode == Activity.RESULT_OK && target != null && permission != null) {
                controller.start(target, permission)
            } else {
                controller.notice(CaptureIssue.PermissionDenied)
            }
        }
        fun askForCapture() {
            try {
                val manager = context.getSystemService(MediaProjectionManager::class.java)
                val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                } else {
                    manager.createScreenCaptureIntent()
                }
                consent.launch(intent)
            } catch (_: RuntimeException) {
                pendingPackage = null
                controller.notice(CaptureIssue.CaptureFailed)
            }
        }
        val recordAudio = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted && pendingPackage != null) {
                askForCapture()
            } else {
                pendingPackage = null
                controller.notice(CaptureIssue.PermissionDenied)
            }
        }

        Column(
            Modifier.fillMaxWidth().background(Theme[colors][surface2], RoundedCornerShape(Theme[radii][radiusMedium])).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(stringResource(R.string.playback_capture_title), style = Theme[typography][heading])
            val issue = state.issue
            if (issue != null) Detail(stringResource(issue.label()))
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                Detail(stringResource(R.string.playback_capture_older_android))
                return@Column
            }
            when (state.phase) {
                CapturePhase.Loading -> Detail(stringResource(R.string.playback_capture_loading))
                CapturePhase.Idle -> {
                    Detail(stringResource(R.string.playback_capture_help))
                    val activeTrack = nowPlaying
                    if (activeTrack != null) {
                        Detail(stringResource(R.string.playback_capture_now_playing, activeTrack.displaySummary()))
                        if (selectedPackage != activeTrack.packageName) {
                            Button(
                                text = stringResource(R.string.playback_capture_use_playing_app),
                                onClick = { selectedPackage = activeTrack.packageName },
                                variant = ButtonVariant.Ghost,
                                modifier = Modifier.fillMaxWidth(),
                                enabled = pendingPackage == null,
                            )
                        }
                    }
                    val label = remember(selectedPackage) { selectedPackage?.let(context::appLabel) }
                    Button(
                        text = label ?: stringResource(R.string.playback_capture_choose),
                        onClick = {
                            scope.launch {
                                val apps = withContext(Dispatchers.IO) {
                                    ShizukuDeviceHelper(context).listLaunchableApps().filter { it.packageName != context.packageName }
                                }
                                AlertDialog.Builder(context)
                                    .setTitle(R.string.playback_capture_choose)
                                    .setItems(apps.map { it.label }.toTypedArray()) { _, which ->
                                        selectedPackage = apps[which].packageName
                                    }
                                    .setNegativeButton(android.R.string.cancel, null)
                                    .show()
                            }
                        },
                        variant = ButtonVariant.Secondary,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = pendingPackage == null,
                    )
                    Button(
                        text = stringResource(R.string.playback_capture_start),
                        enabled = selectedPackage != null && pendingPackage == null,
                        onClick = {
                            pendingPackage = selectedPackage
                            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                                askForCapture()
                            } else {
                                recordAudio.launch(Manifest.permission.RECORD_AUDIO)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                CapturePhase.Starting -> {
                    Detail(stringResource(R.string.playback_capture_starting))
                    Button(
                        text = stringResource(R.string.playback_capture_stop),
                        onClick = controller::stop,
                        variant = ButtonVariant.Secondary,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                CapturePhase.Recording -> {
                    val target = state.packageName.orEmpty()
                    val signalHint = stringResource(
                        if (state.hasSignal) R.string.playback_capture_signal_detected
                        else R.string.playback_capture_signal_waiting,
                    )
                    Detail(
                        stringResource(
                            R.string.playback_capture_recording,
                            context.appLabel(target),
                            DateUtils.formatElapsedTime(state.seconds),
                            signalHint,
                        ),
                    )
                    Button(
                        text = stringResource(R.string.playback_capture_open_app),
                        onClick = {
                            try {
                                val intent = context.packageManager.getLaunchIntentForPackage(target)
                                if (intent != null) context.startActivity(intent) else controller.notice(CaptureIssue.CaptureFailed)
                            } catch (_: RuntimeException) {
                                controller.notice(CaptureIssue.CaptureFailed)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        text = stringResource(R.string.playback_capture_stop),
                        onClick = controller::stop,
                        variant = ButtonVariant.Danger,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                CapturePhase.Saving -> Detail(stringResource(R.string.playback_capture_saving))
            }
            if (recording != null && state.phase == CapturePhase.Idle) {
                if (state.recordings.size > 1) {
                    Button(
                        text = stringResource(R.string.playback_capture_library, state.recordings.size),
                        onClick = {
                            AlertDialog.Builder(context)
                                .setTitle(R.string.playback_capture_library_title)
                                .setItems(state.recordings.map { context.recordingLabel(it) }.toTypedArray()) { _, which ->
                                    selectedRecording = state.recordings[which].id
                                }
                                .setNegativeButton(android.R.string.cancel, null)
                                .show()
                        },
                        variant = ButtonVariant.Ghost,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                RecordingActions(
                    recording = recording,
                    transcript = transcript?.takeIf { it.recordingId == recording.id },
                    analysis = analysis?.takeIf { it.recordingId == recording.id },
                    matchingNowPlaying = nowPlaying?.takeIf { it.packageName == recording.packageName },
                    busy = transcript?.busy == true,
                )
            }
        }
    }

    @Composable
    private fun RecordingActions(
        recording: PlaybackRecording,
        transcript: TranscriptState?,
        analysis: AnalysisState?,
        matchingNowPlaying: ActiveMediaTrack?,
        busy: Boolean,
    ) {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val currentRecording by rememberUpdatedState(recording)
        val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { uri ->
            if (uri != null) {
                val targetFile = currentRecording.file
                scope.launch {
                    val saved = withContext(Dispatchers.IO) {
                        runCatching {
                            checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { output ->
                                targetFile.inputStream().use { it.copyTo(output) }
                            }
                        }.isSuccess
                    }
                    if (!saved) controller.notice(CaptureIssue.ExportFailed)
                }
            }
        }
        var player by remember(recording.id) { mutableStateOf<MediaPlayer?>(null) }
        fun stopPlayer() {
            player?.release()
            player = null
        }
        DisposableEffect(recording.id) { onDispose { stopPlayer() } }

        Detail(context.recordingLabel(recording))
        if (recording.interrupted) Detail(stringResource(R.string.playback_capture_interrupted))
        if (recording.silent) Detail(stringResource(R.string.playback_capture_silent))
        Button(
            text = stringResource(if (player == null) R.string.playback_capture_play else R.string.playback_capture_stop_play),
            onClick = {
                if (player != null) {
                    stopPlayer()
                } else {
                    try {
                        val created = MediaPlayer()
                        player = created
                        created.setDataSource(recording.file.absolutePath)
                        created.setOnPreparedListener { if (player === it) it.start() }
                        created.setOnCompletionListener { if (player === it) stopPlayer() }
                        created.setOnErrorListener { source, _, _ ->
                            if (player === source) stopPlayer()
                            controller.notice(CaptureIssue.CaptureFailed)
                            true
                        }
                        created.prepareAsync()
                    } catch (_: Exception) {
                        stopPlayer()
                        controller.notice(CaptureIssue.CaptureFailed)
                    }
                }
            },
            variant = ButtonVariant.Secondary,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            text = stringResource(R.string.playback_capture_export),
            onClick = { export.launch("Hermes-Twin-${recording.createdAt}.wav") },
            variant = ButtonVariant.Secondary,
            modifier = Modifier.fillMaxWidth(),
        )

        val isCurrentBusy = transcript?.busy == true
        val hasCompletedTranscript = transcript?.text != null && !transcript.partial
        if (isCurrentBusy) {
            Detail(
                stringResource(
                    R.string.playback_capture_transcribing,
                    DateUtils.formatElapsedTime(transcript.processedSeconds),
                    DateUtils.formatElapsedTime(recording.durationSeconds),
                ),
            )
            Button(
                text = stringResource(R.string.playback_capture_cancel_transcribe),
                onClick = controller::cancelTranscription,
                variant = ButtonVariant.Secondary,
                modifier = Modifier.fillMaxWidth(),
            )
        } else if (hasCompletedTranscript) {
            val draft = stringResource(R.string.playback_capture_chat_draft, context.appLabel(recording.packageName), transcript.text)
            Button(
                text = stringResource(R.string.playback_capture_chat),
                onClick = { chats.newChat(ComposeDraft(text = draft)) },
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                text = stringResource(R.string.playback_capture_retranscribe),
                enabled = !busy && !recording.silent,
                onClick = { controller.transcribe(recording, forceRestart = true) },
                variant = ButtonVariant.Ghost,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            val actionLabel = if (transcript?.resumable == true) {
                R.string.playback_capture_resume_transcribe
            } else {
                R.string.playback_capture_transcribe
            }
            Button(
                text = stringResource(actionLabel),
                enabled = !busy && !recording.silent,
                onClick = { controller.transcribe(recording) },
                modifier = Modifier.fillMaxWidth(),
            )
        }

        transcript?.issue?.let { Detail(stringResource(it.label())) }
        transcript?.text?.let { text ->
            if (transcript.partial) {
                Detail(stringResource(R.string.playback_capture_partial_transcript))
                if (!isCurrentBusy) {
                    val draft = stringResource(R.string.playback_capture_chat_draft, context.appLabel(recording.packageName), text)
                    Button(
                        text = stringResource(R.string.playback_capture_chat),
                        onClick = { chats.newChat(ComposeDraft(text = draft)) },
                        variant = ButtonVariant.Secondary,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            Text(text, style = Theme[typography][bodySmall])
        }

        if (analysis?.busy == true) {
            Detail(stringResource(R.string.playback_capture_analyzing_audio))
        } else if (analysis?.profile != null) {
            val appName = context.appLabel(recording.packageName)
            Detail(analysis.profile.summaryLine())
            val audioDraft = stringResource(
                R.string.playback_capture_chat_audio_draft,
                appName,
                analysis.profile.toPromptReport(appName, matchingNowPlaying, transcript?.text),
            )
            Button(
                text = stringResource(R.string.playback_capture_chat_audio),
                onClick = { chats.newChat(ComposeDraft(text = audioDraft)) },
                variant = ButtonVariant.Secondary,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            Button(
                text = stringResource(R.string.playback_capture_analyze_audio),
                enabled = !recording.silent,
                onClick = { controller.analyzeAudio(recording) },
                variant = ButtonVariant.Secondary,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (analysis?.failed == true) {
            Detail(stringResource(R.string.playback_capture_analyze_failed))
        }

        Button(
            text = stringResource(R.string.playback_capture_delete),
            enabled = !busy,
            onClick = {
                AlertDialog.Builder(context)
                    .setTitle(R.string.playback_capture_delete_title)
                    .setMessage(context.recordingLabel(recording))
                    .setPositiveButton(R.string.playback_capture_delete_confirm) { _, _ ->
                        stopPlayer()
                        controller.deleteRecording(recording)
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            },
            variant = ButtonVariant.Ghost,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun Detail(text: String) = Text(text, style = Theme[typography][bodySmall], color = Theme[colors][textTertiary])

@Suppress("DEPRECATION")
private fun Context.appLabel(packageName: String): String = runCatching {
    packageManager.getApplicationLabel(packageManager.getApplicationInfo(packageName, 0)).toString()
}.getOrDefault(packageName)

private fun Context.recordingLabel(recording: PlaybackRecording): String {
    val base = getString(
        R.string.playback_capture_recording_summary,
        appLabel(recording.packageName),
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(recording.createdAt)),
        DateUtils.formatElapsedTime(recording.durationSeconds),
        Formatter.formatShortFileSize(this, recording.sizeBytes),
    )
    return if (recording.hasTranscript) getString(R.string.playback_capture_recording_transcribed, base) else base
}

private fun CaptureIssue.label(): Int = when (this) {
    CaptureIssue.PermissionDenied -> R.string.playback_capture_permission_denied
    CaptureIssue.CaptureFailed -> R.string.playback_capture_failed
    CaptureIssue.SaveFailed -> R.string.playback_capture_save_failed
    CaptureIssue.ExportFailed -> R.string.playback_capture_export_failed
    CaptureIssue.DeleteFailed -> R.string.playback_capture_delete_failed
}

private fun TranscriptIssue.label(): Int = when (this) {
    TranscriptIssue.NoGateway -> R.string.playback_capture_no_gateway
    TranscriptIssue.GatewayFailed -> R.string.playback_capture_transcribe_failed
    TranscriptIssue.NoSpeech -> R.string.playback_capture_no_speech
    TranscriptIssue.Cancelled -> R.string.playback_capture_transcribe_cancelled
}
