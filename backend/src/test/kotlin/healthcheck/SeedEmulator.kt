package healthcheck

import healthcheck.storage.*
import healthcheck.sync.*
import kotlin.math.round
import kotlin.math.sin

internal fun emulatorHost(): String {
    val host = System.getenv("FIRESTORE_EMULATOR_HOST") ?: "127.0.0.1:8080"
    require(host.matches(Regex("(127\\.0\\.0\\.1|localhost):[0-9]+"))) { "ローカルのFirestore Emulatorを指定してください。" }
    require(System.getenv("GOOGLE_CLOUD_PROJECT") in listOf(null, "demo-healthcheck")) { "demo-healthcheck専用です。" }
    return host
}

internal fun fixtureSleep(start: Long, duration: Long = 8 * HOUR, id: String = sha256(start.toString())): SleepSession {
    fun at(fraction: Double) = iso(start + (duration * fraction).toLong())
    val nap = duration < HOUR
    val stages = if (nap) listOf(Segment(at(0.0), at(1.0), "ASLEEP")) else
        listOf("LIGHT", "DEEP", "REM", "LIGHT").mapIndexed { i, type -> Segment(at(i / 4.0), at((i + 1) / 4.0), type) }
    return normalizeSleep(id, RawSleep(Segment(at(0.0), at(1.0)), if (nap) "CLASSIC" else "STAGES", stages,
        shortAwakenings = listOf(Segment(at(0.1), at(0.12), "AWAKE")), metadata = RawSleep.Metadata(nap)))
}

private fun fixtureHeart(range: TimeRange): List<HeartValue?> {
    val start = range.start
    return List(range.minutes) { i ->
        val minute = ((start / MINUTE + i + 9 * 60) % 1440).toInt()
        if (minute in 660..689) return@List null
        val base = if (minute < 420) 55.0 else 73.0
        val exercise = if (minute in 1051..1109) 45 + 18 * sin(i / 12.0) else 0.0
        val avg = round((base + exercise + 5 * sin(i / 31.0) + 3 * sin(i / 5.0)) * 10) / 10
        HeartValue(avg, avg - 3, avg + 5)
    }
}

fun main() {
    openDatabase("demo-healthcheck", emulatorHost()).use { db ->
        val store = FirestoreStore(db, emulator = true)
        val now = nowMillis()
        val end = floorMinute(now)
        for (start in retentionStart(now) until end step 7 * DAY) {
            val part = TimeRange(iso(start), iso(minOf(start + 7 * DAY, end)))
            store.withLease(HEART) { HeartSeries(store).replace(it, part, fixtureHeart(part)) }
            val sessions = (start / DAY * DAY - DAY until part.end step DAY).flatMap { day ->
                listOf(fixtureSleep(day + 13 * HOUR), fixtureSleep(day + 3 * HOUR, 45 * MINUTE))
            }.filter { it.endTime >= part.from && it.endTime < part.to }
            store.withLease(SLEEP) { store.replaceSleep(it, part, sessions) }
            for (metric in ActivityMetric.entries) {
                val scale = when (metric) {
                    ActivityMetric.DISTANCE -> 0.123
                    ActivityMetric.CALORIES -> 1.25
                    else -> 1.0
                }
                val values = List(part.minutes) { i ->
                    when {
                        i % 73 == 0 -> ActivitySample.Missing
                        i % 61 == 0 -> ActivitySample.Omitted
                        else -> ActivitySample.known((i % 7) * scale)
                    }
                }
                store.withLease(metric.key) { ActivitySeries(store, metric).replace(it, part, values) }
            }
        }
        println("ローカルEmulatorに架空の心拍・睡眠・活動4指標を90日分保存しました。")
    }
}
