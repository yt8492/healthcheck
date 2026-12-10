package healthcheck

import healthcheck.storage.sha256

fun fixtureSleep(start: Long, duration: Long = 8 * HOUR, id: String = sha256(start.toString())): SleepSession {
    fun at(fraction: Double) = iso(start + (duration * fraction).toLong())
    val nap = duration < HOUR
    val stages = buildList {
        add(SleepStage(at(0.0), at(0.1), if (nap) "asleep" else "light"))
        add(SleepStage(at(0.1), at(0.12), "awake"))
        if (nap) {
            add(SleepStage(at(0.12), at(1.0), "asleep"))
        } else {
            add(SleepStage(at(0.12), at(0.25), "light"))
            add(SleepStage(at(0.25), at(0.5), "deep"))
            add(SleepStage(at(0.5), at(0.75), "rem"))
            add(SleepStage(at(0.75), at(1.0), "light"))
        }
    }
    val totals = sleepTotals(stages, TimeRange(at(0.0), at(1.0)))
    return SleepSession(id, at(0.0), at(1.0), jstDate(at(1.0)), if (nap) "classic" else "stages", nap,
        stages, totals.durationMinutes, totals.asleepMinutes, totals.stageMinutes)
}
