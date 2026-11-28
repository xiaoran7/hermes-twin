package dev.hermeskotlin.android.audio

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import androidx.core.app.NotificationManagerCompat
import dev.hermeskotlin.android.solum.TwinNotificationListener
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class ActiveMediaTrack(
    val packageName: String,
    val appLabel: String,
    val state: String,
    val title: String?,
    val artist: String?,
    val album: String?,
    val genre: String?,
    val positionMs: Long?,
    val durationMs: Long?,
) {
    fun displaySummary(): String = buildString {
        append(appLabel)
        val mainTitle = title?.takeIf { it.isNotBlank() }
        val mainArtist = artist?.takeIf { it.isNotBlank() }
        if (mainTitle != null) {
            append(" · ")
            append(mainTitle)
            if (mainArtist != null) {
                append(" - ")
                append(mainArtist)
            }
        }
    }

    fun toJson(): JsonObject = buildJsonObject {
        put("package_name", packageName)
        put("app", appLabel)
        put("state", state)
        title?.let { put("title", it) }
        artist?.let { put("artist", it) }
        album?.let { put("album", it) }
        genre?.let { put("genre", it) }
        positionMs?.let { put("position_ms", it) }
        durationMs?.let { put("duration_ms", it) }
    }
}

internal data class NowPlayingSnapshot(
    val permissionGranted: Boolean,
    val tracks: List<ActiveMediaTrack>,
) {
    val primary: ActiveMediaTrack?
        get() = tracks.firstOrNull { it.state == "playing" } ?: tracks.firstOrNull()

    fun toJson(): JsonObject = buildJsonObject {
        put("notification_access_granted", permissionGranted)
        put("active_count", tracks.size)
        primary?.let { put("now_playing", it.toJson()) }
        put(
            "sessions",
            buildJsonArray {
                tracks.forEach { add(it.toJson()) }
            },
        )
    }
}

/**
 * Reads active Android [MediaSessionManager] controllers via the app's authorized
 * [TwinNotificationListener] component without screen capture or OCR.
 */
internal class NowPlayingReader(private val context: Context) {

    fun snapshot(): NowPlayingSnapshot {
        val granted = runCatching {
            NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
        }.getOrDefault(false)
        if (!granted) {
            return NowPlayingSnapshot(permissionGranted = false, tracks = emptyList())
        }
        val manager = context.getSystemService(MediaSessionManager::class.java)
            ?: return NowPlayingSnapshot(permissionGranted = true, tracks = emptyList())
        val component = ComponentName(context, TwinNotificationListener::class.java)
        val controllers = try {
            manager.getActiveSessions(component)
        } catch (_: SecurityException) {
            return NowPlayingSnapshot(permissionGranted = false, tracks = emptyList())
        } catch (_: RuntimeException) {
            return NowPlayingSnapshot(permissionGranted = true, tracks = emptyList())
        }
        val mapped = controllers
            .filter { it.packageName != context.packageName }
            .map { it.toTrack() }
            .sortedBy { trackSortOrder(it.state) }
        return NowPlayingSnapshot(permissionGranted = true, tracks = mapped)
    }

    private fun MediaController.toTrack(): ActiveMediaTrack {
        val meta = metadata
        val pb = playbackState
        val stateName = when (pb?.state) {
            PlaybackState.STATE_PLAYING -> "playing"
            PlaybackState.STATE_PAUSED -> "paused"
            PlaybackState.STATE_BUFFERING, PlaybackState.STATE_CONNECTING -> "buffering"
            PlaybackState.STATE_STOPPED, PlaybackState.STATE_NONE -> "stopped"
            else -> "other"
        }
        val duration = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.takeIf { it > 0L }
        val position = pb?.position?.takeIf { it >= 0L && it != PlaybackState.PLAYBACK_POSITION_UNKNOWN }
        return ActiveMediaTrack(
            packageName = packageName,
            appLabel = resolveLabel(packageName),
            state = stateName,
            title = meta?.stringOrNull(MediaMetadata.METADATA_KEY_TITLE, MediaMetadata.METADATA_KEY_DISPLAY_TITLE),
            artist = meta?.stringOrNull(
                MediaMetadata.METADATA_KEY_ARTIST,
                MediaMetadata.METADATA_KEY_ALBUM_ARTIST,
                MediaMetadata.METADATA_KEY_AUTHOR,
                MediaMetadata.METADATA_KEY_COMPOSER,
            ),
            album = meta?.stringOrNull(MediaMetadata.METADATA_KEY_ALBUM),
            genre = meta?.stringOrNull(MediaMetadata.METADATA_KEY_GENRE),
            positionMs = position,
            durationMs = duration,
        )
    }

    @Suppress("DEPRECATION")
    private fun resolveLabel(pkg: String): String = runCatching {
        context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

    private fun MediaMetadata.stringOrNull(vararg keys: String): String? {
        for (key in keys) {
            val v = getString(key)?.trim()
            if (!v.isNullOrEmpty()) return v.take(MAX_FIELD_CHARS)
        }
        return null
    }

    private fun trackSortOrder(state: String): Int = when (state) {
        "playing" -> 0
        "buffering" -> 1
        "paused" -> 2
        else -> 3
    }

    private companion object {
        const val MAX_FIELD_CHARS = 200
    }
}
