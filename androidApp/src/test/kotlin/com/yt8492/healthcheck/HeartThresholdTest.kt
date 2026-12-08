package com.yt8492.healthcheck

import healthcheck.DAY
import healthcheck.HOUR
import healthcheck.HeartBucket
import healthcheck.HeartValue
import healthcheck.MINUTE
import healthcheck.TimeRange
import healthcheck.iso
import healthcheck.millis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

internal val start = millis("2026-01-01T00:00:00Z")
internal fun minute(n: Int) = iso(start + n * MINUTE)

internal fun reading(n: Int, value: Double?) = HeartBucket(
    minute(n), minute(n + 1), value?.let { HeartValue(it, it, it) },
    value ?: 0.0, if (value == null) 0 else 1, 1,
)

class HeartThresholdTest {
    private val range = TimeRange(minute(0), minute(75))
    private fun check(vararg readings: HeartBucket, previous: HeartProgress = HeartProgress()) =
        checkHeart(readings.toList(), range, 60, previous)

    @Test
    fun onlyChecksCompletedMinutesSinceEnableAndBoundsCatchUp() {
        assertNull(HeartSettings().range(start))
        assertFailsWith<IllegalArgumentException> { HeartSettings(14) }
        assertFailsWith<IllegalArgumentException> { HeartSettings(threshold = 0) }
        assertFailsWith<IllegalArgumentException> { HeartSettings(enabledAt = start) }
        val setting = HeartSettings(17, 60, start)
        assertNull(setting.range(start + 59_999))
        assertEquals(minute(1), setting.copy(enabledAt = start + 2_000).range(start + 17 * MINUTE)?.from)
        assertEquals(TimeRange(minute(0), minute(17)), setting.range(start + 17 * MINUTE + 544))
        val now = start + 4 * DAY
        assertEquals(iso(now - HOUR - 17 * MINUTE), setting.range(now)?.from)
        assertEquals(iso(now - 2 * DAY), setting.copy(intervalMinutes = Int.MAX_VALUE).range(now)?.from)
    }

    @Test
    fun usesMinuteMeanAndStrictThresholdInsideHalfOpenRange() {
        val equal = reading(2, 60.0).copy(value = HeartValue(60.0, 35.0, 85.0))
        val result = check(reading(-1, 50.0), reading(1, null), equal, reading(3, 0.0), reading(75, 59.0))
        assertNull(result.alert)
        assertEquals(HeartAlert(minute(0), 59.9, 1), check(reading(0, 59.9)).alert)
    }

    @Test
    fun missingValuesAndOverlappingRequestsDoNotRepeatAnAlert() {
        val first = check(reading(3, 55.0), reading(1, 59.0), reading(2, null))
        assertEquals(HeartAlert(minute(1), 59.0, 1), first.alert)
        val second = check(reading(1, 59.0), reading(3, 55.0), reading(4, null), reading(6, 56.0), previous = first.progress)
        assertNull(second.alert)
        val third = check(reading(7, 60.0), reading(8, 50.0), previous = second.progress)
        assertEquals(HeartAlert(minute(8), 50.0, 1), third.alert)
    }

    @Test
    fun aRecoveredDipIsReportedAndMultipleDipsAreCombined() {
        val first = check(reading(1, 55.0), reading(2, 80.0), reading(3, 59.0), reading(4, 69.0))
        assertEquals(HeartAlert(minute(3), 59.0, 2), first.alert)
        assertNull(check(reading(3, 59.0), reading(4, 69.0), previous = first.progress).alert)
        assertEquals(1, check(reading(10, 54.0), previous = first.progress).alert?.count)
    }

    @Test
    fun delayedMinutesBeforeAndAfterAKnownRecoveryAreDistinguished() {
        val first = check(reading(1, 55.0), reading(5, 80.0), reading(10, 80.0))
        val delayed = check(reading(4, 55.0), reading(9, 50.0), reading(10, 80.0), previous = first.progress)
        assertEquals(HeartAlert(minute(9), 50.0, 1), delayed.alert)
        assertEquals(millis(minute(10)), delayed.progress.recoveredAt)
    }
}
