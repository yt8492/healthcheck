@file:OptIn(io.ktor.utils.io.ExperimentalKtorApi::class)

package healthcheck.api

import healthcheck.*
import healthcheck.storage.ReadStore
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.routing.openapi.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.Base64

internal class InvalidQuery(message: String) : IllegalArgumentException(message)

private inline fun <T> validated(block: () -> T): T = try {
    block()
} catch (ex: IllegalArgumentException) {
    throw InvalidQuery(ex.message ?: "クエリが不正です。")
}

private fun Parameters.single(name: String): String? {
    val values = getAll(name) ?: return null
    return values.singleOrNull() ?: throw InvalidQuery("${name}は1つだけ指定してください。")
}

private fun Parameters.range(now: Long, timeseries: Boolean = false): TimeRange {
    if (!timeseries && (single("metric") ?: HEART) != HEART) throw InvalidQuery("metricが不正です。")
    val from = single("from")
    val to = single("to")
    return if (from == null && to == null) presetRange(1, now) else validated { validateRange(from, to, now) }
}

@Serializable
private data class Cursor(val from: String, val to: String, val endTime: String, val id: String) {
    fun encode(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(Json.encodeToString(this).toByteArray())

    companion object {
        fun decode(raw: String, range: TimeRange): Cursor = try {
            require(raw.length in 1..1024 && raw.matches(Regex("[A-Za-z0-9_-]+")))
            Json.decodeFromString<Cursor>(Base64.getUrlDecoder().decode(raw).decodeToString()).also {
                require(it.from == range.from && it.to == range.to && it.id.matches(Regex("[a-f0-9]{64}")))
                require(iso(millis(it.endTime)) == it.endTime)
            }
        } catch (_: IllegalArgumentException) {
            throw InvalidQuery("cursorが不正か、表示期間と一致していません。")
        }
    }
}

private fun ReadStore.sleepIn(range: TimeRange, now: Long) = sleep(range).filter {
    millis(it.endTime) > now - RETENTION_DAYS * DAY && it.startTime < range.to && it.endTime > range.from
}

private fun ReadStore.activityReport(
    metric: ActivityMetric, range: TimeRange, now: Long, values: List<ActivitySample>,
): ActivityReport {
    val state = state(metric.key)
    return ActivityReport(metric, metric.unit, ACTIVITY_AGGREGATION, activitySummary(range, values),
        state.status(metric.key, now, emulator), state.coverage(range, now))
}

private fun ReadStore.summary(range: TimeRange, now: Long): SummaryResponse {
    val heart = HeartReport("bpm", HEART_AGGREGATION, heart(range, "1d").summary, state(HEART).status(HEART, now, emulator))
    val sleep = summarizeSleep(sleepIn(range, now), range)
    val state = state(SLEEP)
    val report = SleepReport("minutes", sleep.sessionCount, sleep.totals,
        sleep.days.map { DailySleepReport(it.date, it.sessions.size, it.totals) },
        state.status(SLEEP, now, emulator), state.coverage(range, now, sleep = true))
    val activities = ActivityMetric.entries.associate { metric ->
        metric.key to activityReport(metric, range, now, activity(metric, range))
    }
    return SummaryResponse(range.from, range.to, heart, report, activities)
}

private suspend inline fun <reified T : Any> ApplicationCall.success(
    range: TimeRange? = null, clock: () -> Long, crossinline read: () -> T,
) {
    val result = withContext(Dispatchers.IO) { read() }
    val ttl = range?.let { ((it.start + RETENTION_DAYS * DAY - clock()) / 1000).coerceIn(0, 30) } ?: 30
    response.header(HttpHeaders.CacheControl, "public, max-age=$ttl")
    respond(result)
}

internal fun Route.healthRoutes(store: ReadStore, clock: () -> Long) {
    get("/healthz") { call.respond(HealthResponse(true)) }.hide()
    route("/api/v1") {
        get("/health") {
            call.success(clock = clock) { HealthResponse(true) }
        }.describe { healthSpec() }
        get("/status") {
            call.success(clock = clock) {
                StatusResponse(metrics.associateWith { store.state(it).status(it, clock(), store.emulator) })
            }
        }.describe { statusSpec() }
        get("/timeseries") {
            val params = call.request.queryParameters
            val range = params.range(clock(), timeseries = true)
            val metric = params.single("metric") ?: HEART
            val requested = params.single("resolution") ?: "auto"
            if (metric == HEART) {
                val resolution = validated { resolvedHeartResolution(requested, range) }
                call.success(range, clock) {
                    val data = store.heart(range, resolution)
                    HeartResponse(HeartMetric.HEART_RATE, "bpm", HEART_AGGREGATION, range.from, range.to, resolution,
                        data.points, data.summary, store.state(HEART).status(HEART, clock(), store.emulator))
                }
            } else {
                val activity = ActivityMetric.entries.find { it.key == metric } ?: throw InvalidQuery("metricが不正です。")
                val resolution = validated { resolvedActivityResolution(requested, range) }
                call.success(range, clock) {
                    val values = store.activity(activity, range)
                    val report = store.activityReport(activity, range, clock(), values)
                    ActivityResponse(range.from, range.to, activity, activity.unit, ACTIVITY_AGGREGATION, resolution,
                        activityBuckets(range, values, resolution), report.summary, report.status, report.coverage)
                }
            }
        }.describe { timeseriesSpec() }
        get("/sleep") {
            val params = call.request.queryParameters
            val range = params.range(clock())
            val cursor = params.single("cursor")?.let { Cursor.decode(it, range) }
            call.success(range, clock) {
                val data = store.sleepIn(range, clock()).filter {
                    cursor == null || it.endTime > cursor.endTime || (it.endTime == cursor.endTime && it.id > cursor.id)
                }
                val page = data.take(PAGE_SIZE)
                val next = if (data.size > PAGE_SIZE) {
                    Cursor(range.from, range.to, page.last().endTime, page.last().id).encode()
                } else null
                val state = store.state(SLEEP)
                SleepResponse(range.from, range.to, SLEEP, "minutes", page, next,
                    state.status(SLEEP, clock(), store.emulator), state.coverage(range, clock(), sleep = true))
            }
        }.describe { sleepSpec() }
        get("/summary") {
            val range = call.request.queryParameters.range(clock())
            call.success(range, clock) { store.summary(range, clock()) }
        }.describe { summarySpec() }
    }
}

internal const val PAGE_SIZE = 50
