package dev.hermeskotlin.android.audio

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import dev.hermeskotlin.android.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import java.util.concurrent.atomic.AtomicReference

/** User-authorized, on-device recording independent of the gateway connection and activity lifecycle. */
class PlaybackCaptureService : Service() {
    private val controller: PlaybackCaptureController by inject()
    private val store: PlaybackRecordingStore by inject()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val stopReason = AtomicReference<StopReason?>(null)
    private var activeId: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getStringExtra(EXTRA_ID)
        if (intent?.action == ACTION_STOP) {
            if (id == activeId && id != null) stopReason.compareAndSet(null, StopReason.User)
            if (activeId == null) {
                if (id != null) controller.setIdle(id, controller.state.value.recordings, null)
                stopSelf()
            }
            return START_NOT_STICKY
        }
        if (activeId != null) return START_NOT_STICKY

        val packageName = intent?.getStringExtra(EXTRA_PACKAGE)
        val consent = intent?.let { IntentCompat.getParcelableExtra(it, EXTRA_CONSENT, Intent::class.java) }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || id == null || packageName == null || consent == null) {
            if (id != null) controller.setIdle(id, controller.state.value.recordings, CaptureIssue.CaptureFailed)
            stopSelf()
            return START_NOT_STICKY
        }
        if (controller.state.value.requestId != id) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(id), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } catch (error: RuntimeException) {
            Log.w(TAG, "Could not enter foreground for playback capture", error)
            controller.setIdle(id, controller.state.value.recordings, CaptureIssue.CaptureFailed)
            stopSelf()
            return START_NOT_STICKY
        }
        activeId = id
        stopReason.set(null)
        scope.launch {
            val (recordings, issue) = withContext(Dispatchers.IO) { record(id, packageName, consent) }
            activeId = null
            ServiceCompat.stopForeground(this@PlaybackCaptureService, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            controller.setIdle(id, recordings, issue)
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int) {
        handleForegroundTimeout(startId)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        handleForegroundTimeout(startId)
    }

    private fun handleForegroundTimeout(startId: Int) {
        Log.w(TAG, "Playback capture foreground service timed out; stopping")
        stopReason.compareAndSet(null, StopReason.Interrupted)
        if (activeId == null) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
        }
    }

    override fun onDestroy() {
        stopReason.compareAndSet(null, StopReason.Interrupted)
        scope.cancel()
        super.onDestroy()
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private suspend fun record(id: String, packageName: String, consent: Intent): Pair<List<PlaybackRecording>, CaptureIssue?> {
        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                stopReason.compareAndSet(null, StopReason.Interrupted)
            }
        }
        var projection: MediaProjection? = null
        var recorder: AudioRecord? = null
        var draft: WavDraft? = null
        var framesWritten = 0L
        var issue: CaptureIssue? = null
        try {
            val uid = appUid(packageName)
            check(checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
            val manager = getSystemService(MediaProjectionManager::class.java)
            projection = checkNotNull(manager.getMediaProjection(Activity.RESULT_OK, consent))
            projection.registerCallback(callback, Handler(Looper.getMainLooper()))
            val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUid(uid)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(PCM_SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()
            val samples = ShortArray(PCM_SAMPLE_RATE / 5)
            val minBuffer = AudioRecord.getMinBufferSize(PCM_SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            recorder = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(samples.size * 4, minBuffer))
                .setAudioPlaybackCaptureConfig(config)
                .build()
            check(recorder.state == AudioRecord.STATE_INITIALIZED)
            draft = store.begin(packageName)
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            controller.progress(id, CapturePhase.Recording, seconds = 0, hasSignal = false)
            var shownSeconds = 0L
            var reportedSignal = false
            while (stopReason.get() == null) {
                val count = recorder.read(samples, 0, samples.size, AudioRecord.READ_NON_BLOCKING)
                when {
                    count < 0 -> error("AudioRecord read failed ($count)")
                    count == 0 -> delay(20)
                    else -> {
                        if (stopReason.get() == StopReason.Interrupted) break
                        if ((framesWritten + count) * 2 > MAX_WAV_DATA) {
                            stopReason.compareAndSet(null, StopReason.Interrupted)
                            break
                        }
                        draft.append(samples, count)
                        framesWritten += count
                        val seconds = framesWritten / PCM_SAMPLE_RATE
                        val signalNow = draft.hasSignal
                        if (seconds != shownSeconds || signalNow != reportedSignal) {
                            shownSeconds = seconds
                            reportedSignal = signalNow
                            controller.progress(id, CapturePhase.Recording, seconds, signalNow)
                        }
                    }
                }
            }
        } catch (error: Exception) {
            Log.w(TAG, "Playback capture ended early", error)
            stopReason.compareAndSet(null, StopReason.Interrupted)
            issue = CaptureIssue.CaptureFailed
        } finally {
            controller.progress(id, CapturePhase.Saving, framesWritten / PCM_SAMPLE_RATE, draft?.hasSignal == true)
            recorder?.let {
                runCatching { it.stop() }
                runCatching { it.release() }
            }
            projection?.let {
                runCatching { it.unregisterCallback(callback) }
                runCatching { it.stop() }
            }
            try {
                draft?.finish(interrupted = stopReason.get() != StopReason.User)
            } catch (error: Exception) {
                Log.w(TAG, "Recording draft retained for recovery", error)
                issue = CaptureIssue.SaveFailed
            }
        }
        if (framesWritten == 0L && issue == null) issue = CaptureIssue.CaptureFailed
        return store.list() to issue
    }

    @Suppress("DEPRECATION")
    private fun appUid(packageName: String): Int {
        val uid = packageManager.getApplicationInfo(packageName, 0).uid
        check(uid >= Process.FIRST_APPLICATION_UID && uid != Process.myUid())
        check(packageManager.getPackagesForUid(uid)?.contains(packageName) == true)
        return uid
    }

    private fun notification(id: String): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.playback_capture_title), NotificationManager.IMPORTANCE_LOW),
        )
        val stop = PendingIntent.getService(this, NOTIFICATION_ID, stopIntent(this, id), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.playback_capture_title))
            .setContentText(getString(R.string.playback_capture_notification))
            .setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, getString(R.string.playback_capture_stop), stop)
            .build()
    }

    private enum class StopReason { User, Interrupted }

    companion object {
        private const val TAG = "PlaybackCapture"
        private const val NOTIFICATION_ID = 18404
        private const val CHANNEL_ID = "playback-capture"
        private const val ACTION_STOP = "dev.hermeskotlin.action.STOP_PLAYBACK_CAPTURE"
        private const val EXTRA_ID = "capture-id"
        private const val EXTRA_PACKAGE = "capture-package"
        private const val EXTRA_CONSENT = "capture-consent"

        internal fun startIntent(context: Context, id: String, packageName: String, consent: Intent): Intent =
            Intent(context, PlaybackCaptureService::class.java)
                .putExtra(EXTRA_ID, id)
                .putExtra(EXTRA_PACKAGE, packageName)
                .putExtra(EXTRA_CONSENT, consent)

        internal fun stopIntent(context: Context, id: String): Intent =
            Intent(context, PlaybackCaptureService::class.java).setAction(ACTION_STOP).putExtra(EXTRA_ID, id)
    }
}
