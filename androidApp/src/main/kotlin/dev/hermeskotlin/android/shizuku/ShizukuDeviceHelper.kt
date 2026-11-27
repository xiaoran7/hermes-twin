package dev.hermeskotlin.android.shizuku

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.PersistableBundle
import android.util.Base64
import android.view.Display
import androidx.core.graphics.scale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/** Launchable Android app entry resolved via [PackageManager]. */
internal data class LaunchableApp(
    val label: String,
    val packageName: String,
    val activityName: String,
)

/**
 * Android device helpers used by [ShizukuScreenExecutor]: app discovery and CN/EN alias matching,
 * StrictMode-safe display dimensions, bounded JPEG screenshot compression, and verified clipboard staging.
 */
internal class ShizukuDeviceHelper(
    private val context: Context,
) {
    /** Lists installed launchable apps sorted alphabetically by display label. */
    fun listLaunchableApps(): List<LaunchableApp> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val infos: List<ResolveInfo> = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, 0)
            }
        }.getOrDefault(emptyList())

        val seen = HashSet<String>(infos.size)
        return infos.mapNotNull { info ->
            val act = info.activityInfo ?: return@mapNotNull null
            val pkg = act.packageName ?: return@mapNotNull null
            if (!seen.add(pkg)) return@mapNotNull null
            val label = runCatching { info.loadLabel(pm).toString().trim() }.getOrDefault(pkg).ifBlank { pkg }
            LaunchableApp(label = label, packageName = pkg, activityName = act.name)
        }.sortedBy { it.label.lowercase() }
    }

    /** Resolves an app by exact package, CN/EN alias, exact label, or case-insensitive substring. */
    fun resolveApp(query: String): LaunchableApp? {
        val clean = query.trim()
        if (clean.isEmpty()) return null
        val apps = listLaunchableApps()
        apps.firstOrNull { it.packageName.equals(clean, ignoreCase = true) }?.let { return it }
        COMMON_APP_ALIASES[clean.lowercase()]?.let { aliasPkg ->
            apps.firstOrNull { it.packageName == aliasPkg }?.let { return it }
        }
        apps.firstOrNull { it.label.equals(clean, ignoreCase = true) }?.let { return it }
        apps.firstOrNull { it.label.contains(clean, ignoreCase = true) }?.let { return it }
        return apps.firstOrNull { it.packageName.contains(clean, ignoreCase = true) }
    }

    /**
     * Returns pixel `(width, height)` for the target display without touching visual `WindowManager`
     * on an Application context (avoids Android 11+ StrictMode `IncorrectContextUseViolation`).
     */
    fun displayDimensions(displayId: Int, virtualDisplay: ShizukuVirtualDisplay): Pair<Int, Int> {
        if (displayId > 0) {
            return virtualDisplay.width to virtualDisplay.height
        }
        val displayManager = context.getSystemService(DisplayManager::class.java)
        val display = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
        if (display != null) {
            val displayContext = runCatching { context.createDisplayContext(display) }.getOrNull()
            val dm = displayContext?.resources?.displayMetrics
            val mode = runCatching { display.mode }.getOrNull()
            if (mode != null && mode.physicalWidth > 0 && mode.physicalHeight > 0) {
                val rawW = mode.physicalWidth
                val rawH = mode.physicalHeight
                val isLandscape = dm != null && dm.widthPixels > dm.heightPixels
                return when {
                    isLandscape && rawH > rawW -> rawH to rawW
                    !isLandscape && rawW > rawH -> rawH to rawW
                    else -> rawW to rawH
                }
            }
            if (dm != null && dm.widthPixels > 0 && dm.heightPixels > 0) {
                return dm.widthPixels to dm.heightPixels
            }
        }
        val dm = context.resources.displayMetrics
        return (dm.widthPixels.takeIf { it > 0 } ?: 1080) to (dm.heightPixels.takeIf { it > 0 } ?: 2400)
    }

    /** Best-effort read of the current clipboard plain text (returns null when restricted in background). */
    suspend fun getClipboardText(): String? = withContext(Dispatchers.Main) {
        runCatching {
            val cm = context.getSystemService(ClipboardManager::class.java) ?: return@runCatching null
            cm.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)
                ?.let { item -> (item.text ?: item.coerceToText(context))?.toString() }
        }.getOrNull()
    }

    /**
     * Copies [text] to the Android clipboard on the Main dispatcher and verifies readback equals [text].
     * Returns false whenever OEM/Android 10+ background restrictions prevent verified staging.
     */
    suspend fun setClipboardText(text: String): Boolean = withContext(Dispatchers.Main) {
        runCatching {
            val cm = context.getSystemService(ClipboardManager::class.java) ?: return@runCatching false
            val clip = ClipData.newPlainText("hermes_input", text)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                clip.description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
            cm.setPrimaryClip(clip)
            val readback = cm.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)
                ?.let { item -> (item.text ?: item.coerceToText(context))?.toString() }
            readback == text
        }.getOrDefault(false)
    }

    /**
     * Normalizes raw PNG or JPEG bytes to a compressed JPEG (`maxEdge <= 1080px`, quality 75,
     * stepped down if needed so Base64 stays `<= 800 KB`) and returns Base64 without line wraps.
     */
    fun encodeBoundedScreenshot(raw: ByteArray): String? {
        if (raw.isEmpty()) return null
        val jpegBytes = normalizeToBoundedJpeg(raw) ?: return null
        val encoded = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        return encoded.takeIf { it.length <= MAX_SHOT_BASE64_CHARS }
    }

    private fun normalizeToBoundedJpeg(raw: ByteArray): ByteArray? {
        if (isJpeg(raw) && raw.size <= MAX_SHOT_JPEG_BYTES) {
            return raw
        }
        val decoded = runCatching { BitmapFactory.decodeByteArray(raw, 0, raw.size) }.getOrNull() ?: return null
        var scaled: Bitmap? = null
        return try {
            val edge = max(decoded.width, decoded.height)
            val target = if (edge > MAX_SHOT_EDGE_PX) {
                val ratio = MAX_SHOT_EDGE_PX.toFloat() / edge.toFloat()
                val w = (decoded.width * ratio).roundToInt().coerceAtLeast(1)
                val h = (decoded.height * ratio).roundToInt().coerceAtLeast(1)
                decoded.scale(w, h).also { scaled = it }
            } else {
                decoded
            }
            compressBoundedJpeg(target)
        } finally {
            scaled?.takeIf { it !== decoded }?.let { runCatching { it.recycle() } }
            runCatching { decoded.recycle() }
        }
    }

    private fun isJpeg(bytes: ByteArray): Boolean =
        bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte()

    companion object {
        const val DEFAULT_JPEG_QUALITY = 75
        const val MAX_SHOT_EDGE_PX = 1080
        private const val MAX_SHOT_JPEG_BYTES = 580 * 1024
        private const val MAX_SHOT_BASE64_CHARS = 800 * 1024

        /** Preserves pixel dimensions, reducing JPEG quality until the image fits the response budget. */
        internal fun compressBoundedJpeg(bitmap: Bitmap): ByteArray? {
            for (quality in intArrayOf(DEFAULT_JPEG_QUALITY, 60, 45, 30)) {
                val out = ByteArrayOutputStream(96 * 1024)
                if (bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out) && out.size() in 1..MAX_SHOT_JPEG_BYTES) {
                    return out.toByteArray()
                }
            }
            return null
        }

        private val COMMON_APP_ALIASES: Map<String, String> = mapOf(
            "微信" to "com.tencent.mm",
            "wechat" to "com.tencent.mm",
            "抖音" to "com.ss.android.ugc.aweme",
            "douyin" to "com.ss.android.ugc.aweme",
            "设置" to "com.android.settings",
            "settings" to "com.android.settings",
            "小红书" to "com.xingin.xhs",
            "淘宝" to "com.taobao.taobao",
            "b站" to "tv.danmaku.bili",
            "哔哩哔哩" to "tv.danmaku.bili",
            "bilibili" to "tv.danmaku.bili",
            "支付宝" to "com.eg.android.AlipayGphone",
            "alipay" to "com.eg.android.AlipayGphone",
            "美团" to "com.sankuai.meituan",
            "京东" to "com.jingdong.app.mall",
            "高德" to "com.autonavi.minimap",
            "高德地图" to "com.autonavi.minimap",
            "网易云" to "com.netease.cloudmusic",
            "网易云音乐" to "com.netease.cloudmusic",
            "qq" to "com.tencent.mobileqq",
        )
    }
}
