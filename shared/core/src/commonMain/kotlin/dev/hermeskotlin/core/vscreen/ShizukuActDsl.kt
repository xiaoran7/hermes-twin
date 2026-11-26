package dev.hermeskotlin.core.vscreen

/**
 * Pure-Kotlin parser and validator for `act` UI automation DSL steps executed by native Shizuku.
 *
 * Supported verbs (single-line, newline-separated, or semicolon-separated outside quotes):
 * - `tap <x> <y>` / `click <x> <y>` (also accepts `tap <x>,<y>`)
 * - `tap #<elemId>` / `click #<elemId>`
 * - `tap "<text>"` / `click "<text>"` (or unquoted text target)
 * - `swipe <x1> <y1> <x2> <y2> [durationMs]`
 * - `scroll down|up|left|right`
 * - `type "<text>"` (or `input "<text>"`)
 * - `key back|home|enter|recent|delete|tab|power|volume_up|volume_down|escape`
 * - `wait <ms>` (also accepts `wait <n>s` / `wait <n>ms`, clamped to `50..10_000` ms)
 */
object ShizukuActDsl {

    const val MAX_STEPS = 30
    const val MAX_COORD = 10_000
    const val MIN_SWIPE_DURATION_MS = 50
    const val MAX_SWIPE_DURATION_MS = 5_000
    const val DEFAULT_SWIPE_DURATION_MS = 320
    const val MIN_WAIT_MS = 50L
    const val MAX_WAIT_MS = 10_000L
    const val MAX_TYPE_CHARS = 1_000

    enum class ScrollDirection { DOWN, UP, LEFT, RIGHT }

    sealed interface Step {
        val raw: String

        data class TapPoint(val x: Int, val y: Int, override val raw: String) : Step
        data class TapElementId(val elementId: Int, override val raw: String) : Step
        data class TapText(val query: String, override val raw: String) : Step
        data class Swipe(
            val x1: Int,
            val y1: Int,
            val x2: Int,
            val y2: Int,
            val durationMs: Int,
            override val raw: String,
        ) : Step
        data class Scroll(val direction: ScrollDirection, override val raw: String) : Step
        data class TypeText(val text: String, override val raw: String) : Step
        data class Key(val name: String, val keyCode: Int, override val raw: String) : Step
        data class Wait(val durationMs: Long, override val raw: String) : Step
    }

    sealed interface ParseResult {
        data class Ok(val steps: List<Step>) : ParseResult
        data class Error(val lineNumber: Int, val message: String) : ParseResult
    }

    private val KEY_CODES: Map<String, Int> = mapOf(
        "back" to 4,
        "home" to 3,
        "enter" to 66,
        "return" to 66,
        "recent" to 187,
        "recents" to 187,
        "app_switch" to 187,
        "delete" to 67,
        "del" to 67,
        "backspace" to 67,
        "tab" to 61,
        "power" to 26,
        "volume_up" to 24,
        "vol_up" to 24,
        "volume_down" to 25,
        "vol_down" to 25,
        "escape" to 111,
        "esc" to 111,
        "paste" to 279,
    )

    private val SAFE_ASCII_INPUT_REGEX = Regex("^[A-Za-z0-9._:@/+=-]{1,200}$")

    /** True when [text] can be passed directly to `input text` without shell/IME Unicode issues. */
    fun isDirectAsciiInputSafe(text: String): Boolean = SAFE_ASCII_INPUT_REGEX.matches(text)

    /** Resolves an Android KeyEvent code from a symbolic key name, or null if unsupported. */
    fun resolveKeyCode(name: String): Int? = KEY_CODES[name.trim().lowercase()]

    /** Parses a single-line or multi-line DSL script into validated [Step] entries. */
    fun parse(script: String): ParseResult {
        val rawStatements = splitStatements(script)
        if (rawStatements.isEmpty()) {
            return ParseResult.Error(1, "No act steps provided.")
        }
        val steps = ArrayList<Step>(rawStatements.size)
        for ((index, statement) in rawStatements.withIndex()) {
            val lineNum = index + 1
            if (steps.size >= MAX_STEPS) {
                return ParseResult.Error(lineNum, "Exceeded maximum of $MAX_STEPS steps per act command.")
            }
            val parsed = parseStatement(statement, lineNum)
            if (parsed is ParseResult.Error) return parsed
            steps.add((parsed as SingleStep.Ok).step)
        }
        return ParseResult.Ok(steps)
    }

    private sealed interface SingleStep {
        data class Ok(val step: Step) : SingleStep
    }

