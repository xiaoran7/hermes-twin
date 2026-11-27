package dev.hermeskotlin.core.schedule

import kotlinx.serialization.Serializable

/** How the Android notification listener admits notifications before anything reaches the spool. */
@Serializable
enum class CaptureMode(val wire: String) {
    All("all"),
    Allowlist("allowlist"),
}

/** Dual-lane routing: urgent notifications drain immediately; routine ones wait for batch ticks. */
@Serializable
enum class CaptureLane {
    Urgent,
    Batch,
}

/** Lifecycle of a captured notification inside the local ledger. */
@Serializable
enum class CaptureState {
    Queued,
    EventCreated,
    Filtered,
    Deduplicated,
    NeedsReview,
    Resolved,
}

/** Supported human-confirmed schedule proposal mutations (matches cloud schedule_tools.py). */
@Serializable
enum class ProposalKind(val wire: String) {
    Create("create"),
    Reschedule("reschedule"),
    Cancel("cancel"),
    Todo("todo");

    companion object {
        fun fromWire(value: String?): ProposalKind? =
            entries.firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) }
    }
}

/** Confirmation state of a cloud-proposed schedule change. */
@Serializable
enum class ProposalState {
    Pending,
    Accepted,
    Dismissed;

    companion object {
        fun fromWire(value: String?): ProposalState = when (value?.trim()?.lowercase()) {
            "approved", "accepted" -> Accepted
            "rejected", "dismissed" -> Dismissed
            else -> Pending
        }
    }
}

/**
 * Policy governing notification capture, split authorization, filtering, and cloud triage.
 *
 * Security invariant: [allowedPackages] (read notifications) and [autoEventPackages]
 * (auto-create local schedule events) are strictly separated. Reading notifications NEVER
 * implicitly grants automatic calendar writes.
 */
@Serializable
data class NotifPolicyConfig(
    val captureMode: CaptureMode = CaptureMode.Allowlist,
    val allowedPackages: Set<String> = emptySet(),
    val autoEventPackages: Set<String> = emptySet(),
    /** Default-safe false: captures stay local_only unless the user explicitly enables cloud triage. */
    val cloudTriageEnabled: Boolean = false,
    val urgentKeywords: List<String> = DEFAULT_URGENT_KEYWORDS,
    val filterPatterns: List<String> = DEFAULT_FILTER_PATTERNS,
    val batchIntervalMinutes: Int = 15,
    val dailyAutoCapPerApp: Int = 10,
) {
    /** Whether notifications from [packageName] are permitted to be read and stored locally. */
    fun isCaptureAllowed(packageName: String): Boolean = when (captureMode) {
        CaptureMode.All -> packageName.isNotBlank()
        CaptureMode.Allowlist -> packageName in allowedPackages
    }

    /**
     * Whether unambiguous offline parses from [packageName] may automatically create local events.
     * Requires BOTH read permission AND explicit per-app auto-event consent.
     */
    fun isAutoEventAllowed(packageName: String): Boolean =
        packageName in autoEventPackages && isCaptureAllowed(packageName)

    companion object {
        val DEFAULT_URGENT_KEYWORDS = listOf(
            "航班", "值机", "登机", "高铁", "列车", "检票", "改签", "延误",
            "取消", "面试", "紧急", "截止", "会议", "开会", "组会",
            "flight", "boarding", "delayed", "cancelled", "canceled",
            "rescheduled", "urgent", "interview", "deadline", "meeting",
        )

        val DEFAULT_FILTER_PATTERNS = listOf(
            "验证码", "校验码", "动态密码", "短信验证", "verification code",
            "one-time password", "优惠券", "满减", "促销", "广告",
        )
    }
}

/**
 * A single captured device notification recorded in the local ledger.
 *
 * Privacy invariant: [localOnly] is stamped immutably at intake time from `!policy.cloudTriageEnabled`.
 * Turning `cloudTriageEnabled` ON later MUST NEVER backfill or upload captures stamped `localOnly = true`.
 */
