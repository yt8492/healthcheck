package healthcheck

import kotlin.test.*

class AggregatesTest {
    private val start = millis("2026-10-10T14:30:00Z")
    private fun time(min: Int) = iso(start + min * MINUTE)
    private fun range(from: Int, to: Int) = TimeRange(time(from), time(to))

    @Test fun heartUsesValidMinutesAsWeightsAndTracksLatestReading() {
        val low = HeartValue(60.0, 55.0, 65.0)
        val high = HeartValue(90.0, 80.0, 95.0)
        val parts = range(28, 33).intervals("1d")
        assertEquals(listOf(2, 3), parts.map { it.minutes })
        val summary = heartDisplay(parts, listOf(
            heartTotals(parts.first().start, listOf(low, low)),
            heartTotals(parts.last().start, listOf(null, high, null)),
        )).summary
        assertEquals(HeartSummary(70.0, 55.0, 95.0, 3, 5, LatestHeart(time(31), 90.0)), summary)
    }

    @Test fun activityKeepsUnknownDaysNullEvenWhenAnotherDayHasZero() {
        val values = listOf(ActivitySample.Missing, ActivitySample.Omitted, ActivitySample.known(0.0))
        val summary = activityDisplay(range(28, 31), values, "1d").summary
        assertEquals(listOf("2026-10-10", "2026-10-11"), summary.days.map { it.date })
        assertEquals(listOf(null, 0.0), summary.days.map { it.total })
        assertTrue(summary.days.all { it.partialDay })
        assertEquals(0.0, summary.total)
        assertEquals(1, summary.omittedMinutes)
        assertEquals(1, summary.missingMinutes)
    }

    @Test fun coverageMergesContiguousRangesAndSleepNeedsLaterEndTimes() {
        val now = start + 2 * HOUR
        val state = SyncState(lastSuccessAt = time(120), completedRanges = listOf(range(30, 60), range(0, 30), range(5, 15)))
        assertEquals(listOf(range(0, 60)), mergeRanges(state.ranges, now))
        assertEquals("fetched", state.coverage(range(0, 60), now))
        assertEquals("partial", state.coverage(range(0, 60), now, sleep = true))
        assertEquals("not-fetched", state.coverage(range(60, 90), now))
        assertEquals("fetched", state.copy(completedRanges = listOf(range(0, 120))).coverage(range(0, 60), now, sleep = true))
    }

    @Test fun publicStateHidesExpiredMeasurementsAndPrioritizesErrors() {
        fun state(age: Int, error: SyncError? = null) = SyncState(lastSuccessAt = time(-age),
            dataThrough = iso(start - RETENTION_DAYS * DAY), error = error).status(HEART, start, false)
        assertNull(state(60).dataThrough)
        assertEquals("ok", state(60).state)
        assertEquals("delayed", state(61).state)
        assertEquals("error", state(61, SyncError(SyncErrorCode.ACCESS_DENIED, time(0))).state)
    }
}