    private fun parseStatement(statement: String, lineNum: Int): Any {
        val trimmed = statement.trim()
        val firstSpace = trimmed.indexOfFirst { it.isWhitespace() }
        val verb = (if (firstSpace < 0) trimmed else trimmed.substring(0, firstSpace)).lowercase()
        val rest = if (firstSpace < 0) "" else trimmed.substring(firstSpace + 1).trim()

        return when (verb) {
            "tap", "click" -> parseTap(rest, trimmed, lineNum)
            "swipe" -> parseSwipe(rest, trimmed, lineNum)
            "scroll" -> parseScroll(rest, trimmed, lineNum)
            "type", "input" -> parseType(rest, trimmed, lineNum)
            "key", "press" -> parseKey(rest, trimmed, lineNum)
            "wait", "sleep" -> parseWait(rest, trimmed, lineNum)
            "back", "home", "enter", "recent", "recents", "delete", "tab" -> {
                val code = KEY_CODES[verb] ?: return ParseResult.Error(lineNum, "Unsupported key: $verb")
                SingleStep.Ok(Step.Key(verb, code, trimmed))
            }
            else -> ParseResult.Error(lineNum, "Unsupported act verb: '$verb'")
        }
    }

    private fun parseTap(rest: String, raw: String, lineNum: Int): Any {
        if (rest.isEmpty()) {
            return ParseResult.Error(lineNum, "tap requires coordinates, #elementId, or \"text\".")
        }
        // Quoted text target: tap "Send"
        if (rest.startsWith('"') || rest.startsWith('\'')) {
            val unquoted = unquoteString(rest)
                ?: return ParseResult.Error(lineNum, "Unterminated quoted string in tap target.")
            if (unquoted.isEmpty()) {
                return ParseResult.Error(lineNum, "tap text target must not be empty.")
            }
            return SingleStep.Ok(Step.TapText(unquoted, raw))
        }
        // Element index target: tap #5
        if (rest.startsWith('#')) {
            val id = rest.substring(1).trim().toIntOrNull()
                ?: return ParseResult.Error(lineNum, "Invalid element id in '$rest'.")
            if (id <= 0 || id > 500) {
                return ParseResult.Error(lineNum, "Element id #$id is out of range (1..500).")
            }
            return SingleStep.Ok(Step.TapElementId(id, raw))
        }
        // Coordinate pair: tap 360 640 or tap 360,640
        val coordParts = rest.replace(',', ' ').split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (coordParts.size == 2) {
            val x = coordParts[0].toIntOrNull()
            val y = coordParts[1].toIntOrNull()
            if (x != null && y != null) {
                if (x !in 0..MAX_COORD || y !in 0..MAX_COORD) {
                    return ParseResult.Error(lineNum, "Tap coordinates ($x, $y) out of range 0..$MAX_COORD.")
                }
                return SingleStep.Ok(Step.TapPoint(x, y, raw))
            }
        }
        // Fallback: unquoted text label target (e.g., `tap Settings`)
        return SingleStep.Ok(Step.TapText(rest, raw))
    }

    private fun parseSwipe(rest: String, raw: String, lineNum: Int): Any {
        val parts = rest.replace(',', ' ').split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (parts.size !in 4..5) {
            return ParseResult.Error(lineNum, "swipe requires 4 coordinates and optional durationMs.")
        }
        val x1 = parts[0].toIntOrNull()
        val y1 = parts[1].toIntOrNull()
        val x2 = parts[2].toIntOrNull()
        val y2 = parts[3].toIntOrNull()
        if (x1 == null || y1 == null || x2 == null || y2 == null) {
            return ParseResult.Error(lineNum, "swipe coordinates must be integers.")
        }
        if (x1 !in 0..MAX_COORD || y1 !in 0..MAX_COORD || x2 !in 0..MAX_COORD || y2 !in 0..MAX_COORD) {
            return ParseResult.Error(lineNum, "swipe coordinates out of range 0..$MAX_COORD.")
        }
        val duration = if (parts.size == 5) {
            val parsedDuration = parseDurationMs(parts[4])
                ?: return ParseResult.Error(lineNum, "Invalid swipe duration: '${parts[4]}'.")
            parsedDuration.coerceIn(MIN_SWIPE_DURATION_MS.toLong(), MAX_SWIPE_DURATION_MS.toLong()).toInt()
        } else {
            DEFAULT_SWIPE_DURATION_MS
        }
        return SingleStep.Ok(Step.Swipe(x1, y1, x2, y2, duration, raw))
    }

    private fun parseScroll(rest: String, raw: String, lineNum: Int): Any {
        val token = rest.split(Regex("\\s+")).firstOrNull()?.lowercase().orEmpty()
        val dir = when (token) {
            "down" -> ScrollDirection.DOWN
            "up" -> ScrollDirection.UP
            "left" -> ScrollDirection.LEFT
            "right" -> ScrollDirection.RIGHT
            else -> return ParseResult.Error(lineNum, "scroll direction must be down, up, left, or right.")
        }
        return SingleStep.Ok(Step.Scroll(dir, raw))
    }

