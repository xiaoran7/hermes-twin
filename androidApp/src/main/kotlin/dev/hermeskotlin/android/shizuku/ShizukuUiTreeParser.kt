package dev.hermeskotlin.android.shizuku

import android.util.Xml
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader

/** One interactive or labeled node extracted from `uiautomator dump` XML. */
data class ParsedUiElement(
    val id: Int,
    val text: String,
    val desc: String,
    val cls: String,
    val packageName: String,
    val clickable: Boolean,
    val editable: Boolean,
    val focused: Boolean,
    val checked: Boolean,
    val x1: Int,
    val y1: Int,
    val x2: Int,
    val y2: Int,
) {
    val centerX: Int get() = (x1 + x2) / 2
    val centerY: Int get() = (y1 + y2) / 2
}

/** Parsed compact UI snapshot matching both Hermes Twin cloud `vscreen_format.py` and native Shizuku needs. */
data class ParsedUiScreen(
    val packageName: String,
    val activity: String,
    val width: Int,
    val height: Int,
    val displayId: Int,
    val mode: String,
    val elements: List<ParsedUiElement>,
    val totalElements: Int,
    val uiTreeNote: String? = null,
) {
    fun findById(id: Int): ParsedUiElement? = elements.firstOrNull { it.id == id }

    /**
     * Resolves [query] against [elements]: exact case-insensitive match on `text` or `desc` first
     * (preferring clickable/editable nodes), then substring match (preferring clickable, shortest text).
     */
    fun findByText(query: String): ParsedUiElement? {
        val needle = query.trim()
        if (needle.isEmpty()) return null

        val exact = elements.filter { el ->
            el.text.equals(needle, ignoreCase = true) || el.desc.equals(needle, ignoreCase = true)
        }
        if (exact.isNotEmpty()) {
            return exact.firstOrNull { it.clickable || it.editable } ?: exact.first()
        }

        val partial = elements.filter { el ->
            el.text.contains(needle, ignoreCase = true) || el.desc.contains(needle, ignoreCase = true)
        }
        if (partial.isEmpty()) return null
        return partial.sortedWith(
            compareByDescending<ParsedUiElement> { it.clickable || it.editable }
                .thenBy { (it.text.ifEmpty { it.desc }).length },
        ).first()
    }

    /**
     * Serializes to a compact JSON object compatible with both native Shizuku schema (`id`, `cls`,
     * `bounds`, `center`, `display_id`, `mode`) and cloud `vscreen_format.py` (`n`, `x`, `y`, `role`,
     * `app`, `package`, `activity`, `width`, `height`, `elements_total`).
     */
    fun toJson(): JsonObject = buildJsonObject {
        if (packageName.isNotBlank()) {
            put("app", packageName)
            put("package", packageName)
        }
        if (activity.isNotBlank()) {
            put("activity", activity)
        }
        put("width", width)
        put("height", height)
        put("display_id", displayId)
        put("mode", mode)
        if (!uiTreeNote.isNullOrBlank()) {
            put("ui_tree_note", uiTreeNote)
        }
        put("elements_total", totalElements)
        put(
            "elements",
            JsonArray(
                elements.map { el ->
                    buildJsonObject {
                        put("id", el.id)
                        put("n", el.id)
                        if (el.text.isNotEmpty()) put("text", el.text)
                        if (el.desc.isNotEmpty()) put("desc", el.desc)
                        if (el.cls.isNotEmpty()) {
                            put("cls", el.cls)
                            put("role", el.cls)
                        }
                        put("clickable", el.clickable)
                        put("editable", el.editable)
                        if (el.focused) put("focused", true)
                        if (el.checked) put("checked", true)
                        put("bounds", buildJsonArray {
                            add(JsonPrimitive(el.x1))
                            add(JsonPrimitive(el.y1))
                            add(JsonPrimitive(el.x2))
                            add(JsonPrimitive(el.y2))
                        })
                        put("center", buildJsonArray {
                            add(JsonPrimitive(el.centerX))
                            add(JsonPrimitive(el.centerY))
                        })
                        put("x", el.centerX)
                        put("y", el.centerY)
                    }
                },
            ),
        )
    }
}

