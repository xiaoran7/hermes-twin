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
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.PersistableBundle
import android.util.Base64
import android.view.Display
import android.view.inspector.WindowInspector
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
    /** Lists installed launchable activities sorted alphabetically by display label. */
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
            val actName = act.name ?: return@mapNotNull null
            if (!seen.add("$pkg/$actName")) return@mapNotNull null
            val label = runCatching { info.loadLabel(pm).toString().trim() }.getOrDefault(pkg).ifBlank { pkg }
            LaunchableApp(label = label, packageName = pkg, activityName = actName)
        }.sortedWith(compareBy<LaunchableApp> { it.label.lowercase() }.thenBy { it.activityName })
    }

    /** Resolves an app by component, exact label, exact package, CN/EN alias, or case-insensitive substring. */
    fun resolveApp(query: String): LaunchableApp? = resolveAppFromList(query, listLaunchableApps())

    /**
     * Returns logical pixel `(width, height)` for the target display without touching visual `WindowManager`
     * on an Application context (avoids Android 11+ StrictMode `IncorrectContextUseViolation`), matching
     * `uiautomator dump` and `input tap` coordinate spaces on QHD+/FHD+ overrides and foldables.
     */
    fun displayDimensions(displayId: Int, virtualDisplay: ShizukuVirtualDisplay): Pair<Int, Int> {
        if (displayId > 0) {
            return virtualDisplay.width to virtualDisplay.height
        }
        val displayManager = context.getSystemService(DisplayManager::class.java)
        val display = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
        if (display != null) {
            val realSize = Point()
            @Suppress("DEPRECATION")
            runCatching { display.getRealSize(realSize) }
            if (realSize.x > 0 && realSize.y > 0) {
                return realSize.x to realSize.y
            }
            val displayContext = runCatching { context.createDisplayContext(display) }.getOrNull()
            val dm = displayContext?.resources?.displayMetrics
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
     * On Android 10+, refuses to write when this app has no focused window so a background call never
     * clobbers the user's clipboard when readback verification is guaranteed to be blocked.
     */
    suspend fun setClipboardText(text: String): Boolean = withContext(Dispatchers.Main) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val hasFocus = runCatching {
                WindowInspector.getGlobalWindowViews().any { it.hasWindowFocus() }
            }.getOrDefault(false)
            if (!hasFocus) return@withContext false
        }
        runCatching {
            val cm = context.getSystemService(ClipboardManager::class.java) ?: return@runCatching false
            if (text.isEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                cm.clearPrimaryClip()
                val remaining = cm.primaryClip
                    ?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)
                    ?.let { item -> (item.text ?: item.coerceToText(context))?.toString() }
                return@runCatching remaining.isNullOrEmpty()
            }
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
     * Normalizes raw PNG or JPEG bytes to a bounded JPEG (`<= 580 KB`, Base64 `<= 800 KB`), preserving
     * full 1:1 original pixel dimensions whenever stepped JPEG quality `75..22` fits within budget.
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
            compressBoundedJpeg(decoded)?.let { return it }
            val edge = max(decoded.width, decoded.height)
            for (maxEdge in intArrayOf(FALLBACK_HIGH_SHOT_EDGE_PX, MAX_SHOT_EDGE_PX, FALLBACK_LOW_SHOT_EDGE_PX)) {
                if (edge <= maxEdge) continue
                scaled?.takeIf { it !== decoded }?.let { runCatching { it.recycle() } }
                scaled = null
                val ratio = maxEdge.toFloat() / edge.toFloat()
                val w = (decoded.width * ratio).roundToInt().coerceAtLeast(1)
                val h = (decoded.height * ratio).roundToInt().coerceAtLeast(1)
                val candidate = decoded.scale(w, h).also { scaled = it }
                compressBoundedJpeg(candidate)?.let { return it }
            }
            null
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
        private const val FALLBACK_HIGH_SHOT_EDGE_PX = 1440
        private const val FALLBACK_LOW_SHOT_EDGE_PX = 720
        private const val MAX_SHOT_JPEG_BYTES = 580 * 1024
        private const val MAX_SHOT_BASE64_CHARS = 800 * 1024
        internal val STEPPED_JPEG_QUALITIES = intArrayOf(DEFAULT_JPEG_QUALITY, 60, 45, 32, 22)

        /** Preserves pixel dimensions, reducing JPEG quality across `75, 60, 45, 32, 22` until it fits budget. */
        internal fun compressBoundedJpeg(bitmap: Bitmap): ByteArray? {
            for (quality in STEPPED_JPEG_QUALITIES) {
                val out = ByteArrayOutputStream(96 * 1024)
                if (bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out) && out.size() in 1..MAX_SHOT_JPEG_BYTES) {
                    return out.toByteArray()
                }
            }
            return null
        }

        internal fun resolveAppFromList(query: String, apps: List<LaunchableApp>): LaunchableApp? {
            val clean = query.trim()
            if (clean.isEmpty() || apps.isEmpty()) return null
            if ('/' in clean) {
                apps.firstOrNull { "${it.packageName}/${it.activityName}".equals(clean, ignoreCase = true) }
                    ?.let { return it }
            }
            val aliasPkg = COMMON_APP_ALIASES[clean.lowercase()]
            val exactLabels = apps.filter { it.label.equals(clean, ignoreCase = true) }
            if (exactLabels.isNotEmpty()) {
                return (aliasPkg?.let { pkg -> exactLabels.firstOrNull { it.packageName == pkg } })
                    ?: exactLabels.first()
            }
            apps.firstOrNull { it.packageName.equals(clean, ignoreCase = true) }?.let { return it }
            if (aliasPkg != null) {
                apps.firstOrNull { it.packageName == aliasPkg }?.let { return it }
            }
            val partialLabels = apps.filter { it.label.contains(clean, ignoreCase = true) }
            if (partialLabels.isNotEmpty()) {
                return partialLabels.minBy { it.label.length }
            }
            return apps.firstOrNull { it.packageName.contains(clean, ignoreCase = true) }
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
