package healthcheck

import healthcheck.sync.RawSleep
import healthcheck.sync.Segment
import healthcheck.sync.normalizeSleep
import kotlin.test.*

class NormalizeSleepTest {
    private val start = millis("2026-10-10T14:30:00Z")
    private fun time(min: Int) = iso(start + min * MINUTE)
    private fun range(from: Int, to: Int) = TimeRange(time(from), time(to))
    private fun segment(from: Int, to: Int, type: String = "AWAKE") = Segment(time(from), time(to), type)

    @Test fun overlappingAwakeningsAndOutOfBedAreCountedOnce() {
        val session = normalizeSleep("id", RawSleep(segment(0, 60), "STAGES",
            stages = listOf(segment(30, 60, "DEEP"), segment(0, 20, "LIGHT"), segment(20, 30)),
            shortAwakenings = listOf(segment(10, 23), segment(19, 25)), outOfBedSegments = listOf(segment(25, 35))))
        assertEquals("2026-10-11", session.wakeDate)
        assertEquals(listOf("light", "awake", "deep"), session.stages.map { it.type })
        assertEquals(25.0, session.stageMinutes["awake"])
        assertEquals(35.0, session.asleepMinutes)
        val partial = summarizeSleep(listOf(session), range(5, 40))
        assertEquals(10.0, partial.totals.asleepMinutes)
        assertEquals(60.0, partial.days.single().sessions.single().durationMinutes)
    }

    @Test fun missingStagesStayUnknownAndNapsShareWakeDate() {
        val night = normalizeSleep("night", RawSleep(segment(0, 60)))
        val nap = normalizeSleep("nap", RawSleep(segment(65, 90), "CLASSIC", listOf(segment(70, 80, "ASLEEP"))))
        val combined = summarizeSleep(listOf(night, nap), range(0, 90))
        assertNull(night.asleepMinutes)
        assertEquals(2, combined.days.single().sessions.size)
        assertEquals(75.0, combined.totals.stageMinutes["unknown"])
        assertEquals(10.0, combined.totals.asleepMinutes)
    }

    @Test fun rejectsOutOfBoundsOverlappingAndReversedSleepIntervals() {
        for (stages in listOf(listOf(segment(-1, 10)), listOf(segment(0, 15), segment(14, 30)),
            listOf(segment(30, 0)), listOf(segment(2, 2)), listOf(segment(0, 5, "BAD")))) {
            assertFailsWith<IllegalArgumentException> { normalizeSleep("id", RawSleep(segment(0, 30), stages = stages)) }
        }
    }
}
