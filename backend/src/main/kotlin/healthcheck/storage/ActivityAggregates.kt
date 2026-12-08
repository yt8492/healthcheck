package healthcheck.storage

import com.google.cloud.firestore.DocumentSnapshot
import com.google.cloud.firestore.Transaction
import healthcheck.*

private fun FirestoreStore.activityHours(metric: ActivityMetric, spans: List<Interval>): Map<Long, List<ActivitySample>> {
    val collection = activityCollection(metric)
    val refs = spans.flatMap { span ->
        (hourStart(span.start) until span.end step HOUR).map { collection.document(iso(it)) }
    }
    return batches(refs) { doc ->
        val hour = millis(doc.id)
        hour to doc.activityValues(metric, hour)
    }.toMap()
}

private fun Interval.samples(hours: Map<Long, List<ActivitySample>>, cutoff: Long) = List(minutes) { i ->
    val time = start + i * MINUTE
    if (time < cutoff) ActivitySample.Missing else hours.getValue(hourStart(time))[(time % HOUR / MINUTE).toInt()]
}

internal fun FirestoreStore.activitySamples(metric: ActivityMetric, range: TimeRange): List<ActivitySample> {
    val span = Interval(range.start, range.end)
    return span.samples(activityHours(metric, listOf(span)), retentionStart(clock()))
}

private fun DocumentSnapshot.dailyBucket(metric: ActivityMetric): ActivityBucket {
    check(getLong("schemaVersion") == 1L && getString("metric") == metric.key)
    val bucket = decode<ActivityBucket>(data)
    check(bucket.from == id && bucket.to == iso(millis(id) + DAY) && bucket.totalMinutes == 1440)
    with(bucket) {
        check(availableMinutes in 0..1440 && omittedMinutes in 0..1440 && missingMinutes in 0..1440)
        check(availableMinutes + omittedMinutes + missingMinutes == totalMinutes)
        check(if (availableMinutes == 0) total == null else total?.let { it.isFinite() && it >= 0 } == true)
    }
    return bucket
}

internal fun FirestoreStore.dailyActivity(metric: ActivityMetric, range: TimeRange): List<ActivityBucket> {
    val parts = range.intervals("1d")
    val cutoff = retentionStart(clock())
    val collection = activityDays(metric)
    val refs = parts.filter { it.start >= cutoff && it.end - it.start == DAY }.map { collection.document(iso(it.start)) }
    val saved = batches(refs) { doc ->
        if (doc.exists()) millis(doc.id) to doc.dailyBucket(metric) else null
    }.filterNotNull().toMap()
    // 端数と未作成の日だけ、まとめて分値を読む。APIからは書き戻さない。
    val raw = activityHours(metric, parts.filterNot { it.start in saved })
    return parts.map { part -> saved[part.start] ?: activityBucket(part, part.samples(raw, cutoff)) }
}

// 置換する時間帯はトランザクション内の新しい値、同じ日の他の時間帯は保存済みの値を使う。
internal fun FirestoreStore.updateActivityDays(
    tx: Transaction, metric: ActivityMetric, days: List<Long>, updated: Map<Long, List<ActivitySample>>,
): Int {
    val cutoff = retentionStart(clock())
    val retained = days.filter { it >= cutoff }
    if (retained.isEmpty()) return 0
    val collection = activityDays(metric)
    val existing = tx.getAll(*retained.map { collection.document(iso(it)) }.toTypedArray()).get()
    val missing = retained.flatMap { day -> (day until day + DAY step HOUR).filterNot(updated::containsKey) }
    val hours = activityCollection(metric)
    val raw = if (missing.isEmpty()) emptyList() else tx.getAll(*missing.map { hours.document(iso(it)) }.toTypedArray()).get()
    val values = updated + raw.associate { doc ->
        val hour = millis(doc.id)
        hour to doc.activityValues(metric, hour)
    }
    var count = 0
    for (doc in existing) {
        val day = millis(doc.id)
        val points = (day until day + DAY step HOUR).flatMap(values::getValue)
        val bucket = activityBucket(Interval(day, day + DAY), points)
        if (doc.exists() && doc.dailyBucket(metric) == bucket) continue
        tx.set(doc.reference, fields(bucket) + mapOf(
            "schemaVersion" to 1, "metric" to metric.key, "updatedAt" to iso(clock()),
            "contentHash" to sha256(storageJson.encodeToString(bucket)),
        ))
        count++
    }
    return count
}

// 元の時間別データを同じトランザクションで読むため、同期と競合した場合は再試行される。
// 再集計は測定値・同期状態・同期ロックを変更しない。
internal fun FirestoreStore.rebuildActivityDays(metric: ActivityMetric, range: TimeRange): Int {
    val days = (dayStart(range.start) until range.end step DAY).toList()
    return days.chunked(7).sumOf { chunk ->
        transaction { updateActivityDays(this, metric, chunk, emptyMap()) }
    }
}
