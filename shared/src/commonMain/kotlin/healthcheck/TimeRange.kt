package healthcheck

import kotlinx.datetime.FixedOffsetTimeZone
import kotlinx.datetime.TimeZone
import kotlinx.datetime.UtcOffset
import kotlin.time.Clock
import kotlin.time.Instant

const val RETENTION_DAYS = 90
const val MAX_POINTS = 4096
const val MINUTE = 60_000L
const val HOUR = 60 * MINUTE
const val DAY = 24 * HOUR
// The retained data uses JST (UTC+09:00); a fixed offset avoids a separate Wasm timezone database.
val jst: TimeZone = FixedOffsetTimeZone(UtcOffset(hours = 9))

fun nowMillis() = Clock.System.now().toEpochMilliseconds()
fun millis(time: String) = Instant.parse(time).toEpochMilliseconds()
fun iso(ms: Long): String = Instant.fromEpochMilliseconds(ms).toString().let {
    if ('.' !in it) it.removeSuffix("Z") + ".000Z" else it
}
fun floorMinute(now: Long) = now / MINUTE * MINUTE
fun retentionStart(now: Long) = (now - RETENTION_DAYS * DAY + MINUTE - 1) / MINUTE * MINUTE

private val timestamp = Regex("""\d{4}-\d{2}-\d{2}T(?:[01]\d|2[0-3]):\d{2}:[0-5]\d(?:\.\d{1,9})?(?:Z|[+-]\d{2}:\d{2})""")

fun minuteMillis(value: String?): Long {
    val instant = value?.takeIf(timestamp::matches)?.let { Instant.parseOrNull(it) }
    requireNotNull(instant) { "日時はタイムゾーン付きRFC 3339形式で指定してください。" }
    require(instant.nanosecondsOfSecond == 0 && instant.epochSeconds % 60 == 0L) { "日時は1分の境界で指定してください。" }
    return instant.toEpochMilliseconds()
}

fun validateRange(from: String?, to: String?, now: Long = nowMillis()): TimeRange {
    val start = minuteMillis(from)
    val end = minuteMillis(to)
    require(start < end) { "開始日時は終了日時より前に指定してください。" }
    require(start >= retentionStart(now)) { "保存対象は測定時刻から直近90日です。" }
    require(end <= floorMinute(now)) { "終了日時は現在の完了した分までを指定してください。" }
    return TimeRange(iso(start), iso(end))
}

fun presetRange(days: Int, now: Long = nowMillis()): TimeRange {
    val to = floorMinute(now)
    return TimeRange(iso(maxOf(retentionStart(now), to - days * DAY)), iso(to))
}

fun resolvedHeartResolution(selected: String, range: TimeRange): String {
    val start = millis(range.from)
    val end = millis(range.to)
    val resolution = if (selected == "auto") when {
        end - start <= DAY -> "1m"
        end - start <= 7 * DAY -> "5m"
        end - start <= 30 * DAY -> "1h"
        else -> "1d"
    } else selected
    val duration = bucketDuration(resolution)
    val offset = if (resolution == "1d") 9 * HOUR else 0L
    val count = (end - 1 + offset) / duration - (start + offset) / duration + 1
    require(count <= MAX_POINTS) { "返却区間は最大4096件です。期間を短くするか、粗い粒度を指定してください。" }
    return resolution
}

fun bucketDuration(resolution: String): Long = when (resolution) {
    "1m" -> MINUTE
    "5m" -> 5 * MINUTE
    "1h" -> HOUR
    "1d" -> DAY
    else -> throw IllegalArgumentException("心拍の表示粒度が不正です。")
}

fun resolvedActivityResolution(selected: String, range: TimeRange): String {
    val duration = millis(range.to) - millis(range.from)
    return when (selected) {
        "auto" -> when {
            duration <= 2 * DAY -> "1m"
            duration <= 14 * DAY -> "1h"
            else -> "1d"
        }
        "1m" -> {
            require(duration <= MAX_POINTS * MINUTE) { "1mでは最大4096分です。auto、1h、1dを指定してください。" }
            selected
        }
        "1h", "1d" -> selected
        else -> throw IllegalArgumentException("活動のresolutionは1m、1h、1d、autoから選んでください。")
    }
}

fun jstDate(time: String): String = iso(millis(time) + 9 * HOUR).take(10)
