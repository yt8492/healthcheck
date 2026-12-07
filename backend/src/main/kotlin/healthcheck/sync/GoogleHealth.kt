package healthcheck.sync

import healthcheck.*
import healthcheck.storage.SyncFailure
import healthcheck.storage.sha256
import healthcheck.storage.valid
import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

private const val BASE = "https://health.googleapis.com/v4/users/me"
private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L
internal val upstreamJson = Json { ignoreUnknownKeys = true }

private fun JsonObject.string(key: String): String = getValue(key).jsonPrimitive.let {
    require(it.isString)
    it.content
}

private fun JsonElement.number(): Double = jsonPrimitive.let {
    require(!it.isString)
    it.double.also { n -> require(n.isFinite() && n >= 0) }
}

private fun JsonObject.activityValue(metric: ActivityMetric): ActivitySample {
    val (key, fields) = when (metric) {
        ActivityMetric.STEPS -> "steps" to listOf("countSum")
        ActivityMetric.DISTANCE -> "distance" to listOf("millimetersSum")
        ActivityMetric.CALORIES -> "totalCalories" to listOf("kcalSum")
        ActivityMetric.ZONE -> "activeZoneMinutes" to listOf("sumInCardioHeartZone", "sumInPeakHeartZone", "sumInFatBurnHeartZone")
    }
    val payload = get(key)?.jsonObject ?: return ActivitySample.Omitted
    val present = fields.filter(payload::containsKey)
    if (present.isEmpty()) return ActivitySample.Omitted
    if (metric == ActivityMetric.CALORIES) return ActivitySample.known(payload.getValue("kcalSum").number())
    val sum = present.sumOf { field ->
        val raw = payload.string(field)
        require(raw.all { it in '0'..'9' })
        raw.toLong().also { require(it in 0..MAX_SAFE_INTEGER) }
    }
    require(sum <= MAX_SAFE_INTEGER)
    return ActivitySample.known(if (metric == ActivityMetric.DISTANCE) sum / 1000.0 else sum.toDouble())
}

internal class GoogleHealth(
    private val http: HttpClient,
    private val token: () -> String,
    private val wait: suspend (Long) -> Unit = { delay(it) },
) {
    private fun retryDelay(header: String?): Long {
        val value = header ?: return 0L
        value.toDoubleOrNull()?.let { return (it * 1000).toLong() }
        return runCatching {
            ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - nowMillis()
        }.getOrDefault(0)
    }

    private suspend fun request(path: String, configure: HttpRequestBuilder.() -> Unit = {}): JsonObject {
        for (attempt in 0..3) {
            val access = token()
            val response = try {
                http.request("$BASE/$path") {
                    bearerAuth(access)
                    configure()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            val status = response?.status?.value
            when {
                response == null -> Unit
                response.status.isSuccess() -> return validated { upstreamJson.parseToJsonElement(response.bodyAsText()).jsonObject }
                status == 401 -> throw SyncFailure(SyncErrorCode.REAUTH_REQUIRED)
                status == 403 -> throw SyncFailure(SyncErrorCode.ACCESS_DENIED)
                status != 429 && response.status.value < 500 -> throw SyncFailure(SyncErrorCode.UPSTREAM_UNAVAILABLE)
            }
            if (attempt == 3) break
            val retry = retryDelay(response?.headers?.get(HttpHeaders.RetryAfter))
            if (retry > 30_000) break
            wait(maxOf(1000L shl attempt, retry))
        }
        throw SyncFailure(SyncErrorCode.UPSTREAM_UNAVAILABLE)
    }

    private inline fun <T> validated(block: () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        throw SyncFailure(SyncErrorCode.INVALID_UPSTREAM_DATA)
    }

    suspend fun verifyIdentity() {
        val identity = request("identity")
        validated { require(identity.string("healthUserId").isNotBlank()) }
    }

    private suspend fun pages(
        collection: String, limit: Int, fetch: suspend (String?) -> JsonObject, consume: (JsonObject) -> Unit,
    ) {
        val tokens = mutableSetOf<String>()
        var next: String? = null
        do {
            val body = fetch(next)
            next = validated {
                body[collection]?.jsonArray?.forEach { consume(it.jsonObject) }
                if ("nextPageToken" !in body) null else body.string("nextPageToken").takeIf { it.isNotEmpty() }?.also {
                    require(tokens.size < limit && tokens.add(it))
                }
            }
        } while (next != null)
    }

    private suspend fun <T> rollUp(
        metric: String, range: TimeRange, missing: T, value: (JsonObject) -> T,
    ): List<T> {
        val start = range.start
        val end = range.end
        val points = MutableList(range.minutes) { missing }
        val seen = BooleanArray(points.size)
        pages("rollupDataPoints", 100, { page ->
            request("dataTypes/$metric/dataPoints:rollUp") {
                method = HttpMethod.Post
                contentType(ContentType.Application.Json)
                setBody(buildJsonObject {
                    putJsonObject("range") {
                        put("startTime", range.from)
                        put("endTime", range.to)
                    }
                    put("windowSize", "60s")
                    put("pageSize", 10000)
                    put("dataSourceFamily", SOURCE_FAMILY)
                    if (page != null) put("pageToken", page)
                }.toString())
            }
        }) { raw ->
            val from = minuteMillis(raw.string("startTime"))
            val to = minuteMillis(raw.string("endTime"))
            require(to - from == MINUTE && from >= start && to <= end)
            val index = ((from - start) / MINUTE).toInt()
            require(!seen[index])
            points[index] = value(raw)
            seen[index] = true
        }
        return points
    }

    suspend fun heart(range: TimeRange): List<HeartValue?> = rollUp(HEART, range, null) { row ->
        row["heartRate"]?.jsonObject?.let { hr ->
            fun bpm(key: String) = hr.getValue("beatsPerMinute$key").number()
            HeartValue(bpm("Avg"), bpm("Min"), bpm("Max")).also { require(it.valid()) }
        }
    }

    suspend fun activity(metric: ActivityMetric, range: TimeRange) =
        rollUp(metric.key, range, ActivitySample.Missing) { it.activityValue(metric) }

    suspend fun sleep(range: TimeRange): List<SleepSession> {
        val sessions = mutableMapOf<String, SleepSession>()
        pages("dataPoints", 1000, { page ->
            request("dataTypes/sleep/dataPoints:reconcile") {
                parameter("pageSize", 25)
                parameter("dataSourceFamily", SOURCE_FAMILY)
                parameter("filter", "sleep.interval.end_time >= \"${range.from}\" AND sleep.interval.end_time < \"${range.to}\"")
                if (page != null) parameter("pageToken", page)
            }
        }) { point ->
            val name = point.string("dataPointName")
            require(name.matches(Regex("users/[^/]+/dataTypes/sleep/dataPoints/[^/]+")))
            val id = sha256(name)
            val session = normalizeSleep(id, upstreamJson.decodeFromJsonElement(point.getValue("sleep")))
            require(session.endTime >= range.from && session.endTime < range.to && id !in sessions)
            sessions[id] = session
        }
        return sessions.values.sortedWith(compareBy(SleepSession::endTime, SleepSession::id))
    }
}