/** Parses Android `uiautomator dump` XML into a token-compact [ParsedUiScreen] (<= 60 nodes). */
object ShizukuUiTreeParser {

    const val MAX_ELEMENTS = 60
    private const val MAX_LABEL_CHARS = 120
    private val BOUNDS_REGEX = Regex("""\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]""")

    fun parse(
        xml: String,
        width: Int,
        height: Int,
        displayId: Int,
        mode: String,
        fallbackPackage: String = "",
        fallbackActivity: String = "",
    ): ParsedUiScreen {
        val xmlStart = xml.indexOf('<')
        val xmlEnd = xml.lastIndexOf('>')
        if (xmlStart < 0 || xmlEnd <= xmlStart) {
            return ParsedUiScreen(
                packageName = fallbackPackage,
                activity = fallbackActivity,
                width = width,
                height = height,
                displayId = displayId,
                mode = mode,
                elements = emptyList(),
                totalElements = 0,
            )
        }
        val cleanXml = xml.substring(xmlStart, xmlEnd + 1)
        val candidates = mutableListOf<RawNode>()
        var detectedPackage = ""
        var orderCounter = 0

        runCatching {
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(StringReader(cleanXml))

            var eventType = parser.eventType
            while (eventType != XmlPullParser.END_DOCUMENT) {
                if (eventType == XmlPullParser.START_TAG && parser.name == "node") {
                    val pkg = parser.getAttributeValue(null, "package").orEmpty().trim()
                    if (detectedPackage.isEmpty() && pkg.isNotEmpty() && pkg != "com.android.systemui") {
                        detectedPackage = pkg
                    }
                    parseNode(parser, ++orderCounter, width, height)?.let(candidates::add)
                }
                eventType = parser.next()
            }
        }

        val resolvedPackage = detectedPackage.ifBlank { fallbackPackage }
        val fallbackOwnerPkg = fallbackPackage.ifBlank {
            fallbackActivity.substringBefore('/', missingDelimiterValue = "")
        }
        val packageChanged = detectedPackage.isNotBlank() &&
            fallbackOwnerPkg.isNotBlank() &&
            !detectedPackage.equals(fallbackOwnerPkg, ignoreCase = true)
        val resolvedActivity = if (packageChanged) "" else fallbackActivity
        val deduped = deduplicateNodes(candidates)
        val prioritized = deduped.sortedWith(
            compareByDescending<RawNode> { it.priorityScore }
                .thenBy { it.order },
        )
        val capped = prioritized.take(MAX_ELEMENTS).sortedBy { it.order }
        val numbered = capped.mapIndexed { idx, node ->
            ParsedUiElement(
                id = idx + 1,
                text = node.text,
                desc = node.desc,
                cls = node.shortClass,
                packageName = node.packageName,
                clickable = node.clickable,
                editable = node.editable,
                focused = node.focused,
                checked = node.checked,
                x1 = node.x1,
                y1 = node.y1,
                x2 = node.x2,
                y2 = node.y2,
            )
        }
        return ParsedUiScreen(
            packageName = resolvedPackage,
            activity = resolvedActivity,
            width = width,
            height = height,
            displayId = displayId,
            mode = mode,
            elements = numbered,
            totalElements = deduped.size,
        )
    }

    private data class RawNode(
        val order: Int,
        val text: String,
        val desc: String,
        val shortClass: String,
        val packageName: String,
        val clickable: Boolean,
        val editable: Boolean,
        val focused: Boolean,
        val checked: Boolean,
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int,
    ) {
        val priorityScore: Int
            get() {
                var score = 0
                if (editable) score += 4
                if (clickable) score += 3
                if (text.isNotEmpty() || desc.isNotEmpty()) score += 2
                if (focused || checked) score += 1
                return score
            }
    }

