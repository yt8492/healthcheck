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

class BackendIntegrationTest : FirestoreFixture() {
    @Test fun activityReadsOnlyCompleteJstDaysFromAggregatesAndKeepsApiResolutionsSeparate() = testApplication {
        val day = activityDay()
        val period = TimeRange(iso(day - MINUTE), iso(day + DAY + MINUTE))
        val points = MutableList(period.minutes) { ActivitySample.Missing }
        points[0] = ActivitySample.known(3.0)
        points[1] = ActivitySample.known(0.0)
        points[2] = ActivitySample.Omitted
        points[1440] = ActivitySample.known(12.0)
        points[1441] = ActivitySample.known(5.0)
        putActivity(period, points)
        val expected = expectedDailyActivity(period, points)
        assertEquals(listOf(3.0, 12.0, 5.0), expected.points.map { it.total })
        assertEquals(listOf(true, false, true), expected.summary.days.map { it.partialDay })
        assertEquals(1, expected.summary.omittedMinutes)
        assertEquals(1437, expected.summary.missingMinutes)
        for (resolution in listOf("1m", "1h", "1d")) {
            assertEquals(expected.summary, store.activity(steps, period, resolution).summary)
        }
        // 集計対象日の元データをテスト用DBから除き、日別APIが分値に依存しないことを確認する。
        for (hour in listOf(day, day + 23 * HOUR)) {
            deleteStepsHour(hour)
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
            fun timestamps() = measurementTimestamps(sha256(name))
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
        assertEquals(listOf(ActivitySample.Missing, ActivitySample.Missing, ActivitySample.known(1.0), ActivitySample.known(1.0)),
            storedSteps(range))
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
        assertEquals(samples, storedSteps(range))
        assertEquals(iso(now), store.state(HEART).lastSuccessAt)
    }
}
