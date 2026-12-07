package healthcheck

import kotlinx.serialization.json.Json
import kotlin.test.*

class ContractTest {
    private val now = millis("2026-10-12T00:00:01Z")
    private val end = floorMinute(now)

    @Test fun normalizesOffsetAndUsesCompletedMinutes() {
        val range = validateRange("2026-10-12T08:59:00+09:00", "2026-10-12T00:00:00Z", now)
        assertEquals(TimeRange("2026-10-11T23:59:00.000Z", "2026-10-12T00:00:00.000Z"), range)
        assertEquals(iso(end), presetRange(1, now).to)
        assertEquals(iso(end - 90 * DAY + MINUTE), presetRange(90, now).from)
    }

    @Test fun rejectsMissingZoneSubMinuteTimeAndInvalidRanges() {
        val to = iso(end)
        for (bad in listOf(null, "", "2026-10-11T23:59:00", "2026-10-11T23:59:01Z",
            "2026-10-11T23:59:00.000000001Z", "2026-10-11T24:00:00Z", iso(end - 90 * DAY), to)) {
            assertFailsWith<IllegalArgumentException> { validateRange(bad, to, now) }
        }
        assertFailsWith<IllegalArgumentException> { validateRange(iso(end), iso(end + MINUTE), now) }
        assertFailsWith<IllegalArgumentException> { validateRange(iso(end - MINUTE), null, now) }
    }

    @Test fun autoResolutionUsesDifferentLimitsForHeartAndActivity() {
        assertEquals(listOf("1m", "5m", "5m", "1h", "1h", "1d"),
            listOf(1, 2, 7, 8, 30, 31).map { resolvedHeartResolution("auto", presetRange(it, now)) })
        assertEquals(listOf("1m", "1h", "1h", "1d"),
            listOf(2, 3, 14, 15).map { resolvedActivityResolution("auto", presetRange(it, now)) })
        assertFailsWith<IllegalArgumentException> { resolvedActivityResolution("5m", presetRange(1, now)) }
    }

    @Test fun limitCountsBothPartialBuckets() {
        val aligned = TimeRange(iso(end - MAX_POINTS * 5 * MINUTE), iso(end))
        assertEquals("5m", resolvedHeartResolution("5m", aligned))
        val shifted = TimeRange(iso(millis(aligned.from) - MINUTE), iso(end - MINUTE))
        assertFailsWith<IllegalArgumentException> { resolvedHeartResolution("5m", shifted) }
        assertFailsWith<IllegalArgumentException> { resolvedActivityResolution("1m", shifted) }
    }

    @Test fun unknownSleepIsDistinctFromAwakeAndClippedToRequestedRange() {
        val range = TimeRange(iso(end - MINUTE), iso(end))
        fun totals(type: String) = sleepTotals(listOf(SleepStage(iso(end - HOUR), iso(end + HOUR), type)), range)
        assertNull(totals("unknown").asleepMinutes)
        assertEquals(0.0, totals("awake").asleepMinutes)
        assertEquals(1.0, totals("light").asleepMinutes)
        assertEquals("2026-10-12", jstDate("2026-10-11T15:00:00Z"))
    }

    @Test fun metricWireNamesRoundTrip() {
        for (metric in ActivityMetric.entries) {
            val json = Json.encodeToString(metric)
            assertEquals("\"${metric.key}\"", json)
            assertEquals(metric, Json.decodeFromString<ActivityMetric>(json))
        }
        assertEquals("\"heart-rate\"", Json.encodeToString(HeartMetric.HEART_RATE))
    }
}
