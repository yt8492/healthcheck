package healthcheck

import healthcheck.storage.SyncFailure
import healthcheck.storage.sha256
import healthcheck.sync.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.*

class GoogleHealthTest {
    private val range = TimeRange("2026-10-10T00:00:00.000Z", "2026-10-10T00:03:00.000Z")
    private val heart = """"heartRate":{"beatsPerMinuteAvg":60,"beatsPerMinuteMin":55,"beatsPerMinuteMax":65}"""
    private fun row(index: Int, fields: String) =
        """{"startTime":"${iso(range.start + index * MINUTE)}","endTime":"${iso(range.start + (index + 1) * MINUTE)}",$fields}"""
    private fun page(vararg rows: String) = """{"rollupDataPoints":[${rows.joinToString(",")}]}"""

    private fun withApi(handler: MockRequestHandler, block: suspend (GoogleHealth) -> Unit) = runBlocking {
        HttpClient(MockEngine(handler)).use { client -> block(GoogleHealth(client, { "test-access" }, { error("unexpected retry") })) }
    }

    @Test fun readsAllPagesWithSameWindowAndSourceAndPreservesGaps() {
        val bodies = mutableListOf<JsonObject>()
        withApi({ req ->
            assertEquals(HttpMethod.Post, req.method)
            assertEquals("/v4/users/me/dataTypes/heart-rate/dataPoints:rollUp", req.url.encodedPath)
            assertEquals("Bearer test-access", req.headers[HttpHeaders.Authorization])
            val body = Json.parseToJsonElement(req.body.toByteArray().decodeToString()).jsonObject
            bodies += body
            if (bodies.size == 1) respond("""{"rollupDataPoints":[${row(0, heart)}],"nextPageToken":"next"}""")
            else respond(page(row(2, heart)))
        }) { api ->
            val point = HeartValue(60.0, 55.0, 65.0)
            assertEquals(listOf(point, null, point), api.heart(range))
        }
        val expected = Json.parseToJsonElement("""{"range":{"startTime":"${range.from}","endTime":"${range.to}"},
            "windowSize":"60s","pageSize":10000,"dataSourceFamily":"$SOURCE_FAMILY"}""").jsonObject
        assertEquals(expected, bodies.first())
        assertEquals(JsonObject(expected + ("pageToken" to JsonPrimitive("next"))), bodies[1])
    }

    @Test fun rejectsDuplicateInvalidAndOutOfRangePointsAndPageCycles() {
        val point = row(0, heart)
        for (invalid in listOf(page(point, point), page(row(-1, heart)), page(row(3, heart)),
            page(point.replace("00.000Z", "00.0000001Z")), page(point.replace("Avg\":60", "Avg\":70")),
            page(point.replace("Min\":55", "Min\":0")), "{", """{"nextPageToken":"loop"}""")) {
            withApi({ respond(invalid) }) { api ->
                assertEquals(SyncErrorCode.INVALID_UPSTREAM_DATA, assertFailsWith<SyncFailure> { api.heart(range) }.code)
            }
        }
    }

    @Test fun distinguishesZeroOmissionAndMissingRecord() {
        withApi({ respond(page(row(0, """"steps":{"countSum":"0"}"""), row(1, """"steps":{}"""))) }) { api ->
            assertEquals(listOf(ActivitySample.known(0.0), ActivitySample.Omitted, ActivitySample.Missing),
                api.activity(ActivityMetric.STEPS, range))
        }
    }

    @Test fun convertsMillimetersAndSumsZoneMinutesOnce() {
        val cases = listOf(
            Triple(ActivityMetric.DISTANCE, """"distance":{"millimetersSum":"1234"}""", 1.234),
            Triple(ActivityMetric.CALORIES, """"totalCalories":{"kcalSum":1.25}""", 1.25),
            Triple(ActivityMetric.ZONE, """"activeZoneMinutes":{"sumInCardioHeartZone":"2","sumInPeakHeartZone":"1","sumInFatBurnHeartZone":"3"}""", 6.0),
        )
        for ((metric, payload, expected) in cases) {
            withApi({ respond(page(row(1, payload))) }) { api -> assertEquals(expected, api.activity(metric, range)[1].value) }
        }
    }

    @Test fun rejectsUnsafeActivityNumbers() {
        for (count in listOf("\"9007199254740992\"", "\"-1\"", "\"1.5\"", "false", "null")) {
            withApi({ respond(page(row(0, """"steps":{"countSum":$count}"""))) }) { api ->
                assertEquals(SyncErrorCode.INVALID_UPSTREAM_DATA, assertFailsWith<SyncFailure> { api.activity(ActivityMetric.STEPS, range) }.code)
            }
        }
    }

