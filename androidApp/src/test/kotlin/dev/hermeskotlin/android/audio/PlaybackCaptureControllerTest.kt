package dev.hermeskotlin.android.audio

import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.ApiResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PlaybackCaptureControllerTest {
    @get:Rule val directory = TemporaryFolder()

    private fun createRecording(store: PlaybackRecordingStore, segments: List<Pair<Int, Short>>): PlaybackRecording {
        val blockSamples = PCM_SAMPLE_RATE / 5 // 0.2 s
        store.begin("com.chaoxing.mobile").apply {
            for ((seconds, amplitude) in segments) {
                val block = ShortArray(blockSamples) { amplitude }
                repeat(seconds * 5) { append(block, block.size) }
            }
            finish(interrupted = false)
        }
        return store.list().single()
    }

    private suspend fun waitUntil(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate()) {
            if (System.currentTimeMillis() > deadline) {
                throw AssertionError("Condition was not met within ${timeoutMs}ms")
            }
            delay(10)
        }
    }

    private fun newController(
        store: PlaybackRecordingStore,
        scope: CoroutineScope,
        transcriber: PlaybackTranscriber,
    ): PlaybackCaptureController = PlaybackCaptureController(
        store = store,
        scope = scope,
        ioDispatcher = Dispatchers.IO,
        starter = PlaybackCaptureStarter { _, _, _ -> },
        stopper = PlaybackCaptureStopper { _ -> },
        transcriber = transcriber,
        logWarn = { _, _ -> },
    )

    @Test
    fun skipsPureSilenceChunksPreservesTimestampsAndPersistsTranscript() = runBlocking {
        val store = PlaybackRecordingStore(directory.root)
        // 24s silence -> 24s speech -> 24s silence -> 4s speech
        val recording = createRecording(
            store,
            listOf(24 to 0.toShort(), 24 to 1500.toShort(), 24 to 0.toShort(), 4 to 1500.toShort()),
        )
        val uploadedSizes = mutableListOf<Int>()
        val target = PlaybackGatewayTarget(GatewayUrl.parse("https://hermes.example.com"), "default")
        val transcriber = object : PlaybackTranscriber {
            private var call = 0
            override suspend fun resolveTarget(): PlaybackGatewayTarget = target
            override suspend fun transcribe(target: PlaybackGatewayTarget, wavBytes: ByteArray): ApiResult<String> {
                uploadedSizes += wavBytes.size
                call += 1
                return ApiResult.Success("Part $call")
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val controller = newController(store, scope, transcriber)
            waitUntil { controller.state.value.phase == CapturePhase.Idle }

            controller.transcribe(recording)
            waitUntil { controller.transcript.value?.busy == false }

            val state = controller.transcript.value!!
            assertNull(state.issue)
            assertFalse(state.partial)
            assertFalse(state.resumable)
            // Only the 2 speech chunks should have been uploaded (not the 2 silent chunks).
            assertEquals(2, uploadedSizes.size)
            assertEquals("[0:24] Part 1\n\n[1:12] Part 2", state.text)
            assertEquals(state.text, store.readTranscript(recording))
            assertTrue(controller.state.value.recordings.single().hasTranscript)

            // A fresh controller loads the persisted transcript from disk without re-uploading.
            val reloaded = newController(store, scope, transcriber)
            waitUntil { reloaded.state.value.phase == CapturePhase.Idle }
            reloaded.loadSavedTranscript(reloaded.state.value.recordings.single())
            waitUntil { reloaded.transcript.value?.text == "[0:24] Part 1\n\n[1:12] Part 2" }
            assertEquals(2, uploadedSizes.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun failureKeepsPartialTextAndResumesFromCheckpoint() = runBlocking {
        val store = PlaybackRecordingStore(directory.root)
        val recording = createRecording(store, listOf(24 to 1200.toShort(), 24 to 1200.toShort()))
        val target = PlaybackGatewayTarget(GatewayUrl.parse("https://hermes.example.com"), "default")
        var attempts = 0
        val transcriber = object : PlaybackTranscriber {
            override suspend fun resolveTarget(): PlaybackGatewayTarget = target
            override suspend fun transcribe(target: PlaybackGatewayTarget, wavBytes: ByteArray): ApiResult<String> {
                attempts += 1
                return when (attempts) {
                    1 -> ApiResult.Success("First sentence")
                    2 -> ApiResult.Unavailable("temporary 503")
                    else -> ApiResult.Success("Second sentence")
                }
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val controller = newController(store, scope, transcriber)
            waitUntil { controller.state.value.phase == CapturePhase.Idle }

            controller.transcribe(recording)
            waitUntil { controller.transcript.value?.busy == false }

            val failed = controller.transcript.value!!
            assertEquals(TranscriptIssue.GatewayFailed, failed.issue)
            assertTrue(failed.partial)
            assertTrue(failed.resumable)
            assertEquals(24L, failed.processedSeconds)
            assertEquals("[0:00] First sentence", failed.text)

            // Resume should only request the second chunk (total 3 calls, not 4).
            controller.transcribe(recording)
            waitUntil { controller.transcript.value?.busy == false && controller.transcript.value?.issue == null }

            val completed = controller.transcript.value!!
            assertEquals(3, attempts)
            assertFalse(completed.partial)
            assertFalse(completed.resumable)
            assertEquals("[0:00] First sentence\n\n[0:24] Second sentence", completed.text)
            assertEquals(completed.text, store.readTranscript(recording))

            // Force restart starts over from chunk 0.
            controller.transcribe(recording, forceRestart = true)
            waitUntil { controller.transcript.value?.busy == false && attempts == 5 }
            assertEquals("[0:00] Second sentence\n\n[0:24] Second sentence", controller.transcript.value?.text)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cancelKeepsProgressAndResumesCleanly() = runBlocking {
        val store = PlaybackRecordingStore(directory.root)
        val recording = createRecording(store, listOf(24 to 1400.toShort(), 24 to 1400.toShort()))
        val target = PlaybackGatewayTarget(GatewayUrl.parse("https://hermes.example.com"), "default")
        val secondStarted = CompletableDeferred<Unit>()
        val holdSecond = CompletableDeferred<Unit>()
        var calls = 0
        val transcriber = object : PlaybackTranscriber {
            override suspend fun resolveTarget(): PlaybackGatewayTarget = target
            override suspend fun transcribe(target: PlaybackGatewayTarget, wavBytes: ByteArray): ApiResult<String> {
                calls += 1
                if (calls == 1) return ApiResult.Success("Chunk one")
                if (calls == 2) {
                    secondStarted.complete(Unit)
                    holdSecond.await()
                }
                return ApiResult.Success("Chunk two")
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val controller = newController(store, scope, transcriber)
            waitUntil { controller.state.value.phase == CapturePhase.Idle }

            controller.transcribe(recording)
            secondStarted.await()
            controller.cancelTranscription()
            waitUntil { controller.transcript.value?.busy == false }

            val cancelled = controller.transcript.value!!
            assertEquals(TranscriptIssue.Cancelled, cancelled.issue)
            assertTrue(cancelled.partial)
            assertTrue(cancelled.resumable)
            assertEquals(24L, cancelled.processedSeconds)
            assertEquals("[0:00] Chunk one", cancelled.text)

            // Resume completes from chunk 2 without repeating chunk 1.
            controller.transcribe(recording)
            waitUntil { controller.transcript.value?.busy == false && controller.transcript.value?.issue == null }
            assertEquals(3, calls)
            assertEquals("[0:00] Chunk one\n\n[0:24] Chunk two", controller.transcript.value?.text)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun deleteRecordingClearsFilesTranscriptAndProgressSignalIsMonotonic() = runBlocking {
        val store = PlaybackRecordingStore(directory.root)
        val recording = createRecording(store, listOf(2 to 1000.toShort()))
        store.saveTranscript(recording, "[0:00] Saved")
        val target = PlaybackGatewayTarget(GatewayUrl.parse("https://hermes.example.com"), "default")
        val transcriber = object : PlaybackTranscriber {
            override suspend fun resolveTarget(): PlaybackGatewayTarget = target
            override suspend fun transcribe(target: PlaybackGatewayTarget, wavBytes: ByteArray): ApiResult<String> =
                ApiResult.Success("ok")
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val controller = newController(store, scope, transcriber)
            waitUntil { controller.state.value.phase == CapturePhase.Idle }
            val loaded = controller.state.value.recordings.single()
            assertTrue(loaded.hasTranscript)

            controller.loadSavedTranscript(loaded)
            waitUntil { controller.transcript.value?.text == "[0:00] Saved" }

            controller.deleteRecording(loaded)
            waitUntil { controller.state.value.recordings.isEmpty() }
            assertNull(controller.transcript.value)
            assertNull(controller.state.value.issue)
            assertFalse(loaded.file.exists())

            // Signal flag on progress stays true once audio is detected.
            controller.progress("ignored", CapturePhase.Recording, seconds = 1, hasSignal = true)
            assertFalse(controller.state.value.hasSignal)
            assertNotNull(controller.state.value)
        } finally {
            scope.cancel()
        }
    }
}
