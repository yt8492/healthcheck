package healthcheck.sync

import healthcheck.*
import kotlinx.serialization.Serializable

@Serializable
internal data class Segment(val startTime: String, val endTime: String, val type: String = "SLEEP_STAGE_TYPE_UNSPECIFIED") {
    fun normalized(): Segment {
        val start = millis(startTime)
        val end = millis(endTime)
        require(start < end)
        return Segment(iso(start), iso(end), type)
    }

    fun stageType(): String = if (type == "SLEEP_STAGE_TYPE_UNSPECIFIED") "unknown" else {
        require(type == type.uppercase() && type.lowercase() in sleepStages && type != "UNKNOWN")
        type.lowercase()
    }
}

@Serializable
internal data class RawSleep(
    val interval: Segment,
    val type: String = "SLEEP_TYPE_UNSPECIFIED",
    val stages: List<Segment> = emptyList(),
    val shortAwakenings: List<Segment> = emptyList(),
    val outOfBedSegments: List<Segment> = emptyList(),
    val metadata: Metadata? = null,
) {
    @Serializable data class Metadata(val nap: Boolean? = null)
}

internal fun normalizeSleep(id: String, raw: RawSleep): SleepSession {
    val session = raw.interval.normalized()
    val type = when (raw.type) {
        "STAGES", "CLASSIC" -> raw.type.lowercase()
        "SLEEP_TYPE_UNSPECIFIED" -> "unknown"
        else -> error("不正な睡眠の種類です。")
    }
    require(listOf(raw.stages, raw.shortAwakenings, raw.outOfBedSegments).all { it.size <= 10_000 })
    val primary = raw.stages.map { it.normalized() }.sortedBy { it.startTime }
    val awake = (raw.shortAwakenings + raw.outOfBedSegments).map { it.normalized() }
    (primary + raw.shortAwakenings).forEach { it.stageType() }
    require(primary.zipWithNext().all { (a, b) -> a.endTime <= b.startTime })

    // 境界ごとに覚醒区間の重なり数を更新し、短い覚醒と離床の和集合だけを加算する。
    val events = sortedMapOf(session.startTime to 0, session.endTime to 0)
    for (segment in primary + awake) {
        require(segment.startTime >= session.startTime && segment.endTime <= session.endTime)
        events.putIfAbsent(segment.startTime, 0)
        events.putIfAbsent(segment.endTime, 0)
    }
    awake.forEach {
        events[it.startTime] = events.getValue(it.startTime) + 1
        events[it.endTime] = events.getValue(it.endTime) - 1
    }
    val stages = mutableListOf<SleepStage>()
    var index = 0
    var overlaps = 0
    for ((from, to) in events.keys.zipWithNext()) {
        overlaps += events.getValue(from)
        while (index < primary.size && primary[index].endTime <= from) index++
        val base = primary.getOrNull(index)?.takeIf { it.startTime <= from }
        val stage = if (overlaps > 0) "awake" else base?.stageType() ?: "unknown"
        if (stages.lastOrNull()?.type == stage) {
            stages[stages.lastIndex] = stages.last().copy(endTime = to)
        } else {
            stages += SleepStage(from, to, stage)
        }
    }
    val totals = sleepTotals(stages, TimeRange(session.startTime, session.endTime))
    return SleepSession(id, session.startTime, session.endTime, jstDate(session.endTime), type, raw.metadata?.nap,
        stages, totals.durationMinutes, totals.asleepMinutes, totals.stageMinutes)
}
