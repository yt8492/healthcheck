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
        assertEquals(points, store.activity(steps, range))
        val result = activitySummary(range, store.activity(steps, range))
        assertEquals(listOf(0.0, 12.0), result.days.map { it.total })
        assertEquals(1, result.missingMinutes)
        assertEquals(1, result.omittedMinutes)
        putActivity(range.copy(from = iso(range.start + MINUTE)), List(3) { ActivitySample.Missing })
        assertEquals(range.from, store.state(steps.key).dataThrough)
        putActivity(range, List(4) { ActivitySample.Missing })
        assertEquals(old.from, store.state(steps.key).dataThrough)
        assertEquals(listOf(old, range), store.state(steps.key).completedRanges)
        assertTrue(store.activity(ActivityMetric.DISTANCE, old).all { it == ActivitySample.Missing })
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
        assertEquals(2, store.activity(steps, range).count { it.value != null })
        assertEquals(listOf(after), store.sleep(range))
        assertFalse(db.document("sleepSessions/" + before.id).get().get().exists())
        assertFalse(store.displayRef(dayStart(range.start), true).get().get().exists())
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
                store.activityCollection(steps).document(iso(hour)), db.document("sleepSessions/${sha256(name)}"))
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
        assertEquals(samples, store.activity(steps, range))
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
