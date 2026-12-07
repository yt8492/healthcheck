package healthcheck

import healthcheck.api.PAGE_SIZE
import healthcheck.api.ReadCache
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

class ApiTest {
    private var now = millis("2026-10-12T00:00:50Z")
    private val range = presetRange(1, now)
    private val query = "from=${range.from}&to=${range.to}"

    @Test fun emptyDataKeepsRequiredNullsAndMissingBuckets() = testApplication {
        application { dashboard(EmptyStore(), { now }) }
        val response = client.get("/api/v1/timeseries?resolution=1h")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("public, max-age=30", response.headers[HttpHeaders.CacheControl])
        val series = Json.decodeFromString<HeartResponse>(response.bodyAsText())
        assertEquals(24, series.points.size)
        assertTrue(series.points.all { it.value == null && it.availableMinutes == 0 })
        assertNull(series.summary.latest)
        assertEquals("not-synced", series.status.state)
        for (metric in ActivityMetric.entries) {
            val activity = Json.decodeFromString<ActivityResponse>(
                client.get("/api/v1/timeseries?metric=${metric.key}&resolution=1h").bodyAsText())
            assertEquals(metric, activity.metric)
            assertEquals(metric.unit, activity.unit)
            assertNull(activity.summary.total)
            assertEquals(1440, activity.summary.missingMinutes)
        }
    }

    @Test fun summaryAndStatusExposeEachMetricOnce() = testApplication {
        application { dashboard(EmptyStore(), { now }) }
        val status = client.get("/api/v1/status").bodyAsText()
        assertEquals(setOf("metrics"), Json.parseToJsonElement(status).jsonObject.keys)
        val states = Json.decodeFromString<StatusResponse>(status).metrics
        assertEquals(metrics.toSet(), states.keys)
        assertTrue(states.all { (key, value) -> key == value.metric && value.environment == "emulator" })
        val summary = Json.decodeFromString<SummaryResponse>(client.get("/api/v1/summary?$query").bodyAsText())
        assertEquals(states[HEART], summary.heart.status)
        assertNull(summary.heart.summary.avg)
        assertEquals(states[SLEEP], summary.sleep.status)
        assertEquals(0, summary.sleep.sessionCount)
        assertNull(summary.sleep.totals.asleepMinutes)
        assertEquals(ActivityMetric.entries.map { it.key }.toSet(), summary.activity.keys)
    }

    @Test fun invalidQueryDoesNotTouchStorage() = testApplication {
        var calls = 0
        application { dashboard(object : EmptyStore() {
            override fun state(metric: String) = SyncState().also { calls++ }
        }, { now }) }
        val oldest = presetRange(90, now).from
        for (path in listOf("timeseries?metric=unknown", "timeseries?metric=steps&resolution=5m",
            "timeseries?resolution=1m&resolution=1h", "timeseries?resolution=1m&from=$oldest&to=${range.to}",
            "sleep?cursor=abc", "sleep?cursor=", "summary?from=bad", "summary?metric=steps", "timeseries?to=${range.to}")) {
            val result = client.get("/api/v1/$path")
            assertEquals(HttpStatusCode.BadRequest, result.status, path)
            assertEquals("no-store", result.headers[HttpHeaders.CacheControl])
            assertEquals("invalid-query", Json.decodeFromString<ErrorResponse>(result.bodyAsText()).error.code)
        }
        assertEquals(0, calls)
    }

    @Test fun failingReadsAreSanitizedAndRetried() = testApplication {
        var reads = 0
        application { dashboard(object : EmptyStore() {
            override fun sleep(range: TimeRange): List<SleepSession> {
                if (reads++ == 0) error("private data")
                return emptyList()
            }
        }, { now }) }
        assertEquals(HttpStatusCode.OK, client.get("/healthz").status)
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/health").status)
        val result = client.get("/api/v1/sleep")
        assertEquals(HttpStatusCode.ServiceUnavailable, result.status)
        assertEquals("no-store", result.headers[HttpHeaders.CacheControl])
        assertFalse(result.bodyAsText().contains("private data"))
        repeat(2) { assertEquals(HttpStatusCode.OK, client.get("/api/v1/sleep?$query").status) }
        assertEquals(2, reads)
        now += 30_000
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/sleep?$query").status)
        assertEquals(3, reads)
    }

    @Test fun publicCacheCannotExtendRetention() = testApplication {
        application { dashboard(EmptyStore(), { now }) }
        val oldest = retentionStart(now)
        val response = client.get("/api/v1/timeseries?from=${iso(oldest)}&to=${iso(oldest + MINUTE)}")
        assertEquals("public, max-age=10", response.headers[HttpHeaders.CacheControl])
    }

    @Test fun cursorUsesIdToBreakTiesAndIsBoundToRange() = testApplication {
        val sessions = (0..PAGE_SIZE).map { fixtureSleep(range.start, HOUR, it.toString(16).padStart(64, '0')) }
        application { dashboard(object : EmptyStore() {
            override fun sleep(range: TimeRange) = sessions
        }, { now }) }
        val first = Json.decodeFromString<SleepResponse>(client.get("/api/v1/sleep?$query").bodyAsText())
        assertEquals(PAGE_SIZE, first.sessions.size)
        val cursor = assertNotNull(first.nextCursor)
        val second = Json.decodeFromString<SleepResponse>(client.get("/api/v1/sleep?$query&cursor=$cursor").bodyAsText())
        assertEquals(sessions, first.sessions + second.sessions)
        assertNull(second.nextCursor)
        val other = "from=${iso(range.start + MINUTE)}&to=${range.to}"
        assertEquals(HttpStatusCode.BadRequest, client.get("/api/v1/sleep?$other&cursor=$cursor").status)
    }

    @Test fun swaggerLoadsTheSameSpecAsPublicEndpoint() = testApplication {
        application { dashboard(EmptyStore(), { now }) }
        val html = client.get("/api/docs").bodyAsText()
        assertTrue(html.contains("/api/docs/openapi.json"))
        val spec = Json.parseToJsonElement(client.get("/api/openapi.json").bodyAsText()).jsonObject
        assertEquals(spec, Json.parseToJsonElement(client.get("/api/docs/openapi.json").bodyAsText()))
        assertEquals(setOf("timeseries", "summary", "sleep", "status", "health").map { "/api/v1/$it" }.toSet(),
            spec.getValue("paths").jsonObject.keys)
        val schemas = spec.getValue("components").jsonObject.getValue("schemas").jsonObject
        val required = schemas.getValue("PublicStatus").jsonObject.getValue("required").jsonArray
        assertTrue(JsonPrimitive("error") in required)
        assertFalse(JsonPrimitive("completedRanges") in required)
    }

    @Test fun concurrentCacheMissesShareOneReadWithoutBlockingOtherKeys() {
        val cache = ReadCache<String, Int>(2) { now }
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val first = executor.submit<Int> { cache.get("a") {
                started.countDown()
                check(finish.await(5, TimeUnit.SECONDS))
                1
            } }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val second = executor.submit<Int> { cache.get("a") { error("duplicate") } }
            assertEquals(2, cache.get("b") { 2 })
            finish.countDown()
            assertEquals(1, first.get(5, TimeUnit.SECONDS))
            assertEquals(1, second.get(5, TimeUnit.SECONDS))
            assertEquals(3, cache.get("c") { 3 })
            assertEquals(4, cache.get("a") { 4 })
        } finally {
            finish.countDown()
            executor.shutdownNow()
        }
    }
}
