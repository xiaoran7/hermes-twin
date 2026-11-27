package dev.hermeskotlin.android.shizuku

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.util.Log
import androidx.core.graphics.createBitmap
import java.nio.ByteBuffer

/**
 * Manages an app-owned Android [VirtualDisplay] backed by an [ImageReader] surface
 * (`720x1280 @ 320 dpi`) for experimental background app launches.
 *
 * Frame safety guarantees:
 * - Closes [ImageReader] immediately if `createVirtualDisplay()` throws.
 * - Copies Gralloc planes row-by-row when `rowStride > width * 4` so buffers that omit trailing
 *   padding on the final row never throw `BufferUnderflowException`.
 * - Caches the last rendered JPEG (`lastCapturedJpeg`) so static screens (`acquireLatestImage() == null`)
 *   return the latest frame cleanly instead of falling back to Display-0 `screencap`.
 */
class ShizukuVirtualDisplay(
    private val context: Context,
    val width: Int = DEFAULT_WIDTH,
    val height: Int = DEFAULT_HEIGHT,
    val densityDpi: Int = DEFAULT_DPI,
) {
    private val lock = Any()
    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var lastCapturedJpeg: ByteArray? = null
    private var fallbackCapturedJpeg: ByteArray? = null

    /** Returns the active display ID if valid, or null when no virtual display is open. */
    fun currentDisplayId(): Int? = synchronized(lock) {
        val display = virtualDisplay?.display ?: return null
        if (display.isValid) display.displayId else null
    }

    /** Creates or reuses the managed [VirtualDisplay] and returns its Android `displayId`, or null on failure. */
    @SuppressLint("WrongConstant")
    fun ensureDisplay(): Int? = synchronized(lock) {
        val existing = virtualDisplay?.display
        if (existing != null && existing.isValid) {
            return existing.displayId
        }
        releaseLocked()

        val displayManager = context.getSystemService(DisplayManager::class.java) ?: return null
        var reader: ImageReader? = null
        return try {
            reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, MAX_IMAGES)
            val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                DESTROY_CONTENT_ON_REMOVAL
            val created = displayManager.createVirtualDisplay(
                DISPLAY_NAME,
                width,
                height,
                densityDpi,
                reader.surface,
                flags,
            )
            if (created == null || !created.display.isValid) {
                runCatching { created?.release() }
                runCatching { reader.close() }
                null
            } else {
                imageReader = reader
                virtualDisplay = created
                lastCapturedJpeg = null
                fallbackCapturedJpeg = null
                created.display.displayId
            }
        } catch (e: Exception) {
            runCatching { reader?.close() }
            safeLogWarn("Failed to create VirtualDisplay", e)
            releaseLocked()
            null
        }
    }

    /**
     * Captures the latest rendered frame directly from [ImageReader] as a compressed JPEG.
     * When the virtual display is static and `acquireLatestImage()` returns null, returns the cached
     * [lastCapturedJpeg] from the last rendered frame (or null if no frame has ever been rendered).
     */
    fun captureJpeg(displayId: Int): ByteArray? = synchronized(lock) {
        captureJpegLocked(displayId)
    }

    private fun captureJpegLocked(displayId: Int): ByteArray? {
        if (currentDisplayId() != displayId) return null
        val reader = imageReader ?: return null
        val image = runCatching { reader.acquireLatestImage() }.getOrNull()
            ?: return lastCapturedJpeg?.copyOf()
        var frameBitmap: Bitmap? = null
        return try {
            val plane = image.planes.firstOrNull() ?: return lastCapturedJpeg?.copyOf()
            val buffer = plane.buffer ?: return lastCapturedJpeg?.copyOf()
            buffer.rewind()

            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowBytes = width * RGBA_BYTES_PER_PIXEL
            if (pixelStride != RGBA_BYTES_PER_PIXEL || rowStride < rowBytes) {
                return lastCapturedJpeg?.copyOf()
            }

            if (buffer.limit() < (height - 1) * rowStride + rowBytes) return lastCapturedJpeg?.copyOf()
            val tightSize = rowBytes * height
            val rowPadding = rowStride - rowBytes
            val bitmap = createBitmap(width, height).also { frameBitmap = it }
            if (rowPadding == 0 && buffer.remaining() >= tightSize) {
                bitmap.copyPixelsFromBuffer(buffer)
            } else {
                val tight = ByteArray(tightSize)
                for (row in 0 until height) {
                    buffer.position(row * rowStride)
                    buffer.get(tight, row * rowBytes, rowBytes)
                }
                bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(tight))
            }

            // Match the input surface's pixel dimensions so a coordinate from a screenshot is directly usable.
            val encoded = ShizukuDeviceHelper.compressBoundedJpeg(bitmap)
            if (encoded != null) {
                lastCapturedJpeg = encoded
                fallbackCapturedJpeg = null
                encoded.copyOf()
            } else {
                lastCapturedJpeg?.copyOf()
            }
        } catch (e: Exception) {
            safeLogWarn("Failed to capture frame from VirtualDisplay ImageReader", e)
            lastCapturedJpeg?.copyOf()
        } finally {
            runCatching { image.close() }
            frameBitmap?.let { runCatching { it.recycle() } }
        }
    }

    /**
     * Prepares the frame buffer before launching onto an existing display:
     * - When [preserveFallback] is false (different package), drops the previous app's cached image.
     * - When [preserveFallback] is true (relaunching the already-resumed package), stages the latest
     *   captured image in [fallbackCapturedJpeg] so a new frame wins if rendered, while static screens
     *   can promote the fallback instead of failing with `VIRTUAL_DISPLAY_FRAME_UNAVAILABLE`.
     */
    fun discardFrame(displayId: Int, preserveFallback: Boolean = false) = synchronized(lock) {
        if (currentDisplayId() == displayId) {
            if (preserveFallback) {
                fallbackCapturedJpeg = captureJpegLocked(displayId) ?: fallbackCapturedJpeg
                lastCapturedJpeg = null
            } else {
                lastCapturedJpeg = null
                fallbackCapturedJpeg = null
                runCatching { imageReader?.acquireLatestImage()?.close() }
            }
        }
    }

    /** Restores [fallbackCapturedJpeg] when a same-package relaunch produced no new SurfaceFlinger buffer. */
    fun promoteFallbackFrame(displayId: Int): ByteArray? = synchronized(lock) {
        if (currentDisplayId() != displayId) return null
        val active = lastCapturedJpeg
        if (active != null) return active.copyOf()
        val fallback = fallbackCapturedJpeg ?: return null
        lastCapturedJpeg = fallback
        fallbackCapturedJpeg = null
        fallback.copyOf()
    }

    /** Releases the [VirtualDisplay], closes its [ImageReader] surface, and clears cached frames. */
    fun release() = synchronized(lock) {
        releaseLocked()
    }

    private fun releaseLocked() {
        runCatching { virtualDisplay?.release() }
        runCatching { imageReader?.close() }
        virtualDisplay = null
        imageReader = null
        lastCapturedJpeg = null
        fallbackCapturedJpeg = null
    }

    private fun safeLogWarn(message: String, tr: Throwable? = null) {
        runCatching {
            if (tr != null) Log.w(TAG, message, tr) else Log.w(TAG, message)
        }
    }

    companion object {
        private const val TAG = "ShizukuVirtualDisplay"
        private const val DISPLAY_NAME = "HermesTwinVScreen"
        private const val RGBA_BYTES_PER_PIXEL = 4
        const val DEFAULT_WIDTH = 720
        const val DEFAULT_HEIGHT = 1280
        const val DEFAULT_DPI = 320
        private const val MAX_IMAGES = 2
        // AOSP DisplayManager flag used by public displays to finish tasks when the display is released.
        private const val DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
    }
}
