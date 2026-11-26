package dev.hermeskotlin.core.schedule

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DeterministicScheduleExtractorTest {

    private val tzShanghai = 480

    // Thursday, 2026-11-26 10:00:00 +08:00
    private val nowMs = ScheduleCalendarMath.toEpochMs(
        year = 2026,
        month = 11,
        day = 26,
        hour = 10,
        minute = 0,
        tzOffsetMinutes = tzShanghai,
    )

    @Test
    fun extractsRelativeChineseMeetingWithMeridiem() {
        val result = DeterministicScheduleExtractor.extract(
            title = "微信",
            body = "明天下午3点开组会",
            nowEpochMs = nowMs,
            tzOffsetMinutes = tzShanghai,
        )

        assertNotNull(result)
        val expectedStart = ScheduleCalendarMath.toEpochMs(2026, 11, 27, 15, 0, tzOffsetMinutes = tzShanghai)
        assertEquals(expectedStart, result.startEpochMs)
        assertNull(result.endEpochMs)
        assertEquals("会议", result.domainCue)
        assertEquals(15, result.leadMinutes)
        assertTrue(result.title.contains("组会"), "Expected title to preserve subject, got: ${result.title}")
    }

    @Test
    fun extractsChineseMonthDayHighSpeedTrain() {
        val result = DeterministicScheduleExtractor.extract(
            title = "铁路 12306",
            body = "12月5日 09:30 高铁G1234 北京南-上海虹桥",
            nowEpochMs = nowMs,
            tzOffsetMinutes = tzShanghai,
        )

        assertNotNull(result)
        val expectedStart = ScheduleCalendarMath.toEpochMs(2026, 12, 5, 9, 30, tzOffsetMinutes = tzShanghai)
        assertEquals(expectedStart, result.startEpochMs)
        assertEquals("高铁", result.domainCue)
        assertEquals(60, result.leadMinutes)
        assertTrue(result.title.contains("G1234"), "Expected train number preserved, got: ${result.title}")
    }

    @Test
    fun extractsExplicitIsoDateInterview() {
        val result = DeterministicScheduleExtractor.extract(
            title = "面试邀请",
            body = "2026-11-28 14:00 面试",
            nowEpochMs = nowMs,
            tzOffsetMinutes = tzShanghai,
        )

        assertNotNull(result)
        val expectedStart = ScheduleCalendarMath.toEpochMs(2026, 11, 28, 14, 0, tzOffsetMinutes = tzShanghai)
        assertEquals(expectedStart, result.startEpochMs)
        assertEquals("面试", result.domainCue)
        assertEquals(30, result.leadMinutes)
    }

    @Test
    fun extractsNextWeekdayAndHalfHourAndFlightLeadTime() {
        val nextWedResult = DeterministicScheduleExtractor.extract(
            title = "医院通知",
            body = "下周三上午10点半 门诊复诊",
            nowEpochMs = nowMs,
            tzOffsetMinutes = tzShanghai,
        )
        assertNotNull(nextWedResult)
        // Thursday 2026-11-26 -> next Wednesday is 2026-12-02
        val expectedWed = ScheduleCalendarMath.toEpochMs(2026, 12, 2, 10, 30, tzOffsetMinutes = tzShanghai)
        assertEquals(expectedWed, nextWedResult.startEpochMs)
        assertEquals("医院", nextWedResult.domainCue)
        assertEquals(45, nextWedResult.leadMinutes)

        val flightResult = DeterministicScheduleExtractor.extract(
            title = "航旅纵横",
            body = "后天晚上8点半 航班CA1234 登机",
            nowEpochMs = nowMs,
            tzOffsetMinutes = tzShanghai,
        )
        assertNotNull(flightResult)
        val expectedFlight = ScheduleCalendarMath.toEpochMs(2026, 11, 28, 20, 30, tzOffsetMinutes = tzShanghai)
        assertEquals(expectedFlight, flightResult.startEpochMs)
        assertEquals("航班", flightResult.domainCue)
        assertEquals(120, flightResult.leadMinutes)
    }

    @Test
    fun extractsTimeRangeAndEnglishEvent() {
        val range = DeterministicScheduleExtractor.extract(
            title = "日历",
            body = "2026-11-29 14:00-15:30 产品评审会议",
            nowEpochMs = nowMs,
            tzOffsetMinutes = tzShanghai,
        )
        assertNotNull(range)
        assertEquals(ScheduleCalendarMath.toEpochMs(2026, 11, 29, 14, 0, tzOffsetMinutes = tzShanghai), range.startEpochMs)
        assertEquals(ScheduleCalendarMath.toEpochMs(2026, 11, 29, 15, 30, tzOffsetMinutes = tzShanghai), range.endEpochMs)

        val english = DeterministicScheduleExtractor.extract(
            title = "Slack",
            body = "Tomorrow 3:30 pm Team meeting",
            nowEpochMs = nowMs,
            tzOffsetMinutes = tzShanghai,
        )
        assertNotNull(english)
        assertEquals(ScheduleCalendarMath.toEpochMs(2026, 11, 27, 15, 30, tzOffsetMinutes = tzShanghai), english.startEpochMs)
        assertEquals("会议", english.domainCue)
    }

    @Test
    fun rollsOverYearForJanuaryDateWhenNowIsLateDecember() {
        val dec28 = ScheduleCalendarMath.toEpochMs(2026, 12, 28, 9, 0, tzOffsetMinutes = tzShanghai)
        val result = DeterministicScheduleExtractor.extract(
            title = "教务通知",
            body = "1月5日 09:00 期末考试",
            nowEpochMs = dec28,
            tzOffsetMinutes = tzShanghai,
        )
        assertNotNull(result)
        assertEquals(ScheduleCalendarMath.toEpochMs(2027, 1, 5, 9, 0, tzOffsetMinutes = tzShanghai), result.startEpochMs)
        assertEquals("考试", result.domainCue)
    }

    @Test
    fun returnsNullForVagueOrAmbiguousText() {
        assertNull(DeterministicScheduleExtractor.extract("微信", "晚点再聊", nowMs, tzShanghai))
        assertNull(DeterministicScheduleExtractor.extract("微信", "改天一起吃个饭", nowMs, tzShanghai))
        assertNull(DeterministicScheduleExtractor.extract("微信", "明天记得联系我", nowMs, tzShanghai))
        assertNull(DeterministicScheduleExtractor.extract("微信", "3点聊一下", nowMs, tzShanghai))
        assertNull(DeterministicScheduleExtractor.extract("", "", nowMs, tzShanghai))
    }

    @Test
    fun rejectsEnglishWordsMatchingMonthPrefixesButAcceptsValidMonths() {
        assertNull(DeterministicScheduleExtractor.extract("Slack", "Maybe 3 at 4:00pm works", nowMs, tzShanghai))
        assertNull(DeterministicScheduleExtractor.extract("Slack", "decision 2 at 14:00 please", nowMs, tzShanghai))
        assertNull(DeterministicScheduleExtractor.extract("News", "market 5 at 10:00", nowMs, tzShanghai))

        val may = DeterministicScheduleExtractor.extract("Calendar", "May 3 4:00pm Design review", nowMs, tzShanghai)
        assertNotNull(may)
        assertEquals(ScheduleCalendarMath.toEpochMs(2027, 5, 3, 16, 0, tzOffsetMinutes = tzShanghai), may.startEpochMs)

        val sept = DeterministicScheduleExtractor.extract("Calendar", "Sept. 12, 2027 09:30 Sync", nowMs, tzShanghai)
        assertNotNull(sept)
        assertEquals(ScheduleCalendarMath.toEpochMs(2027, 9, 12, 9, 30, tzOffsetMinutes = tzShanghai), sept.startEpochMs)
    }

    @Test
    fun parsesEveningTwelveAsNextDayMidnightWithoutBreakingNoon() {
        val tonightCn = DeterministicScheduleExtractor.extract("教务", "今晚12点 论文提交截止", nowMs, tzShanghai)
        assertNotNull(tonightCn)
        assertEquals(ScheduleCalendarMath.toEpochMs(2026, 11, 27, 0, 0, tzOffsetMinutes = tzShanghai), tonightCn.startEpochMs)

        val tomorrowNight = DeterministicScheduleExtractor.extract("通知", "明晚12:00 活动上线", nowMs, tzShanghai)
        assertNotNull(tomorrowNight)
        assertEquals(ScheduleCalendarMath.toEpochMs(2026, 11, 28, 0, 0, tzOffsetMinutes = tzShanghai), tomorrowNight.startEpochMs)

        val tonightEn = DeterministicScheduleExtractor.extract("Slack", "tonight 12:00 deployment deadline", nowMs, tzShanghai)
        assertNotNull(tonightEn)
        assertEquals(ScheduleCalendarMath.toEpochMs(2026, 11, 27, 0, 0, tzOffsetMinutes = tzShanghai), tonightEn.startEpochMs)

        val tomorrowNoon = DeterministicScheduleExtractor.extract("微信", "明天中午12点 一起吃饭", nowMs, tzShanghai)
        assertNotNull(tomorrowNoon)
        assertEquals(ScheduleCalendarMath.toEpochMs(2026, 11, 27, 12, 0, tzOffsetMinutes = tzShanghai), tomorrowNoon.startEpochMs)
    }

    @Test
    fun parsesChineseZeroPrefixedMinutes() {
        val result = DeterministicScheduleExtractor.extract("提醒", "明天9点零五分 出发开会", nowMs, tzShanghai)
        assertNotNull(result)
        assertEquals(ScheduleCalendarMath.toEpochMs(2026, 11, 27, 9, 5, tzOffsetMinutes = tzShanghai), result.startEpochMs)
    }

    @Test
    fun skipsEarlierInvalidDateOrTimeNumbersAndEnforcesDigitBoundaries() {
        val result = DeterministicScheduleExtractor.extract(
            title = "通知",
            body = "订单2026-99-88 编号25:00，正式面试时间为 2026-11-28 14:30",
            nowEpochMs = nowMs,
            tzOffsetMinutes = tzShanghai,
        )
        assertNotNull(result)
        assertEquals(ScheduleCalendarMath.toEpochMs(2026, 11, 28, 14, 30, tzOffsetMinutes = tzShanghai), result.startEpochMs)

        // Adjacent digits around dates/times must not be sliced out.
        assertNull(DeterministicScheduleExtractor.extract("通知", "编号12026-11-280 9914:300", nowMs, tzShanghai))
    }

    @Test
    fun blocksNonTimeChineseDotSuffixesAndMeasureWordMinutes() {
        assertNull(DeterministicScheduleExtractor.extract("微信", "明天收到100点赞", nowMs, tzShanghai))
        assertNull(DeterministicScheduleExtractor.extract("商城", "明天有10点积分到期", nowMs, tzShanghai))
        assertNull(DeterministicScheduleExtractor.extract("工作群", "明天有3点要求请查看", nowMs, tzShanghai))
        assertNull(DeterministicScheduleExtractor.extract("工作群", "明天提5点建议", nowMs, tzShanghai))
        assertNull(DeterministicScheduleExtractor.extract("游戏", "明天领10点经验", nowMs, tzShanghai))
        assertNull(DeterministicScheduleExtractor.extract("社区", "明天新增8点关注", nowMs, tzShanghai))
        assertNull(DeterministicScheduleExtractor.extract("推广", "明天9点击领取", nowMs, tzShanghai))

        val room = DeterministicScheduleExtractor.extract("钉钉", "明天下午3点2号会议室开组会", nowMs, tzShanghai)
        assertNotNull(room)
        assertEquals(ScheduleCalendarMath.toEpochMs(2026, 11, 27, 15, 0, tzOffsetMinutes = tzShanghai), room.startEpochMs)

        val headcount = DeterministicScheduleExtractor.extract("飞书", "明天上午8点30位同事参加评审", nowMs, tzShanghai)
        assertNotNull(headcount)
        assertEquals(ScheduleCalendarMath.toEpochMs(2026, 11, 27, 8, 0, tzOffsetMinutes = tzShanghai), headcount.startEpochMs)

        val explicitMin = DeterministicScheduleExtractor.extract("飞书", "明天上午8点30分开会", nowMs, tzShanghai)
        assertNotNull(explicitMin)
        assertEquals(ScheduleCalendarMath.toEpochMs(2026, 11, 27, 8, 30, tzOffsetMinutes = tzShanghai), explicitMin.startEpochMs)

        val durationAfter = DeterministicScheduleExtractor.extract("飞书", "明天上午8点30分钟后同步会", nowMs, tzShanghai)
        assertNotNull(durationAfter)
        assertEquals(ScheduleCalendarMath.toEpochMs(2026, 11, 27, 8, 0, tzOffsetMinutes = tzShanghai), durationAfter.startEpochMs)
    }

    @Test
    fun parsesEnglishRangesAndRejectsLastChineseWeekday() {
        val r1 = DeterministicScheduleExtractor.extract("Slack", "Tomorrow 2-4pm Team meeting", nowMs, tzShanghai)
        assertNotNull(r1)
        assertEquals(ScheduleCalendarMath.toEpochMs(2026, 11, 27, 14, 0, tzOffsetMinutes = tzShanghai), r1.startEpochMs)
        assertEquals(ScheduleCalendarMath.toEpochMs(2026, 11, 27, 16, 0, tzOffsetMinutes = tzShanghai), r1.endEpochMs)

        val r2 = DeterministicScheduleExtractor.extract("Slack", "Tomorrow 2:30pm - 4pm Design sync", nowMs, tzShanghai)
        assertNotNull(r2)
        assertEquals(ScheduleCalendarMath.toEpochMs(2026, 11, 27, 14, 30, tzOffsetMinutes = tzShanghai), r2.startEpochMs)
        assertEquals(ScheduleCalendarMath.toEpochMs(2026, 11, 27, 16, 0, tzOffsetMinutes = tzShanghai), r2.endEpochMs)

        val r3 = DeterministicScheduleExtractor.extract("Calendar", "Tomorrow 10am - 12 Workshop", nowMs, tzShanghai)
        assertNotNull(r3)
        assertEquals(ScheduleCalendarMath.toEpochMs(2026, 11, 27, 10, 0, tzOffsetMinutes = tzShanghai), r3.startEpochMs)
        assertEquals(ScheduleCalendarMath.toEpochMs(2026, 11, 27, 12, 0, tzOffsetMinutes = tzShanghai), r3.endEpochMs)

        assertNull(DeterministicScheduleExtractor.extract("微信", "上星期五下午3点开过组会", nowMs, tzShanghai))
        assertNull(DeterministicScheduleExtractor.extract("微信", "上周五 14:00 例会纪要", nowMs, tzShanghai))
    }
}
