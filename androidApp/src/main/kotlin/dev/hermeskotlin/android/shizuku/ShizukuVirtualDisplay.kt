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
import androidx.core.graphics.scale
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.roundToInt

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
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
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
    fun captureJpeg(quality: Int = 75, maxEdge: Int = 1080): ByteArray? = synchronized(lock) {
        val reader = imageReader ?: return null
        val image = runCatching { reader.acquireLatestImage() }.getOrNull()
            ?: return lastCapturedJpeg?.copyOf()
        var frameBitmap: Bitmap? = null
        var scaledBitmap: Bitmap? = null
        try {
            val plane = image.planes.firstOrNull() ?: return lastCapturedJpeg?.copyOf()
            val buffer = plane.buffer ?: return lastCapturedJpeg?.copyOf()
            buffer.rewind()

            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowBytes = width * RGBA_BYTES_PER_PIXEL
            if (pixelStride != RGBA_BYTES_PER_PIXEL || rowStride < rowBytes) {
                return lastCapturedJpeg?.copyOf()
            }

            val tightSize = rowBytes * height
            val rowPadding = rowStride - rowBytes
            val bitmap = createBitmap(width, height).also { frameBitmap = it }
            if (rowPadding == 0 && buffer.remaining() >= tightSize) {
                bitmap.copyPixelsFromBuffer(buffer)
            } else {
                val tight = ByteArray(tightSize)
                val limit = buffer.limit()
                for (row in 0 until height) {
                    val srcOffset = row * rowStride
                    if (srcOffset >= limit) break
                    val available = (limit - srcOffset).coerceAtMost(rowBytes)
                    buffer.position(srcOffset)
                    buffer.get(tight, row * rowBytes, available)
                }
                bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(tight))
            }

            val edge = max(bitmap.width, bitmap.height)
            val target = if (edge > maxEdge) {
                val ratio = maxEdge.toFloat() / edge.toFloat()
                val targetW = (bitmap.width * ratio).roundToInt().coerceAtLeast(1)
                val targetH = (bitmap.height * ratio).roundToInt().coerceAtLeast(1)
                bitmap.scale(targetW, targetH).also { scaledBitmap = it }
            } else {
                bitmap
            }

            val out = ByteArrayOutputStream(96 * 1024)
            target.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(30, 95), out)
            val encoded = out.toByteArray().takeIf { it.isNotEmpty() }
            if (encoded != null) {
                lastCapturedJpeg = encoded
                encoded.copyOf()
            } else {
                lastCapturedJpeg?.copyOf()
            }
        } catch (e: Exception) {
            safeLogWarn("Failed to capture frame from VirtualDisplay ImageReader", e)
            lastCapturedJpeg?.copyOf()
        } finally {
            runCatching { image.close() }
            scaledBitmap?.takeIf { it !== frameBitmap }?.let { runCatching { it.recycle() } }
            frameBitmap?.let { runCatching { it.recycle() } }
        }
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
    }
}