    private fun parseType(rest: String, raw: String, lineNum: Int): Any {
        if (rest.isEmpty()) {
            return ParseResult.Error(lineNum, "type requires text to enter.")
        }
        val text = if (rest.startsWith('"') || rest.startsWith('\'')) {
            unquoteString(rest) ?: return ParseResult.Error(lineNum, "Unterminated quoted string in type command.")
        } else {
            rest
        }
        if (text.isEmpty()) {
            return ParseResult.Error(lineNum, "type text must not be empty.")
        }
        if (text.length > MAX_TYPE_CHARS) {
            return ParseResult.Error(lineNum, "type text exceeds maximum of $MAX_TYPE_CHARS characters.")
        }
        return SingleStep.Ok(Step.TypeText(text, raw))
    }

    private fun parseKey(rest: String, raw: String, lineNum: Int): Any {
        val name = rest.split(Regex("\\s+")).firstOrNull()?.lowercase().orEmpty()
        if (name.isEmpty()) {
            return ParseResult.Error(lineNum, "key requires a key name (e.g. back, home, enter).")
        }
        val code = resolveKeyCode(name)
            ?: return ParseResult.Error(lineNum, "Unsupported key name: '$name'.")
        return SingleStep.Ok(Step.Key(name, code, raw))
    }

    private fun parseWait(rest: String, raw: String, lineNum: Int): Any {
        val token = rest.split(Regex("\\s+")).firstOrNull().orEmpty()
        val ms = parseDurationMs(token)
            ?: return ParseResult.Error(lineNum, "wait requires a numeric duration in ms or s (e.g. 500 or 2s).")
        return SingleStep.Ok(Step.Wait(ms.coerceIn(MIN_WAIT_MS, MAX_WAIT_MS), raw))
    }

    private fun parseDurationMs(token: String): Long? {
        val clean = token.trim().lowercase()
        if (clean.isEmpty()) return null
        return when {
            clean.endsWith("ms") -> clean.removeSuffix("ms").toLongOrNull()
            clean.endsWith("s") -> {
                val seconds = clean.removeSuffix("s").toDoubleOrNull() ?: return null
                if (!seconds.isFinite() || seconds < 0.0) return null
                val millis = seconds * 1_000.0
                if (!millis.isFinite() || millis > Long.MAX_VALUE.toDouble()) return null
                millis.toLong()
            }
            else -> clean.toLongOrNull()
        }?.takeIf { it >= 0L }
    }

    /** Splits a script on newlines and unquoted semicolons while skipping blank and `# comment` lines. */
    private fun splitStatements(script: String): List<String> {
        val out = mutableListOf<String>()
        val buf = StringBuilder()
        var quote: Char? = null
        var escaped = false

        fun flush() {
            val s = buf.toString().trim()
            buf.clear()
            if (s.isNotEmpty() && !s.startsWith("#")) {
                out.add(s)
            }
        }

        for (ch in script) {
            if (escaped) {
                buf.append(ch)
                escaped = false
                continue
            }
            if (quote != null) {
                if (ch == '\\') {
                    buf.append(ch)
                    escaped = true
                } else {
                    buf.append(ch)
                    if (ch == quote) quote = null
                }
                continue
            }
            when (ch) {
                '"' -> {
                    quote = ch
                    buf.append(ch)
                }
                '\'' -> {
                    // Only open a single-quoted string at a token boundary so contractions like `Can't` stay unquoted.
                    val prev = buf.lastOrNull()
                    if (prev == null || prev.isWhitespace() || prev in SINGLE_QUOTE_BOUNDARY_DELIMS) {
                        quote = ch
                    }
                    buf.append(ch)
                }
                '\n', '\r', ';' -> flush()
                else -> buf.append(ch)
            }
        }
        flush()
        return out
    }

    private val SINGLE_QUOTE_BOUNDARY_DELIMS = charArrayOf(',', '=', '(', '[')

    /** Decodes a matching `'...'` or `"..."` literal with basic `\"`, `\'`, `\\`, `\n`, `\t` escapes. */
    private fun unquoteString(raw: String): String? {
        if (raw.length < 2) return null
        val quote = raw.first()
        if (quote != '"' && quote != '\'') return null
        val out = StringBuilder(raw.length - 2)
        var escaped = false
        var i = 1
        while (i < raw.length) {
            val ch = raw[i]
            if (escaped) {
                when (ch) {
                    'n' -> out.append('\n')
                    't' -> out.append('\t')
                    'r' -> out.append('\r')
                    '\\', '"', '\'' -> out.append(ch)
                    else -> {
                        out.append('\\')
                        out.append(ch)
                    }
                }
                escaped = false
            } else if (ch == '\\') {
                escaped = true
            } else if (ch == quote) {
                // Allow trailing whitespace after closing quote, reject stray garbage.
                val trailing = raw.substring(i + 1).trim()
                return if (trailing.isEmpty()) out.toString() else null
            } else {
                out.append(ch)
            }
            i++
        }
        return null
    }
}
