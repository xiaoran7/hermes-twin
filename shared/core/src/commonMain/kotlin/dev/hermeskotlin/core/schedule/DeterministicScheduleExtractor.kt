package dev.hermeskotlin.core.schedule

/** Result of an unambiguous offline deterministic schedule parse. */
data class ExtractedSchedule(
    val title: String,
    val startEpochMs: Long,
    val endEpochMs: Long? = null,
    val leadMinutes: Int = 15,
    val domainCue: String? = null,
    val matchedDateText: String,
    val matchedTimeText: String,
)

/**
 * Pure-Kotlin offline Chinese + English schedule extractor (zero Android/JVM dependencies).
 *
 * Design principle: precision over recall. Only unambiguous date + explicit clock-time expressions
 * are extracted locally; vague or partial phrasing (e.g. "晚点再聊", "明天见") returns `null` so it
 * falls through to `NeedsReview` or opt-in Cloud Hermes semantic triage.
 */
object DeterministicScheduleExtractor {

    private data class DateMatch(
        val epochDay: Long,
        val raw: String,
        val impliedMeridiem: String? = null,
    )

    private data class TimeMatch(
        val startHour: Int,
        val startMinute: Int,
        val endHour: Int? = null,
        val endMinute: Int? = null,
        val raw: String,
        val startDayOffset: Int = 0,
        val endDayOffset: Int = 0,
    )

    private data class NormalizedHour(
        val hour: Int,
        val dayOffset: Int = 0,
    )

    private data class DomainRule(
        val cue: String,
        val leadMinutes: Int,
        val keywords: List<String>,
    )

    private val DOMAIN_RULES = listOf(
        DomainRule("航班", 120, listOf("航班", "值机", "登机", "起飞", "flight", "boarding")),
        DomainRule("高铁", 60, listOf("高铁", "动车", "火车", "列车", "车次", "检票", "train")),
        DomainRule("医院", 45, listOf("医院", "挂号", "门诊", "复诊", "体检", "牙医", "hospital", "clinic", "dentist")),
        DomainRule("面试", 30, listOf("面试", "笔试", "终面", "interview")),
        DomainRule("考试", 30, listOf("考试", "测验", "答辩", "exam")),
        DomainRule("截止", 60, listOf("截止", "截稿", "提交", "ddl", "deadline", "due")),
        DomainRule("账单", 60, listOf("账单", "还款", "缴费", "续费", "bill", "payment")),
        DomainRule("取件", 15, listOf("取件", "快递", "驿站", "丰巢", "parcel", "pickup")),
        DomainRule("会议", 15, listOf("组会", "例会", "会议", "开会", "评审", "同步会", "meeting", "standup", "sync")),
    )