@Serializable
data class NotificationCapture(
    val id: String,
    val packageName: String,
    val appLabel: String = "",
    val title: String,
    val body: String,
    val postedAtMs: Long,
    val capturedAtMs: Long,
    val lane: CaptureLane,
    val state: CaptureState = CaptureState.Queued,
    val localOnly: Boolean,
    val contentHash: String,
    val statusReason: String = "",
    val createdEventId: String? = null,
    val cloudSubmitted: Boolean = false,
)

/** Local schedule item owned by the phone and mirrored into Android's AlarmManager. */
@Serializable
data class ScheduleEvent(
    val id: String,
    val title: String,
    val startEpochMs: Long,
    val endEpochMs: Long? = null,
    val leadMinutes: Int = 15,
    val sourcePackage: String? = null,
    val sourceCaptureId: String? = null,
    val notes: String = "",
    val cancelled: Boolean = false,
    val localOnly: Boolean = false,
)

/**
 * A cloud-generated proposal awaiting explicit human confirmation on the phone.
 * Mirrors `ScheduleProposal` in `cloud/hermes-phone-twin/phone_twin/schedule_tools.py`.
 */
@Serializable
data class ScheduleProposal(
    val id: String,
    val kind: ProposalKind,
    val title: String,
    val startIso: String,
    val endIso: String? = null,
    val originalEventId: String? = null,
    val confidence: Double,
    val reason: String,
    val sourceCaptureId: String? = null,
    val state: ProposalState = ProposalState.Pending,
    val createdAtMs: Long,
    /** Whether the user's Accepted/Dismissed decision has been acknowledged by Cloud Hermes. */
    val decisionSyncedToCloud: Boolean = true,
)

/** Summary of a spool drain + optional cloud sync cycle surfaced to UI callers. */
data class ScheduleDrainSummary(
    val drainedFiles: Int,
    val cloudSyncAttempted: Boolean = false,
    val cloudSyncSucceeded: Boolean = true,
    val cloudSyncError: String? = null,
)

/** Platform bridge draining OS notification disk spool files into [ScheduleRepository]. */
interface ScheduleSpoolDrainer {
    suspend fun drainNow(triggerCloudSync: Boolean? = null, tzOffsetMinutes: Int): Int

    suspend fun drainAndSyncNow(
        triggerCloudSync: Boolean? = null,
        tzOffsetMinutes: Int,
    ): ScheduleDrainSummary {
        val count = drainNow(triggerCloudSync = triggerCloudSync, tzOffsetMinutes = tzOffsetMinutes)
        return if (count < 0) {
            ScheduleDrainSummary(
                drainedFiles = 0,
                cloudSyncAttempted = true,
                cloudSyncSucceeded = false,
            )
        } else {
            ScheduleDrainSummary(drainedFiles = count)
        }
    }
}

/** No-op spool drainer for tests and non-Android targets. */
object NoOpScheduleSpoolDrainer : ScheduleSpoolDrainer {
    override suspend fun drainNow(triggerCloudSync: Boolean?, tzOffsetMinutes: Int): Int = 0
}

/** Honest accounting of spool overflow markers and quarantined unparseable spool files. */
@Serializable
data class IntakeLossReport(
    val overflowCount: Int = 0,
    val undeliverableCount: Int = 0,
    val atLeastOverflow: Boolean = false,
) {
    val hasLoss: Boolean get() = overflowCount > 0 || undeliverableCount > 0
}

/** Combined immutable UI & domain state snapshot exposed by [ScheduleRepository]. */
@Serializable
data class ScheduleState(
    val policy: NotifPolicyConfig = NotifPolicyConfig(),
    val events: List<ScheduleEvent> = emptyList(),
    val proposals: List<ScheduleProposal> = emptyList(),
    val captures: List<NotificationCapture> = emptyList(),
    val lossReport: IntakeLossReport = IntakeLossReport(),
    val sevenDayAutoCounts: Map<String, Int> = emptyMap(),
    val lastCloudSyncMs: Long? = null,
)

/** Pure-Kotlin civil date/time tuple used across commonMain schedule logic without JVM dependencies. */
data class CivilDateTime(
    val year: Int,
    val month: Int,
    val day: Int,
    val hour: Int,
    val minute: Int,
    val second: Int = 0,
    val epochDay: Long,
    /** ISO day of week: 1 = Monday .. 7 = Sunday. */
    val dayOfWeek: Int,
)

