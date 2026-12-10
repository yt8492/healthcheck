package healthcheck

import healthcheck.storage.*
import kotlin.test.*

class FirestoreIntegrationTest : FirestoreFixture() {
    @Test fun heartReplacesOnlyRequestedMinutesAndUpdatesDailyAggregates() {
        val points = listOf(value, null, value, value)
        assertEquals(2, putHeart(range, points))
        assertEquals(0, putHeart(range, points))
        val day = dayStart(range.start)
        val first = store.displayRef(day, true).get().get().updateTime
        assertEquals(0, store.rebuildAggregates(range))
        val tail = range.copy(from = iso(range.start + MINUTE))
        assertEquals(1, putHeart(tail, List(3) { null }))
        assertEquals(first, store.displayRef(day, true).get().get().updateTime)
        assertEquals(range.from, store.state(HEART).dataThrough)
        for (r in listOf("1m", "5m", "1h", "1d")) {
            val summary = store.heart(range, r).summary
            assertEquals(70.0, summary.avg)
            assertEquals(1, summary.availableMinutes)
            assertEquals(4, summary.totalMinutes)
        }
        assertEquals(1, putHeart(range, List(4) { null }))
        assertNull(store.state(HEART).dataThrough)
        assertNull(store.heart(range, "1d").summary.avg)
    }

    @Test fun readsLegacyDocumentsAndBackfillsMissingAggregatesIdempotently() {
        val start = hourStart(range.start)
        val hour = TimeRange(iso(start), iso(start + HOUR))
        val ref = store.heartRef(start)
        ref.set(mapOf("metric" to HEART, "hourStart" to hour.from, "schemaVersion" to 1, "sourceFamily" to SOURCE_FAMILY,
            "contentHash" to "legacy", "updatedAt" to iso(now), "points" to List(60) {
                if (it == 4) mapOf("avg" to 70, "min" to 60, "max" to 90) else null
            })).get()
        val before = ref.get().get().updateTime
        val raw = store.heart(hour, "5m")
        assertEquals(70.0, raw.summary.avg)
        assertEquals(2, store.rebuildAggregates(hour))
        assertEquals(0, store.rebuildAggregates(hour))
        assertEquals(raw, store.heart(hour, "5m"))
        assertEquals(before, ref.get().get().updateTime)
        assertNull(store.state(HEART).lastSuccessAt)
        ref.delete().get()
        assertEquals(raw.summary, store.heart(hour, "1h").summary)
    }

    @Test fun activityRetainsZeroOmittedMissingAndPreviousLatest() {
        val old = TimeRange(iso(range.start - DAY), iso(range.start - DAY + MINUTE))
        putActivity(old, listOf(ActivitySample.known(5.0)))
        val points = listOf(ActivitySample.known(0.0), ActivitySample.Omitted, ActivitySample.known(12.0), ActivitySample.Missing)
        assertEquals(2, putActivity(range, points))
        assertEquals(0, putActivity(range, points))
        assertEquals(points, store.activitySamples(steps, range))
        val result = store.activity(steps, range, "1d").summary
        assertEquals(listOf(0.0, 12.0), result.days.map { it.total })
        assertEquals(1, result.missingMinutes)
        assertEquals(1, result.omittedMinutes)
        putActivity(range.copy(from = iso(range.start + MINUTE)), List(3) { ActivitySample.Missing })
        assertEquals(range.from, store.state(steps.key).dataThrough)
        putActivity(range, List(4) { ActivitySample.Missing })
        assertEquals(old.from, store.state(steps.key).dataThrough)
        assertEquals(listOf(old, range), store.state(steps.key).completedRanges)
        assertTrue(store.activitySamples(ActivityMetric.DISTANCE, old).all { it == ActivitySample.Missing })
    }

    @Test fun dailyActivityCorrectsPartialUpdatesAndCanRemoveTheLastValue() {
        val day = dayStart(range.end)
        val period = TimeRange(iso(day), iso(day + DAY))
        val first = TimeRange(iso(day), iso(day + MINUTE))
        val last = TimeRange(iso(day + DAY - MINUTE), iso(day + DAY))
        fun summary() = store.activity(steps, period, "1d").summary
        putActivity(first, listOf(ActivitySample.known(2.0)))
        putActivity(last, listOf(ActivitySample.known(3.0)))
        assertEquals(5.0, summary().total)
        putActivity(first, listOf(ActivitySample.Omitted))
        assertEquals(3.0, summary().total)
        putActivity(last, listOf(ActivitySample.known(0.0)))
        assertEquals(0.0, summary().total)
        putActivity(last, listOf(ActivitySample.Missing))
        assertNull(summary().total)
        assertEquals(1, summary().omittedMinutes)
        assertEquals(1439, summary().missingMinutes)
        putActivity(first, listOf(ActivitySample.Missing))
        assertEquals(1440, summary().missingMinutes)
        val ref = store.activityDays(steps).document(period.from)
        val before = assertNotNull(ref.get().get().updateTime)
        putActivity(first, listOf(ActivitySample.Missing))
        assertEquals(before, ref.get().get().updateTime)
    }

