package healthcheck

import healthcheck.storage.*
import java.util.UUID
import kotlin.test.AfterTest

fun emulatorHost(): String {
    val host = System.getenv("FIRESTORE_EMULATOR_HOST") ?: "127.0.0.1:8080"
    require(host.matches(Regex("(127\\.0\\.0\\.1|localhost):[0-9]+"))) { "ローカルのFirestore Emulatorを指定してください。" }
    require(System.getenv("GOOGLE_CLOUD_PROJECT") in listOf(null, "demo-healthcheck")) { "demo-healthcheck専用です。" }
    return host
}

abstract class FirestoreFixture {
    protected var now = millis("2026-10-11T03:00:30Z")
    protected val range = TimeRange("2026-10-09T14:59:00.000Z", "2026-10-09T15:03:00.000Z")
    protected val value = HeartValue(70.0, 60.0, 90.0)
    protected val steps = ActivityMetric.STEPS
    private val project = "demo-test-" + UUID.randomUUID().toString().take(12)
    protected val db = openDatabase(project, emulatorHost())
    protected val store = FirestoreStore(db, { now }, true)

    @AfterTest fun close() = db.close()

    protected fun putHeart(part: TimeRange, values: List<HeartValue?>) =
        store.withLease(HEART) { HeartSeries(store).replace(it, part, values) }

    protected fun putActivity(part: TimeRange, values: List<ActivitySample>) =
        store.withLease(steps.key) { ActivitySeries(store, steps).replace(it, part, values) }

    protected fun putSleep(part: TimeRange, sessions: List<SleepSession>) =
        store.withLease(SLEEP) { store.replaceSleep(it, part, sessions) }

    protected fun activityDay() = dayStart(range.end)

    protected fun expectedDailyActivity(period: TimeRange, points: List<ActivitySample>) =
        activityDisplay(period, points, "1d")

    protected fun deleteStepsHour(hour: Long) {
        store.activityCollection(steps).document(iso(hour)).delete().get()
    }

    // 通常の読み取りでは期限切れの値が隠れるため、削除の検証には保存された分値を使う。
    protected fun storedSteps(period: TimeRange): List<ActivitySample> {
        val samples = period.hours().flatMap { hour ->
            store.activityCollection(steps).document(iso(hour)).get().get().activityValues(steps, hour)
        }
        val offset = ((period.start - hourStart(period.start)) / MINUTE).toInt()
        return samples.subList(offset, offset + period.minutes)
    }

    protected fun measurementTimestamps(sleepId: String): List<String> {
        val hour = hourStart(range.start)
        val refs = listOf(store.heartRef(hour), store.displayRef(hour, false), store.displayRef(dayStart(hour), true),
            store.activityCollection(steps).document(iso(hour)), store.activityDays(steps).document(iso(dayStart(hour))),
            db.document("sleepSessions/$sleepId"))
        return refs.map { checkNotNull(it.get().get().updateTime).toString() }
    }
}