/**
 * Pure-Kotlin Gregorian calendar & ISO-8601 conversions based on Howard Hinnant's civil-from-days
 * and days-from-civil formulas. Works identically across commonMain, Android, and host unit tests.
 */
object ScheduleCalendarMath {
    const val MILLIS_PER_MINUTE = 60_000L
    const val MILLIS_PER_HOUR = 3_600_000L
    const val MILLIS_PER_DAY = 86_400_000L

    private val ISO_REGEX = Regex(
        """^(\d{4})-(\d{2})-(\d{2})(?:[T ](\d{2}):(\d{2})(?::(\d{2}))?(?:\.\d+)?)?(Z|[+-]\d{2}:?\d{2})?$""",
    )

    fun isLeapYear(year: Int): Boolean =
        (year % 4 == 0 && year % 100 != 0) || (year % 400 == 0)

    fun daysInMonth(year: Int, month: Int): Int = when (month) {
        1, 3, 5, 7, 8, 10, 12 -> 31
        4, 6, 9, 11 -> 30
        2 -> if (isLeapYear(year)) 29 else 28
        else -> 0
    }

    fun isValidCivilDate(year: Int, month: Int, day: Int): Boolean =
        year in 1970..2200 && month in 1..12 && day in 1..daysInMonth(year, month)

    /** Days since 1970-01-01 for a valid Gregorian date. */
    fun daysFromCivil(year: Int, month: Int, day: Int): Long {
        val yr = if (month <= 2) year - 1 else year
        val era = (if (yr >= 0) yr else yr - 399) / 400
        val yoe = yr - era * 400
        val mp = month + if (month > 2) -3 else 9
        val doy = (153 * mp + 2) / 5 + day - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146_097L + doe - 719_468L
    }

    /** ISO weekday (1 = Monday .. 7 = Sunday) from [epochDay] where 0 = 1970-01-01 (Thursday). */
    fun dayOfWeekFromEpochDay(epochDay: Long): Int =
        (((epochDay + 3L) % 7L + 7L) % 7L).toInt() + 1

    /** Converts [epochDay] + time-of-day into a [CivilDateTime]. */
    fun civilFromEpochDay(epochDay: Long, hour: Int = 0, minute: Int = 0, second: Int = 0): CivilDateTime {
        val z = epochDay + 719_468L
        val era = (if (z >= 0) z else z - 146_096L) / 146_097L
        val doe = (z - era * 146_097L).toInt()
        val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
        val y = yoe + era.toInt() * 400
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val day = doy - (153 * mp + 2) / 5 + 1
        val month = mp + if (mp < 10) 3 else -9
        val year = y + if (month <= 2) 1 else 0
        return CivilDateTime(
            year = year,
            month = month,
            day = day,
            hour = hour,
            minute = minute,
            second = second,
            epochDay = epochDay,
            dayOfWeek = dayOfWeekFromEpochDay(epochDay),
        )
    }

    /** Converts UTC [epochMs] to local [CivilDateTime] at [tzOffsetMinutes]. */
    fun toCivil(epochMs: Long, tzOffsetMinutes: Int): CivilDateTime {
        val localMs = epochMs + tzOffsetMinutes * MILLIS_PER_MINUTE
        val epochDay = floorDiv(localMs, MILLIS_PER_DAY)
        val msOfDay = localMs - epochDay * MILLIS_PER_DAY
        val totalSeconds = (msOfDay / 1000L).toInt()
        val hour = totalSeconds / 3600
        val minute = (totalSeconds % 3600) / 60
        val second = totalSeconds % 60
        return civilFromEpochDay(epochDay, hour, minute, second)
    }

    /** Converts a local civil date/time at [tzOffsetMinutes] back to UTC epoch milliseconds. */
    fun toEpochMs(
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
        second: Int = 0,
        tzOffsetMinutes: Int = 0,
    ): Long {
        val epochDay = daysFromCivil(year, month, day)
        val localMs = epochDay * MILLIS_PER_DAY +
            hour * MILLIS_PER_HOUR +
            minute * MILLIS_PER_MINUTE +
            second * 1000L
        return localMs - tzOffsetMinutes * MILLIS_PER_MINUTE
    }