    private val ISO_DATE_RE = Regex("""(?<!\d)(\d{4})[-/年](\d{1,2})[-/月](\d{1,2})(?!\d)[日号]?""")
    private val CN_MONTH_DAY_RE = Regex("""(?<!\d)(\d{1,2})月(\d{1,2})(?!\d)[日号]""")
    private val EN_MONTH_DAY_RE = Regex(
        """\b(jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|jun(?:e)?|jul(?:y)?|aug(?:ust)?|sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)\.?\s+(\d{1,2})(?:st|nd|rd|th)?(?:,\s*(\d{4}))?\b""",
        RegexOption.IGNORE_CASE,
    )
    private val CN_NEXT_WEEKDAY_RE = Regex("""下(?:周|星期)([一二三四五六日天])""")
    private val CN_THIS_WEEKDAY_RE = Regex("""(?:本|这)(?:周|星期)([一二三四五六日天])""")
    private val CN_BARE_WEEKDAY_RE = Regex("""(?<!上)(?<!上个)(?:周|星期)([一二三四五六日天])""")
    private val EN_NEXT_WEEKDAY_RE = Regex(
        """\bnext\s+(monday|tuesday|wednesday|thursday|friday|saturday|sunday)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val CN_RELATIVE_DAY_RE = Regex("""(大后天|后天|后日|明天|明日|明早|明晚|今天|今日|今早|今晚)""")
    private val EN_RELATIVE_DAY_RE = Regex("""\b(tomorrow|today|tonight)\b""", RegexOption.IGNORE_CASE)

    private val COLON_TIME_RE = Regex(
        """(?:(凌晨|早上|上午|中午|下午|傍晚|晚上|今晚|明早|明晚)\s*)?(?<!\d)(\d{1,2}):(\d{2})(?!\d)(?:\s*(am|pm)\b)?(?:\s*(?:-|~|至|到)\s*(?:(凌晨|早上|上午|中午|下午|傍晚|晚上)\s*)?(?<!\d)(\d{1,2}):(\d{2})(?!\d)(?:\s*(am|pm)\b)?)?""",
        RegexOption.IGNORE_CASE,
    )

    private const val CN_NON_MINUTE_FOLLOW =
        """\d分号楼层室座栋排位个人名条次天日月年周元块万千百亿折倍米斤克件套张份本台辆架班期届级步项点时小秒%％"""
    private const val CN_HOUR_PATTERN = """(?<![\d第])(\d{1,2}|[零一二两三四五六七八九十]{1,3})"""
    private const val CN_DOT_GUARD = """(?:点(?!赞|击|积分|要求|建议|经验|关注)|时)"""
    private const val CN_MINUTE_PATTERN =
        """(?:(半)|(一刻)|(三刻)|[整钟]|(\d{1,2}|零[一二三四五六七八九]|[一二三四五六七八九]?十[一二三四五六七八九]?|[一二三四五六七八九])\s*分(?!钟)|(0\d|[1-5]\d|零[一二三四五六七八九]|[一二三四五]?十[一二三四五六七八九]?)(?![$CN_NON_MINUTE_FOLLOW]))?"""

    private val CN_SPOKEN_TIME_RE = Regex(
        """(?:(凌晨|早上|上午|中午|下午|傍晚|晚上|今晚|明早|明晚)\s*)?$CN_HOUR_PATTERN\s*$CN_DOT_GUARD$CN_MINUTE_PATTERN(?:\s*(?:-|~|至|到)\s*(?:(凌晨|早上|上午|中午|下午|傍晚|晚上)\s*)?$CN_HOUR_PATTERN\s*$CN_DOT_GUARD$CN_MINUTE_PATTERN)?""",
    )

    // Matches shared-meridiem English ranges like "2-4pm", "2:30-4pm", "9 to 11am".
    private val EN_AMPM_TRAILING_RANGE_RE = Regex(
        """(?<!\d)(\d{1,2})(?::(\d{2})(?!\d))?\s*(?:-|~|to)\s*(?<!\d)(\d{1,2})(?::(\d{2})(?!\d))?\s*(am|pm)\b""",
        RegexOption.IGNORE_CASE,
    )

    // Matches leading-meridiem English times & ranges like "2:30pm - 4pm", "10am - 12", "3:30 pm".
    private val EN_AMPM_TIME_RE = Regex(
        """(?<!\d)(\d{1,2})(?::(\d{2})(?!\d))?\s*(am|pm)\b(?:\s*(?:-|~|to)\s*(?<!\d)(\d{1,2})(?::(\d{2})(?!\d))?(?!\d)(?:\s*(am|pm)\b)?)?""",
        RegexOption.IGNORE_CASE,
    )

    private val GENERIC_TITLES = setOf("通知", "提醒", "消息", "微信", "短信", "日历", "邮件", "notification", "reminder")

    /**
     * Attempts to extract one unambiguous event from ([title], [body]) relative to [nowEpochMs]
     * in timezone offset [tzOffsetMinutes] (e.g. `480` for UTC+8). Returns `null` when ambiguous.
     */
    fun extract(
        title: String,
        body: String,
        nowEpochMs: Long,
        tzOffsetMinutes: Int = 480,
    ): ExtractedSchedule? {
        val cleanTitle = normalize(title)
        val cleanBody = normalize(body)
        val combined = listOf(cleanTitle, cleanBody).filter { it.isNotEmpty() }.joinToString(" ")
        if (combined.isBlank()) return null

        val nowCivil = ScheduleCalendarMath.toCivil(nowEpochMs, tzOffsetMinutes)
        val dateMatch = matchDate(combined, nowCivil) ?: return null
        val timeMatch = matchTime(combined, dateMatch.impliedMeridiem) ?: return null

        val startDate = ScheduleCalendarMath.civilFromEpochDay(dateMatch.epochDay + timeMatch.startDayOffset)
        val startEpochMs = ScheduleCalendarMath.toEpochMs(
            year = startDate.year,
            month = startDate.month,
            day = startDate.day,
            hour = timeMatch.startHour,
            minute = timeMatch.startMinute,
            tzOffsetMinutes = tzOffsetMinutes,
        )

        val endEpochMs = if (timeMatch.endHour != null && timeMatch.endMinute != null) {
            val endDate = ScheduleCalendarMath.civilFromEpochDay(dateMatch.epochDay + timeMatch.endDayOffset)
            val rawEnd = ScheduleCalendarMath.toEpochMs(
                year = endDate.year,
                month = endDate.month,
                day = endDate.day,
                hour = timeMatch.endHour,
                minute = timeMatch.endMinute,
                tzOffsetMinutes = tzOffsetMinutes,
            )
            if (rawEnd > startEpochMs) rawEnd else null
        } else {
            null
        }

        val lower = combined.lowercase()
        val domain = DOMAIN_RULES.firstOrNull { rule -> rule.keywords.any { it in lower } }
        val eventTitle = buildEventTitle(cleanTitle, cleanBody, dateMatch.raw, timeMatch.raw, domain?.cue)

        return ExtractedSchedule(
            title = eventTitle,
            startEpochMs = startEpochMs,
            endEpochMs = endEpochMs,
            leadMinutes = domain?.leadMinutes ?: 15,
            domainCue = domain?.cue,
            matchedDateText = dateMatch.raw,
            matchedTimeText = timeMatch.raw,
        )
    }

    private fun matchDate(text: String, now: CivilDateTime): DateMatch? {
        for (m in ISO_DATE_RE.findAll(text)) {
            val y = m.groupValues[1].toIntOrNull() ?: continue
            val mo = m.groupValues[2].toIntOrNull() ?: continue
            val d = m.groupValues[3].toIntOrNull() ?: continue
            if (ScheduleCalendarMath.isValidCivilDate(y, mo, d)) {
                return DateMatch(ScheduleCalendarMath.daysFromCivil(y, mo, d), m.value)
            }
        }

        for (m in CN_MONTH_DAY_RE.findAll(text)) {
            val mo = m.groupValues[1].toIntOrNull() ?: continue
            val d = m.groupValues[2].toIntOrNull() ?: continue
            val epochDay = resolveMonthDay(now, mo, d) ?: continue
            return DateMatch(epochDay, m.value)
        }

        for (m in EN_MONTH_DAY_RE.findAll(text)) {
            val mo = parseEnglishMonth(m.groupValues[1]) ?: continue
            val d = m.groupValues[2].toIntOrNull() ?: continue
            val explicitYear = m.groupValues[3].toIntOrNull()
            val epochDay = if (explicitYear != null) {
                if (!ScheduleCalendarMath.isValidCivilDate(explicitYear, mo, d)) continue
                ScheduleCalendarMath.daysFromCivil(explicitYear, mo, d)
            } else {
                resolveMonthDay(now, mo, d) ?: continue
            }
            return DateMatch(epochDay, m.value)
        }

        for (m in CN_NEXT_WEEKDAY_RE.findAll(text)) {
            val targetDow = parseChineseWeekday(m.groupValues[1]) ?: continue
            val delta = (7 - now.dayOfWeek) + targetDow
            return DateMatch(now.epochDay + delta, m.value)
        }

        for (m in CN_THIS_WEEKDAY_RE.findAll(text)) {
            val targetDow = parseChineseWeekday(m.groupValues[1]) ?: continue
            val delta = targetDow - now.dayOfWeek
            return DateMatch(now.epochDay + delta, m.value)
        }

        for (m in CN_RELATIVE_DAY_RE.findAll(text)) {
            val word = m.groupValues[1]
            val (offset, meridiem) = when (word) {
                "今天", "今日" -> 0L to null
                "今早" -> 0L to "早上"
                "今晚" -> 0L to "今晚"
                "明天", "明日" -> 1L to null
                "明早" -> 1L to "早上"
                "明晚" -> 1L to "明晚"
                "后天", "后日" -> 2L to null
                "大后天" -> 3L to null
                else -> continue
            }
            return DateMatch(now.epochDay + offset, word, impliedMeridiem = meridiem)
        }

        for (m in EN_NEXT_WEEKDAY_RE.findAll(text)) {
            val targetDow = parseEnglishWeekday(m.groupValues[1]) ?: continue
            val delta = (7 - now.dayOfWeek) + targetDow
            return DateMatch(now.epochDay + delta, m.value)
        }

        for (m in EN_RELATIVE_DAY_RE.findAll(text)) {
            val lower = m.groupValues[1].lowercase()
            val (offset, meridiem) = when (lower) {
                "today" -> 0L to null
                "tonight" -> 0L to "tonight"
                "tomorrow" -> 1L to null
                else -> continue
            }
            return DateMatch(now.epochDay + offset, m.value, impliedMeridiem = meridiem)
        }

        for (m in CN_BARE_WEEKDAY_RE.findAll(text)) {
            val targetDow = parseChineseWeekday(m.groupValues[1]) ?: continue
            val delta = (targetDow - now.dayOfWeek + 7) % 7
            return DateMatch(now.epochDay + delta, m.value)
        }

        return null
    }

    private fun resolveMonthDay(now: CivilDateTime, month: Int, day: Int): Long? {
        if (ScheduleCalendarMath.isValidCivilDate(now.year, month, day)) {
            val candidate = ScheduleCalendarMath.daysFromCivil(now.year, month, day)
            if (candidate >= now.epochDay - 30L) return candidate
        }
        val nextYear = now.year + 1
        return if (ScheduleCalendarMath.isValidCivilDate(nextYear, month, day)) {
            ScheduleCalendarMath.daysFromCivil(nextYear, month, day)
        } else {
            null
        }
    }

    private fun matchTime(text: String, impliedMeridiem: String?): TimeMatch? {
        for (m in EN_AMPM_TRAILING_RANGE_RE.findAll(text)) {
            val startRawHour = m.groupValues[1].toIntOrNull() ?: continue
            val startMinute = m.groupValues[2].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
            val endRawHour = m.groupValues[3].toIntOrNull() ?: continue
            val endMinute = m.groupValues[4].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
            val sharedMeridiem = m.groupValues[5]
            if (startRawHour !in 1..12 || endRawHour !in 1..12 || startMinute !in 0..59 || endMinute !in 0..59) continue
            val endNorm = normalizeHour(endRawHour, sharedMeridiem, allowBareLowHour = true) ?: continue
            val startCandidate = normalizeHour(startRawHour, sharedMeridiem, allowBareLowHour = true) ?: continue
            val startNorm = if (sharedMeridiem.equals("pm", ignoreCase = true) &&
                startRawHour in 1..11 &&
                startCandidate.hour > endNorm.hour
            ) {
                NormalizedHour(startRawHour, 0)
            } else {
                startCandidate
            }
            return TimeMatch(
                startHour = startNorm.hour,
                startMinute = startMinute,
                endHour = endNorm.hour,
                endMinute = endMinute,
                raw = m.value.trim(),
                startDayOffset = startNorm.dayOffset,
                endDayOffset = endNorm.dayOffset,
            )
        }

        for (m in EN_AMPM_TIME_RE.findAll(text)) {
            val rawHour = m.groupValues[1].toIntOrNull() ?: continue
            val rawMinute = m.groupValues[2].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
            val meridiem = m.groupValues[3]
            if (rawHour !in 1..12 || rawMinute !in 0..59) continue
            val startNorm = if (rawHour == 12 && meridiem.equals("am", ignoreCase = true) && impliedMeridiem == "tonight") {
                NormalizedHour(0, dayOffset = 1)
            } else {
                normalizeHour(rawHour, meridiem, allowBareLowHour = true) ?: continue
            }

            val endRawHour = m.groupValues[4].toIntOrNull()
            val endNorm = if (endRawHour != null && endRawHour in 1..12) {
                val em = m.groupValues[5].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
                if (em in 0..59) {
                    val endMeridiemExplicit = m.groupValues[6]
                    val eh = resolveEnglishRangeEndHour(endRawHour, endMeridiemExplicit, meridiem, startNorm)
                    eh?.let { it to em }
                } else {
                    null
                }
            } else {
                null
            }
            return TimeMatch(
                startHour = startNorm.hour,
                startMinute = rawMinute,
                endHour = endNorm?.first?.hour,
                endMinute = endNorm?.second,
                raw = m.value.trim(),
                startDayOffset = startNorm.dayOffset,
                endDayOffset = endNorm?.first?.dayOffset ?: startNorm.dayOffset,
            )
        }

        for (m in COLON_TIME_RE.findAll(text)) {
            val meridiem = m.groupValues[1].ifBlank { m.groupValues[4].ifBlank { impliedMeridiem.orEmpty() } }
            val rawHour = m.groupValues[2].toIntOrNull() ?: continue
            val rawMinute = m.groupValues[3].toIntOrNull() ?: continue
            if (rawMinute !in 0..59) continue
            val startNorm = normalizeHour(rawHour, meridiem, allowBareLowHour = true) ?: continue

            val endRawHour = m.groupValues[6].toIntOrNull()
            val endRawMin = m.groupValues[7].toIntOrNull()
            val endNorm = if (endRawHour != null && endRawMin != null && endRawMin in 0..59) {
                val endMeridiem = m.groupValues[5].ifBlank { m.groupValues[8].ifBlank { meridiem } }
                normalizeEndHour(endRawHour, endMeridiem, startNorm)?.let { it to endRawMin }
            } else {
                null
            }
            return TimeMatch(
                startHour = startNorm.hour,
                startMinute = rawMinute,
                endHour = endNorm?.first?.hour,
                endMinute = endNorm?.second,
                raw = m.value.trim(),
                startDayOffset = startNorm.dayOffset,
                endDayOffset = endNorm?.first?.dayOffset ?: startNorm.dayOffset,
            )
        }

        for (m in CN_SPOKEN_TIME_RE.findAll(text)) {
            val meridiem = m.groupValues[1].ifBlank { impliedMeridiem.orEmpty() }
            val rawHour = parseCnOrInt(m.groupValues[2]) ?: continue
            val startMinute = parseSpokenMinute(
                half = m.groupValues[3],
                q1 = m.groupValues[4],
                q3 = m.groupValues[5],
                numeric = m.groupValues[6].ifEmpty { m.groupValues[7] },
            ) ?: continue
            val startNorm = normalizeHour(rawHour, meridiem, allowBareLowHour = false) ?: continue

            val endRawHour = parseCnOrInt(m.groupValues[9])
            val endNorm = if (endRawHour != null) {
                val em = parseSpokenMinute(
                    half = m.groupValues[10],
                    q1 = m.groupValues[11],
                    q3 = m.groupValues[12],
                    numeric = m.groupValues[13].ifEmpty { m.groupValues[14] },
                )
                val endMeridiem = m.groupValues[8].ifBlank { meridiem }
                if (em != null) normalizeEndHour(endRawHour, endMeridiem, startNorm)?.let { it to em } else null
            } else {
                null
            }
            return TimeMatch(
                startHour = startNorm.hour,
                startMinute = startMinute,
                endHour = endNorm?.first?.hour,
                endMinute = endNorm?.second,
                raw = m.value.trim(),
                startDayOffset = startNorm.dayOffset,
                endDayOffset = endNorm?.first?.dayOffset ?: startNorm.dayOffset,
            )
        }

        return null
    }

    private fun normalizeHour(rawHour: Int, meridiem: String, allowBareLowHour: Boolean): NormalizedHour? {
        if (rawHour !in 0..23) return null
        val m = meridiem.trim().lowercase()
        return when (m) {
            "晚上", "今晚", "明晚", "tonight" -> when {
                rawHour in 1..11 -> NormalizedHour(rawHour + 12)
                rawHour == 12 || rawHour == 0 -> NormalizedHour(0, dayOffset = 1)
                rawHour in 13..23 -> NormalizedHour(rawHour)
                else -> null
            }
            "下午", "傍晚", "pm" -> when {
                rawHour in 1..11 -> NormalizedHour(rawHour + 12)
                rawHour in 12..23 -> NormalizedHour(rawHour)
                else -> null
            }
            "中午" -> when {
                rawHour in 1..5 -> NormalizedHour(rawHour + 12)
                rawHour in 11..14 -> NormalizedHour(rawHour)
                else -> NormalizedHour(rawHour)
            }
            "凌晨", "am" -> when {
                rawHour == 12 -> NormalizedHour(0)
                rawHour in 0..11 -> NormalizedHour(rawHour)
                else -> null
            }
            "早上", "上午", "今早", "明早" -> NormalizedHour(rawHour)
            "" -> if (!allowBareLowHour && rawHour in 1..6) null else NormalizedHour(rawHour)
            else -> NormalizedHour(rawHour)
        }
    }

    private fun resolveEnglishRangeEndHour(
        endRawHour: Int,
        endMeridiemExplicit: String,
        startMeridiem: String,
        start: NormalizedHour,
    ): NormalizedHour? {
        if (endMeridiemExplicit.isNotEmpty()) {
            return normalizeHour(endRawHour, endMeridiemExplicit, allowBareLowHour = true)
        }
        if (endRawHour == 12) {
            return if (start.hour < 12 && start.dayOffset == 0) {
                NormalizedHour(12, dayOffset = 0)
            } else {
                NormalizedHour(0, dayOffset = start.dayOffset + 1)
            }
        }
        return normalizeEndHour(endRawHour, startMeridiem, start)
    }

    private fun normalizeEndHour(rawHour: Int, meridiem: String, start: NormalizedHour): NormalizedHour? {
        if (start.dayOffset > 0 && rawHour in 1..6) {
            return NormalizedHour(rawHour, dayOffset = start.dayOffset)
        }
        val base = normalizeHour(rawHour, meridiem, allowBareLowHour = true) ?: return null
        return if (base.dayOffset == start.dayOffset && base.hour < start.hour && rawHour in 1..11 && base.hour + 12 <= 23) {
            NormalizedHour(base.hour + 12, dayOffset = base.dayOffset)
        } else {
            base
        }
    }

    private fun parseSpokenMinute(half: String, q1: String, q3: String, numeric: String): Int? = when {
        half.isNotEmpty() -> 30
        q1.isNotEmpty() -> 15
        q3.isNotEmpty() -> 45
        numeric.isNotEmpty() -> parseCnOrInt(numeric)?.takeIf { it in 0..59 }
        else -> 0
    }

    private fun parseCnOrInt(raw: String): Int? {
        if (raw.isBlank()) return null
        raw.toIntOrNull()?.let { return it }
        if (raw.length == 2 && raw[0] == '零') {
            return parseSingleCnDigit(raw.substring(1))
        }
        return when (raw) {
            "零" -> 0
            "一" -> 1
            "二", "两" -> 2
            "三" -> 3
            "四" -> 4
            "五" -> 5
            "六" -> 6
            "七" -> 7
            "八" -> 8
            "九" -> 9
            "十" -> 10
            else -> {
                if ('十' in raw) {
                    val parts = raw.split('十')
                    if (parts.size != 2) return null
                    val tens = if (parts[0].isEmpty()) 1 else parseSingleCnDigit(parts[0]) ?: return null
                    val ones = if (parts[1].isEmpty()) 0 else parseSingleCnDigit(parts[1]) ?: return null
                    tens * 10 + ones
                } else {
                    null
                }
            }
        }
    }

    private fun parseSingleCnDigit(s: String): Int? = when (s) {
        "零" -> 0
        "一" -> 1
        "二", "两" -> 2
        "三" -> 3
        "四" -> 4
        "五" -> 5
        "六" -> 6
        "七" -> 7
        "八" -> 8
        "九" -> 9
        else -> null
    }

    private fun parseChineseWeekday(ch: String): Int? = when (ch) {
        "一" -> 1
        "二" -> 2
        "三" -> 3
        "四" -> 4
        "五" -> 5
        "六" -> 6
        "日", "天" -> 7
        else -> null
    }

    private fun parseEnglishWeekday(word: String): Int? = when (word.lowercase()) {
        "monday" -> 1
        "tuesday" -> 2
        "wednesday" -> 3
        "thursday" -> 4
        "friday" -> 5
        "saturday" -> 6
        "sunday" -> 7
        else -> null
    }

    private fun parseEnglishMonth(abbr: String): Int? = when (abbr.lowercase().take(3)) {
        "jan" -> 1
        "feb" -> 2
        "mar" -> 3
        "apr" -> 4
        "may" -> 5
        "jun" -> 6
        "jul" -> 7
        "aug" -> 8
        "sep" -> 9
        "oct" -> 10
        "nov" -> 11
        "dec" -> 12
        else -> null
    }

    private fun buildEventTitle(
        title: String,
        body: String,
        matchedDate: String,
        matchedTime: String,
        domainCue: String?,
    ): String {
        val tokens = listOf(matchedDate, matchedTime).filter { it.isNotBlank() }.sortedByDescending { it.length }
        fun stripTokens(s: String): String = tokens
            .fold(s) { acc, token -> acc.replace(token, " ") }
            .replace(Regex("""\s+"""), " ")
            .trim(' ', ',', '，', '.', '。', ':', '：', '-', '—', '|', '·', '!', '！')

        val strippedTitle = stripTokens(title)
        val strippedBody = stripTokens(body)
        val titleIsGeneric = title.isBlank() || title.trim().lowercase() in GENERIC_TITLES

        val candidate = when {
            !titleIsGeneric && strippedTitle.isNotBlank() && strippedBody.isNotBlank() &&
                !strippedBody.contains(strippedTitle, ignoreCase = true) &&
                strippedTitle.length <= 24 -> "$strippedTitle · $strippedBody"
            !titleIsGeneric && strippedTitle.isNotBlank() -> strippedTitle
            strippedBody.isNotBlank() -> strippedBody
            !domainCue.isNullOrBlank() -> domainCue
            else -> title.ifBlank { body }
        }
        return candidate.trim().take(80).ifBlank { domainCue ?: "日程提醒" }
    }

    private fun normalize(raw: String): String {
        if (raw.isBlank()) return ""
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            sb.append(
                when (ch) {
                    in '０'..'９' -> ('0'.code + (ch.code - '０'.code)).toChar()
                    '：' -> ':'
                    '～', '—', '–' -> '-'
                    '\n', '\r', '\t' -> ' '
                    else -> ch
                },
            )
        }
        return sb.toString().replace(Regex("""\s+"""), " ").trim()
    }
}
