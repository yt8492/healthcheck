package healthcheck

import healthcheck.storage.*
import healthcheck.sync.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlin.test.*
import java.util.UUID

class FirestoreIntegrationTest {
    private var now = millis("2026-10-11T03:00:30Z")
    private val range = TimeRange("2026-10-09T14:59:00.000Z", "2026-10-09T15:03:00.000Z")
    private val value = HeartValue(70.0, 60.0, 90.0)
    private val steps = ActivityMetric.STEPS
    private val project = "demo-test-" + UUID.randomUUID().toString().take(12)
    private val db = openDatabase(project, emulatorHost())
    private val store = FirestoreStore(db, { now }, true)

    @AfterTest fun close() = db.close()

    private fun putHeart(part: TimeRange, values: List<HeartValue?>) =
        store.withLease(HEART) { HeartSeries(store).replace(it, part, values) }

    private fun putActivity(part: TimeRange, values: List<ActivitySample>) =
        store.withLease(steps.key) { ActivitySeries(store, steps).replace(it, part, values) }

    private fun putSleep(part: TimeRange, sessions: List<SleepSession>) =
        store.withLease(SLEEP) { store.replaceSleep(it, part, sessions) }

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

    @Test fun activityReadsOnlyCompleteJstDaysFromAggregatesAndKeepsApiResolutionsSeparate() = testApplication {
        val day = dayStart(range.end)
        val period = TimeRange(iso(day - MINUTE), iso(day + DAY + MINUTE))
        val points = MutableList(period.minutes) { ActivitySample.Missing }
        points[0] = ActivitySample.known(3.0)
        points[1] = ActivitySample.known(0.0)
        points[2] = ActivitySample.Omitted
        points[1440] = ActivitySample.known(12.0)
        points[1441] = ActivitySample.known(5.0)
        putActivity(period, points)
        val expected = activityDisplay(period, points, "1d")
        assertEquals(listOf(3.0, 12.0, 5.0), expected.points.map { it.total })
        assertEquals(listOf(true, false, true), expected.summary.days.map { it.partialDay })
        assertEquals(1, expected.summary.omittedMinutes)
        assertEquals(1437, expected.summary.missingMinutes)
        for (resolution in listOf("1m", "1h", "1d")) {
            assertEquals(expected.summary, store.activity(steps, period, resolution).summary)
        }
        // 集計対象日の元データをテスト用DBから除き、日別APIが分値に依存しないことを確認する。
        for (hour in listOf(day, day + 23 * HOUR)) {
            store.activityCollection(steps).document(iso(hour)).delete().get()
        }
        application { dashboard(store, { now }) }
        val q = "from=${period.from}&to=${period.to}"
        suspend fun series(resolution: String) = Json.decodeFromString<ActivityResponse>(
            client.get("/api/v1/timeseries?metric=steps&resolution=$resolution&$q").bodyAsText())
        val daily = series("1d")
        assertEquals(expected.points, daily.points)
        assertEquals(expected.summary, daily.summary)
        val summary = Json.decodeFromString<SummaryResponse>(client.get("/api/v1/summary?$q").bodyAsText())
        assertEquals(expected.summary, summary.activity.getValue("steps").summary)
        val hourly = series("1h")
        assertEquals(26, hourly.points.size)
        assertEquals(8.0, hourly.summary.total)
        assertEquals(period.minutes, series("1m").points.size)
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

    @Test fun failedLaterPagePreservesDataAndStillSyncsOtherMetrics() = runBlocking {
        putHeart(range, List(4) { value })
        val before = store.state(HEART)
        var attempts = 0
        HttpClient(MockEngine { request ->
            when {
                request.url.encodedPath.endsWith("identity") -> respond("""{"healthUserId":"fixture"}""")
                "heart-rate" !in request.url.encodedPath -> respond("{}")
                ++attempts == 1 -> respond("""{"nextPageToken":"more"}""")
                else -> respond("private", HttpStatusCode.Forbidden)
            }
        }).use { http ->
            val result = syncMetrics(store, metrics, range) { GoogleHealth(http, { "fixture" }) }
            assertEquals(listOf(HEART), result.filterValues { !it }.keys.toList())
        }
        assertEquals(before.lastSuccessAt, store.state(HEART).lastSuccessAt)
        assertEquals(SyncErrorCode.ACCESS_DENIED, store.state(HEART).error?.code)
        assertEquals(4, store.heart(range, "1m").summary.availableMinutes)
        assertEquals(range, store.state(SLEEP).lastRange)
        assertEquals(range, store.state(steps.key).lastRange)
    }

    @Test fun upstreamToPublicApiRoundTripAndReplayDoNotRewriteMeasurements() = testApplication {
        val end = iso(range.start + MINUTE)
        val interval = """"startTime":"${range.from}","endTime":"$end""""
        val name = "users/private/dataTypes/sleep/dataPoints/abc"
        HttpClient(MockEngine { req ->
            when {
                req.url.encodedPath.endsWith("identity") -> respond("""{"healthUserId":"private"}""")
                "/heart-rate/" in req.url.encodedPath -> respond("""{"rollupDataPoints":[{$interval,
                    "heartRate":{"beatsPerMinuteAvg":70,"beatsPerMinuteMin":60,"beatsPerMinuteMax":90}}]}""")
                "/sleep/" in req.url.encodedPath -> respond("""{"dataPoints":[{"dataPointName":"$name",
                    "sleep":{"interval":{$interval},"stages":[{$interval,"type":"ASLEEP"}]}}]}""")
                "/steps/" in req.url.encodedPath -> respond("""{"rollupDataPoints":[{$interval,"steps":{"countSum":"0"}}]}""")
                else -> error("unexpected request")
            }
        }).use { http ->
            suspend fun sync() {
                val results = syncMetrics(store, listOf(HEART, SLEEP, steps.key), range) { GoogleHealth(http, { "fixture" }) }
                assertTrue(results.values.all { it }, results.toString())
            }
            sync()
            val hour = hourStart(range.start)
            val refs = listOf(store.heartRef(hour), store.displayRef(hour, false), store.displayRef(dayStart(hour), true),
                store.activityCollection(steps).document(iso(hour)), store.activityDays(steps).document(iso(dayStart(hour))),
                db.document("sleepSessions/${sha256(name)}"))
            fun timestamps() = refs.map { assertNotNull(it.get().get().updateTime) }
            val before = timestamps()
            now += MINUTE
            sync()
            assertEquals(before, timestamps())
        }
        application { dashboard(store, { now }) }
        val query = "from=${range.from}&to=${range.to}"
        val summary = Json.decodeFromString<SummaryResponse>(client.get("/api/v1/summary?$query").bodyAsText())
        assertEquals(70.0, summary.heart.summary.avg)
        assertEquals(1.0, summary.sleep.totals.asleepMinutes)
        assertEquals(0.0, summary.activity.getValue("steps").summary.total)
        val sleep = client.get("/api/v1/sleep?$query").bodyAsText()
        assertFalse(sleep.contains("private"))
        assertEquals(sha256(name), Json.decodeFromString<SleepResponse>(sleep).sessions.single().id)
    }

    @Test fun credentialsFailureKeepsPriorSuccessAndStillPrunesExpiredMinutes() = runBlocking {
        putActivity(range, List(4) { ActivitySample.known(1.0) })
        val prior = store.state(steps.key)
        now = range.start + 90 * DAY + 2 * MINUTE
        val results = syncMetrics(store, listOf(steps.key), presetRange(1, now)) {
            throw SyncFailure(SyncErrorCode.REAUTH_REQUIRED)
        }
        assertEquals(false, results[steps.key])
        val after = store.state(steps.key)
        assertEquals(prior.lastSuccessAt, after.lastSuccessAt)
        assertEquals(SyncErrorCode.REAUTH_REQUIRED, after.error?.code)
        val second = store.activityCollection(steps).document(iso(hourStart(range.end))).get().get()
        assertEquals(listOf(ActivitySample.Missing, ActivitySample.known(1.0), ActivitySample.known(1.0)),
            second.activityValues(steps, hourStart(range.end)).take(3))
    }

    @Test fun sleepAndActivityPageFailuresKeepPreviousSnapshotsAndAllowHeartSync() = runBlocking {
        val session = fixtureSleep(range.start, MINUTE)
        val samples = List(4) { ActivitySample.known(2.0) }
        putSleep(range, listOf(session))
        putActivity(range, samples)
        val success = iso(now)
        now += MINUTE
        HttpClient(MockEngine { req ->
            when {
                req.url.encodedPath.endsWith("identity") -> respond("""{"healthUserId":"fixture"}""")
                "/heart-rate/" in req.url.encodedPath -> respond("{}")
                else -> respond("""{"nextPageToken":"repeated"}""")
            }
        }).use { http ->
            val result = syncMetrics(store, listOf(SLEEP, steps.key, HEART), range) { GoogleHealth(http, { "fixture" }) }
            assertEquals(mapOf(SLEEP to false, steps.key to false, HEART to true), result)
        }
        for (key in listOf(SLEEP, steps.key)) {
            val state = store.state(key)
            assertEquals(SyncErrorCode.INVALID_UPSTREAM_DATA, state.error?.code)
            assertEquals(success, state.lastSuccessAt)
            assertEquals(listOf(range), state.completedRanges)
        }
        assertEquals(listOf(session), store.sleep(range))
        assertEquals(samples, store.activitySamples(steps, range))
        assertEquals(iso(now), store.state(HEART).lastSuccessAt)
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