    internal fun intersectBounds(
        rawX1: Int,
        rawY1: Int,
        rawX2: Int,
        rawY2: Int,
        screenWidth: Int,
        screenHeight: Int,
    ): IntArray? {
        if (rawX2 <= rawX1 || rawY2 <= rawY1) return null
        if (screenWidth <= 0 || screenHeight <= 0) {
            return intArrayOf(rawX1, rawY1, rawX2, rawY2)
        }
        val x1 = rawX1.coerceAtLeast(0)
        val y1 = rawY1.coerceAtLeast(0)
        val x2 = rawX2.coerceAtMost(screenWidth)
        val y2 = rawY2.coerceAtMost(screenHeight)
        if (x2 <= x1 || y2 <= y1) return null
        return intArrayOf(x1, y1, x2, y2)
    }

    private fun parseNode(
        parser: XmlPullParser,
        order: Int,
        screenWidth: Int,
        screenHeight: Int,
    ): RawNode? {
        val boundsStr = parser.getAttributeValue(null, "bounds").orEmpty()
        val match = BOUNDS_REGEX.matchEntire(boundsStr.trim()) ?: return null
        val rawX1 = match.groupValues[1].toIntOrNull() ?: return null
        val rawY1 = match.groupValues[2].toIntOrNull() ?: return null
        val rawX2 = match.groupValues[3].toIntOrNull() ?: return null
        val rawY2 = match.groupValues[4].toIntOrNull() ?: return null
        val clipped = intersectBounds(rawX1, rawY1, rawX2, rawY2, screenWidth, screenHeight) ?: return null
        val x1 = clipped[0]
        val y1 = clipped[1]
        val x2 = clipped[2]
        val y2 = clipped[3]

        val enabled = parser.getAttributeValue(null, "enabled") != "false"
        if (!enabled) return null

        val rawText = parser.getAttributeValue(null, "text").orEmpty().trim().replace('\n', ' ').take(MAX_LABEL_CHARS)
        val rawDesc = parser.getAttributeValue(null, "content-desc").orEmpty().trim().replace('\n', ' ').take(MAX_LABEL_CHARS)
        val fullClass = parser.getAttributeValue(null, "class").orEmpty().trim()
        val shortClass = fullClass.substringAfterLast('.').ifBlank { fullClass }
        val pkg = parser.getAttributeValue(null, "package").orEmpty().trim()

        val clickable = parser.getAttributeValue(null, "clickable") == "true" ||
            parser.getAttributeValue(null, "long-clickable") == "true"
        val checkable = parser.getAttributeValue(null, "checkable") == "true"
        val checked = parser.getAttributeValue(null, "checked") == "true"
        val focused = parser.getAttributeValue(null, "focused") == "true"
        val editable = parser.getAttributeValue(null, "editable") == "true" ||
            fullClass.contains("EditText", ignoreCase = true) ||
            shortClass.contains("AutoComplete", ignoreCase = true)

        val hasLabel = rawText.isNotEmpty() || rawDesc.isNotEmpty()
        if (!hasLabel && !clickable && !editable && !checkable) return null

        return RawNode(
            order = order,
            text = rawText,
            desc = rawDesc,
            shortClass = shortClass,
            packageName = pkg,
            clickable = clickable || checkable,
            editable = editable,
            focused = focused,
            checked = checked,
            x1 = x1,
            y1 = y1,
            x2 = x2,
            y2 = y2,
        )
    }

    private fun deduplicateNodes(nodes: List<RawNode>): List<RawNode> {
        val seen = HashSet<String>(nodes.size)
        val out = ArrayList<RawNode>(nodes.size)
        for (node in nodes) {
            val key = "${node.x1},${node.y1},${node.x2},${node.y2}|${node.text}|${node.desc}"
            if (seen.add(key)) {
                out.add(node)
            }
        }
        return out
    }
}