    @Test fun activityBackfillHandlesMixedDaysWithoutChangingMeasurementsOrSyncState() {
        val day = dayStart(range.end) - DAY
        val period = TimeRange(iso(day), iso(day + 2 * DAY))
        val points = List(period.minutes) { i -> if (i % 3 == 0) ActivitySample.known(0.1) else ActivitySample.Missing }
        val expected = activityDisplay(period, points, "1d")
        for (metric in ActivityMetric.entries) {
            store.withLease(metric.key) { ActivitySeries(store, metric).replace(it, period, points) }
            val state = store.state(metric.key)
            val hour = store.activityCollection(metric).document(period.from)
            val before = hour.get().get().updateTime
            val ref = store.activityDays(metric).document(iso(day + DAY))
            ref.delete().get()
            assertEquals(expected, store.activity(metric, period, "1d"))
            assertFalse(ref.get().get().exists())
            assertEquals(1, store.rebuildActivityDays(metric, range))
            assertEquals(0, store.rebuildActivityDays(metric, period))
            assertEquals(expected, store.activity(metric, period, "1d"))
            assertEquals(state, store.state(metric.key))
            assertEquals(before, hour.get().get().updateTime)
        }
    }

    @Test fun sleepCorrectsByIdAndDeletesOnlyEndTimesInRange() {
        val first = fixtureSleep(range.start - HOUR, HOUR + MINUTE)
        val other = fixtureSleep(range.start - 2 * HOUR, 2 * HOUR + 2 * MINUTE)
        assertEquals(2, putSleep(range, listOf(first, other)))
        assertEquals(0, putSleep(range, listOf(first, other)))
        val changed = fixtureSleep(range.start - DAY, DAY, first.id)
        val part = range.copy(to = other.endTime)
        assertEquals(1, putSleep(part, listOf(changed)))
        assertEquals(listOf(changed, other), store.sleep(TimeRange(iso(range.start - DAY), range.to)))
        assertEquals(1, putSleep(part, emptyList()))
        assertEquals(listOf(other), store.sleep(range))
        assertEquals(other.endTime, store.state(SLEEP).dataThrough)
    }

    @Test fun leasesArePerMetricAndCannotOverwriteAnotherOwner() {
        val owner = store.acquire(HEART)
        assertFailsWith<LeaseBusy> { store.acquire(HEART) }
        store.prune(SLEEP)
        now += 10 * MINUTE
        assertFailsWith<LeaseExpired> { HeartSeries(store).replace(owner, range, List(4) { null }) }
        val other = store.acquire(HEART)
        store.failure(owner, SyncErrorCode.STORAGE_ERROR)
        HeartSeries(store).replace(other, range, List(4) { value })
        assertNull(store.state(HEART).error)
    }

    @Test fun expiryClearsOnlyExpiredMinutesAndEndsSleepAtCutoff() {
        putHeart(range, List(4) { value })
        putActivity(range, List(4) { ActivitySample.known(1.0) })
        val before = fixtureSleep(range.start - HOUR, HOUR + MINUTE)
        val after = fixtureSleep(range.start - 2 * HOUR, 2 * HOUR + 3 * MINUTE)
        putSleep(range, listOf(before, after))
        now = range.start + 90 * DAY + 2 * MINUTE
        listOf(HEART, SLEEP, steps.key).forEach { store.prune(it) }
        assertEquals(2, store.heart(range, "1m").summary.availableMinutes)
        assertEquals(2, store.activitySamples(steps, range).count { it.value != null })
        assertEquals(listOf(after), store.sleep(range))
        assertFalse(db.document("sleepSessions/" + before.id).get().get().exists())
        assertFalse(store.displayRef(dayStart(range.start), true).get().get().exists())
        assertFalse(store.activityDays(steps).document(iso(dayStart(range.start))).get().get().exists())
        assertFalse(store.activityDays(steps).document(iso(dayStart(range.end))).get().get().exists())
    }

    @Test fun emptyHeartHoursArePersistedOnceAndLatestRollsBackOnDeletion() {
        val old = TimeRange(iso(range.start - DAY), iso(range.start - DAY + MINUTE))
        putHeart(old, listOf(value))
        putHeart(range, List(4) { value })
        putHeart(range, List(4) { null })
        assertEquals(old.from, store.state(HEART).dataThrough)
        val ref = store.displayRef(hourStart(range.start), false)
        val first = assertNotNull(ref.get().get().updateTime)
        assertEquals(0, putHeart(range, List(4) { null }))
        assertEquals(first, ref.get().get().updateTime)
        assertNull(store.heart(range, "1h").summary.avg)
    }
}