    @Test fun waitsAsRequestedThenBacksOffForTransientFailures() = runBlocking {
        val delays = mutableListOf<Long>()
        var count = 0
        HttpClient(MockEngine {
            when (++count) {
                1 -> respond("", HttpStatusCode.TooManyRequests, headersOf(HttpHeaders.RetryAfter, "3"))
                2 -> respond("", HttpStatusCode.InternalServerError)
                else -> respond("{}")
            }
        }).use { client ->
            val api = GoogleHealth(client, { "access" }, { delays += it })
            assertEquals(List<HeartValue?>(3) { null }, api.heart(range))
            assertEquals(listOf(3000L, 2000L), delays)
        }
    }

    @Test fun neverShortensLongRetryAfterOrRetriesAuthorizationErrors() {
        for ((status, code) in listOf(429 to SyncErrorCode.UPSTREAM_UNAVAILABLE, 403 to SyncErrorCode.ACCESS_DENIED, 401 to SyncErrorCode.REAUTH_REQUIRED)) {
            var count = 0
            withApi({
                count++
                respond("private", HttpStatusCode.fromValue(status), headersOf(HttpHeaders.RetryAfter, "120"))
            }) { api ->
                val failure = assertFailsWith<SyncFailure> { api.verifyIdentity() }
                assertEquals(code, failure.code)
                assertFalse(failure.toString().contains("private"))
            }
            assertEquals(1, count)
        }
    }

    @Test fun tokenRefreshFailureDoesNotSendARequest() = runBlocking {
        HttpClient(MockEngine { error("unexpected request") }).use { client ->
            val api = GoogleHealth(client, { throw SyncFailure(SyncErrorCode.REAUTH_REQUIRED) })
            assertEquals(SyncErrorCode.REAUTH_REQUIRED, assertFailsWith<SyncFailure> { api.verifyIdentity() }.code)
        }
    }

    @Test fun reconcilesSleepByEndTimeAndRemovesTheUpstreamIdentity() {
        val name = "users/private/dataTypes/sleep/dataPoints/abc"
        val end = iso(range.start + MINUTE)
        var calls = 0
        withApi({ req ->
            assertEquals(HttpMethod.Get, req.method)
            assertTrue(req.url.encodedPath.endsWith("/sleep/dataPoints:reconcile"))
            assertEquals("25", req.url.parameters["pageSize"])
            assertEquals(SOURCE_FAMILY, req.url.parameters["dataSourceFamily"])
            assertEquals("""sleep.interval.end_time >= "${range.from}" AND sleep.interval.end_time < "${range.to}"""",
                req.url.parameters["filter"])
            if (calls++ == 0) respond("""{"nextPageToken":"more"}""") else {
                assertEquals("more", req.url.parameters["pageToken"])
                respond("""{"dataPoints":[{"dataPointName":"$name","sleep":{
                    "interval":{"startTime":"${range.from}","endTime":"$end"},"metadata":{"nap":true},"other":"private"}}]}""")
            }
        }) { api ->
            val session = api.sleep(range).single()
            assertEquals(sha256(name), session.id)
            assertFalse(Json.encodeToString(session).contains("private"))
            assertEquals(true, session.nap)
            assertNull(session.asleepMinutes)
        }
        assertEquals(2, calls)
    }

    @Test fun interruptedSleepPaginationNeverReturnsPartialResults() {
        var calls = 0
        withApi({
            if (calls++ == 0) respond("""{"nextPageToken":"more"}""") else respond("private", HttpStatusCode.Unauthorized)
        }) { api -> assertEquals(SyncErrorCode.REAUTH_REQUIRED, assertFailsWith<SyncFailure> { api.sleep(range) }.code) }
    }

    @Test fun callbackStateMustMatchAndSecretsReplaceEvenPermissiveFiles() {
        assertFalse(validState(null, "abc"))
        assertFalse(validState("ab", "abc"))
        assertTrue(validState("abc", "abc"))
        val dir = Files.createTempDirectory("healthcheck-oauth")
        val target = dir.resolve("token.json")
        try {
            Files.writeString(target, "old")
            Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-r--r--"))
            savePrivateFile(target, "new")
            assertEquals("new\n", Files.readString(target))
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(target)))
        } finally {
            Files.deleteIfExists(target)
            Files.deleteIfExists(dir)
        }
    }
}
