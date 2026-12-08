package healthcheck

import kotlinx.serialization.Serializable

internal val metrics = listOf(HEART, SLEEP) + ActivityMetric.entries.map { it.key }
internal fun hourStart(ms: Long) = ms / HOUR * HOUR
internal fun dayStart(ms: Long) = (ms + 9 * HOUR) / DAY * DAY - 9 * HOUR
internal val TimeRange.start get() = millis(from)
internal val TimeRange.end get() = millis(to)
internal val TimeRange.minutes get() = ((end - start) / MINUTE).toInt()
internal fun TimeRange.hours() = (hourStart(start) until end step HOUR).toList()

internal data class Interval(val start: Long, val end: Long) {
    val minutes get() = ((end - start) / MINUTE).toInt()
}

// UTCの5分・時間境界とJSTの日境界で区切り、両端の端数は要求範囲に収める。
internal fun TimeRange.intervals(resolution: String): List<Interval> {
    val duration = bucketDuration(resolution)
    val first = start
    val last = end
    val boundary = if (duration == DAY) dayStart(first) else first / duration * duration
    return (boundary until last step duration).map { Interval(maxOf(first, it), minOf(last, it + duration)) }
}

@Serializable
internal data class HeartTotals(
    val sum: Double,
    val availableMinutes: Int,
    val min: Double?,
    val max: Double?,
    val latest: LatestHeart?,
) {
    val value get() = if (availableMinutes == 0) null else HeartValue(sum / availableMinutes, checkNotNull(min), checkNotNull(max))
}

internal fun heartTotals(start: Long, values: List<HeartValue?>): HeartTotals {
    val known = values.filterNotNull()
    val last = values.indexOfLast { it != null }
    return HeartTotals(
        known.sumOf { it.avg }, known.size, known.minOfOrNull { it.min }, known.maxOfOrNull { it.max },
        if (last < 0) null else LatestHeart(iso(start + last * MINUTE), known.last().avg),
    )
}

internal fun mergeHeart(parts: List<HeartTotals>) = HeartTotals(
    parts.sumOf { it.sum }, parts.sumOf { it.availableMinutes },
    parts.mapNotNull { it.min }.minOrNull(), parts.mapNotNull { it.max }.maxOrNull(),
    parts.mapNotNull { it.latest }.maxByOrNull { it.time },
)

internal data class HeartDisplay(val points: List<HeartBucket>, val summary: HeartSummary)

internal fun heartDisplay(parts: List<Interval>, totals: List<HeartTotals>): HeartDisplay {
    val points = parts.zip(totals) { span, data ->
        HeartBucket(iso(span.start), iso(span.end), data.value, data.sum, data.availableMinutes, span.minutes)
    }
    val all = mergeHeart(totals)
    return HeartDisplay(points, HeartSummary(all.value?.avg, all.min, all.max, all.availableMinutes, points.sumOf { it.totalMinutes }, all.latest))
}

@Serializable
internal data class ActivitySample(val presence: String, val value: Double?) {
    init {
        require(when (presence) {
            "value" -> value != null && value.isFinite() && value >= 0
            "omitted", "missing" -> value == null
            else -> false
        })
    }
    companion object {
        val Missing = ActivitySample("missing", null)
        val Omitted = ActivitySample("omitted", null)
        fun known(value: Double) = ActivitySample("value", value)
    }
}

internal data class ActivityDisplay(val points: List<ActivityBucket>, val summary: ActivitySummary)

internal fun activityBucket(part: Interval, points: List<ActivitySample>): ActivityBucket {
    require(points.size == part.minutes)
    val available = points.count { it.value != null }
    val sum = if (available == 0) null else points.sumOf { it.value ?: 0.0 }
    return ActivityBucket(iso(part.start), iso(part.end), sum, available,
        points.count { it.presence == "omitted" }, points.count { it.presence == "missing" }, part.minutes)
}

private fun activityBuckets(range: TimeRange, values: List<ActivitySample>, resolution: String): List<ActivityBucket> {
    val start = range.start
    return range.intervals(resolution).map { part ->
        val offset = ((part.start - start) / MINUTE).toInt()
        activityBucket(part, values.subList(offset, offset + part.minutes))
    }
}

internal fun activityDisplay(range: TimeRange, values: List<ActivitySample>, resolution: String): ActivityDisplay {
    val daily = activityBuckets(range, values, "1d")
    val points = if (resolution == "1d") daily else activityBuckets(range, values, resolution)
    return ActivityDisplay(points, activitySummary(daily))
}

internal fun activitySummary(daily: List<ActivityBucket>): ActivitySummary {
    val days = daily.map {
        ActivityDay(it.from, it.to, it.omittedMinutes, it.missingMinutes, jstDate(it.from), it.total,
            it.availableMinutes, it.totalMinutes, it.totalMinutes < 1440)
    }
    val sum = if (days.any { it.total != null }) days.sumOf { it.total ?: 0.0 } else null
    return ActivitySummary(sum, days.sumOf { it.availableMinutes }, days.sumOf { it.omittedMinutes },
        days.sumOf { it.missingMinutes }, days.sumOf { it.totalMinutes }, days)
}

internal fun mergeRanges(ranges: List<TimeRange>, now: Long): List<TimeRange> {
    val cutoff = iso(retentionStart(now))
    val result = mutableListOf<TimeRange>()
    for (range in ranges.sortedBy { it.from }) {
        val from = maxOf(cutoff, range.from)
        if (from >= range.to) continue
        val last = result.lastOrNull()
        if (last == null || last.to < from) {
            result += TimeRange(from, range.to)
        } else {
            result[result.lastIndex] = last.copy(to = maxOf(last.to, range.to))
        }
    }
    return result
}

@Serializable
internal data class SyncState(
    val lastAttemptAt: String? = null,
    val lastSuccessAt: String? = null,
    val lastRange: TimeRange? = null,
    val completedRanges: List<TimeRange>? = null,
    val dataThrough: String? = null,
    val error: SyncError? = null,
) {
    val ranges get() = completedRanges ?: listOfNotNull(lastRange)

    fun status(metric: String, now: Long, emulator: Boolean): PublicStatus {
        val state = when {
            error != null -> "error"
            lastSuccessAt == null -> "not-synced"
            now - millis(lastSuccessAt) > HOUR -> "delayed"
            else -> "ok"
        }
        return PublicStatus(state, if (emulator) "emulator" else "production", metric, SOURCE_FAMILY,
            RETENTION_DAYS, lastRange, completedRanges, lastSuccessAt, lastAttemptAt,
            dataThrough?.takeIf { millis(it) > now - RETENTION_DAYS * DAY }, error)
    }

    fun coverage(range: TimeRange, now: Long, sleep: Boolean = false): String {
        // 睡眠の同期は終了日時で検索するため、表示期間の後に終了する記録も対象。
        val to = if (sleep) iso(floorMinute(millis(lastSuccessAt ?: return "not-fetched"))) else range.to
        if (range.from >= to) return "not-fetched"
        val completed = mergeRanges(ranges, now)
        return when {
            completed.any { it.from <= range.from && it.to >= to } -> "fetched"
            completed.any { it.from < to && it.to > range.from } -> "partial"
            else -> "not-fetched"
        }
    }
}