    /** Formats UTC [epochMs] as an ISO-8601 timestamp with numeric offset, e.g. `2026-11-26T14:30:00+08:00`. */
    fun formatIso(epochMs: Long, tzOffsetMinutes: Int): String {
        val dt = toCivil(epochMs, tzOffsetMinutes)
        val sign = if (tzOffsetMinutes >= 0) '+' else '-'
        val absOffset = if (tzOffsetMinutes >= 0) tzOffsetMinutes else -tzOffsetMinutes
        val offH = absOffset / 60
        val offM = absOffset % 60
        return "${dt.year.pad4()}-${dt.month.pad2()}-${dt.day.pad2()}T" +
            "${dt.hour.pad2()}:${dt.minute.pad2()}:${dt.second.pad2()}" +
            "$sign${offH.pad2()}:${offM.pad2()}"
    }

    /** Formats UTC [epochMs] for compact UI display, e.g. `11月26日 14:30`. */
    fun formatDisplay(epochMs: Long, tzOffsetMinutes: Int, nowEpochMs: Long? = null): String {
        val dt = toCivil(epochMs, tzOffsetMinutes)
        val clock = "${dt.hour.pad2()}:${dt.minute.pad2()}"
        if (nowEpochMs != null) {
            val today = toCivil(nowEpochMs, tzOffsetMinutes)
            val diff = dt.epochDay - today.epochDay
            return when (diff) {
                0L -> "今天 $clock"
                1L -> "明天 $clock"
                2L -> "后天 $clock"
                -1L -> "昨天 $clock"
                else -> if (dt.year == today.year) {
                    "${dt.month}月${dt.day}日 $clock"
                } else {
                    "${dt.year}年${dt.month}月${dt.day}日 $clock"
                }
            }
        }
        return "${dt.year}-${dt.month.pad2()}-${dt.day.pad2()} $clock"
    }

    /** Parses an ISO-8601 date/time string into UTC epoch milliseconds, or null if malformed. */
    fun parseIsoToEpochMs(raw: String, defaultTzOffsetMinutes: Int): Long? {
        val match = ISO_REGEX.matchEntire(raw.trim()) ?: return null
        val year = match.groupValues[1].toIntOrNull() ?: return null
        val month = match.groupValues[2].toIntOrNull() ?: return null
        val day = match.groupValues[3].toIntOrNull() ?: return null
        if (!isValidCivilDate(year, month, day)) return null
        val hour = match.groupValues[4].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 9
        val minute = match.groupValues[5].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
        val second = match.groupValues[6].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
        if (hour !in 0..23 || minute !in 0..59 || second !in 0..59) return null
        val tzRaw = match.groupValues[7]
        val tzOffset = when {
            tzRaw.isEmpty() -> defaultTzOffsetMinutes
            tzRaw == "Z" -> 0
            else -> {
                val sign = if (tzRaw[0] == '-') -1 else 1
                val digits = tzRaw.substring(1).replace(":", "")
                if (digits.length != 4) return null
                val oh = digits.substring(0, 2).toIntOrNull() ?: return null
                val om = digits.substring(2, 4).toIntOrNull() ?: return null
                if (oh > 14 || om > 59) return null
                sign * (oh * 60 + om)
            }
        }
        return toEpochMs(year, month, day, hour, minute, second, tzOffset)
    }

    /** Same local civil day check at [tzOffsetMinutes]. */
    fun isSameLocalDay(aEpochMs: Long, bEpochMs: Long, tzOffsetMinutes: Int): Boolean =
        toCivil(aEpochMs, tzOffsetMinutes).epochDay == toCivil(bEpochMs, tzOffsetMinutes).epochDay

    private fun floorDiv(a: Long, b: Long): Long {
        val q = a / b
        val r = a % b
        return if (r != 0L && (a xor b) < 0L) q - 1L else q
    }

    private fun Int.pad2(): String = toString().padStart(2, '0')
    private fun Int.pad4(): String = toString().padStart(4, '0')
}
