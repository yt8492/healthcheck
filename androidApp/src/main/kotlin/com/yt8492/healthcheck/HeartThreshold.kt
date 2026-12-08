package com.yt8492.healthcheck

import healthcheck.DAY
import healthcheck.HOUR
import healthcheck.HeartBucket
import healthcheck.MINUTE
import healthcheck.TimeRange
import healthcheck.floorMinute
import healthcheck.iso
import healthcheck.millis

internal const val MIN_INTERVAL = 15

internal data class HeartSettings(
    val intervalMinutes: Int = MIN_INTERVAL,
    val threshold: Int? = null,
    val enabledAt: Long? = null,
) {
    val enabled get() = enabledAt != null

    init {
        require(intervalMinutes >= MIN_INTERVAL)
        require(threshold == null || threshold > 0)
        require(!enabled || threshold != null)
    }

    fun range(now: Long): TimeRange? {
        val start = enabledAt ?: return null
        val to = floorMinute(now)
        // Re-read an extra hour for delayed sync. Cap catch-up at the server's
        // usual 48-hour sync window, within the 4,096 one-minute bucket limit.
        val lookback = minOf(2 * DAY, intervalMinutes * MINUTE + HOUR)
        val firstFullMinute = floorMinute(start + MINUTE - 1)
        val from = maxOf(firstFullMinute, to - lookback)
        if (from >= to) {
            return null
        }
        return TimeRange(iso(from), iso(to))
    }
}

internal data class HeartProgress(val lastLowAt: Long? = null, val recoveredAt: Long? = null)
internal data class HeartAlert(val time: String, val avg: Double, val count: Int)
internal data class HeartCheck(val progress: HeartProgress, val alert: HeartAlert?)

// Advance the watermark only for low readings. A delayed dip can arrive
// after a newer normal reading has already been seen. Missing minutes never re-arm.
internal fun checkHeart(
    points: List<HeartBucket>,
    range: TimeRange,
    threshold: Int,
    previous: HeartProgress,
): HeartCheck {
    val start = millis(range.from)
    val end = millis(range.to)
    var low = previous.lastLowAt
    var recovered = previous.recoveredAt
    var alert: HeartAlert? = null
    for (point in points.sortedBy { it.time }) {
        val avg = point.value?.avg ?: continue
        val time = millis(point.time)
        if (!avg.isFinite() || avg <= 0 || time !in start until end || time <= (low ?: Long.MIN_VALUE)) {
            continue
        }
        if (avg >= threshold) {
            if (low != null && (recovered == null || time < recovered)) {
                recovered = time
            }
            continue
        }
        if (low == null || (recovered != null && time > recovered)) {
            alert = HeartAlert(point.time, avg, (alert?.count ?: 0) + 1)
            recovered = null
        }
        low = time
    }
    return HeartCheck(HeartProgress(low, recovered), alert)
}
