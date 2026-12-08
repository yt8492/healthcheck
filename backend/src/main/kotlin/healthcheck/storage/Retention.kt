package healthcheck.storage

import com.google.cloud.firestore.Query
import healthcheck.*

private fun FirestoreStore.deleteBatches(lease: Lease, query: Query): Int {
    var removed = 0
    do {
        val count = transaction {
            checkLease(this, lease)
            val docs = get(query.limit(200)).get().documents
            docs.forEach { delete(it.reference) }
            docs.size
        }
        removed += count
    } while (count == 200)
    return removed
}

internal fun FirestoreStore.prune(metric: String): Int = withLease(metric) { lease ->
    val now = clock()
    val cutoff = retentionStart(now)
    val hour = iso(hourStart(cutoff))
    val series = when (metric) {
        SLEEP -> null
        HEART -> HeartSeries(this)
        else -> ActivitySeries(this, ActivityMetric.entries.single { it.key == metric })
    }
    if (metric == HEART) {
        deleteBatches(lease, db.collection("heartDisplayHourly").whereLessThan("start", hour))
        deleteBatches(lease, db.collection("heartDisplayDaily").whereLessThan("start", iso(dayStart(cutoff))))
    } else if (metric != SLEEP) {
        // 保存期限が日の途中なら、その日は分値からだけ表示する。
        val kind = ActivityMetric.entries.single { it.key == metric }
        deleteBatches(lease, activityDays(kind).whereLessThan("from", iso(cutoff)))
    }
    val sleepCutoff = iso(now - RETENTION_DAYS * DAY)
    val expired = series?.collection?.whereLessThan("hourStart", hour)
        ?: db.collection("sleepSessions").whereLessThanOrEqualTo("endTime", sleepCutoff)
    val removed = deleteBatches(lease, expired)
    transaction {
        checkLease(this, lease)
        val state = get(stateRef(metric)).get().readState()
        val boundary = series?.pruneBoundary(this, cutoff) ?: 0
        val through = state.dataThrough?.takeIf { if (metric == SLEEP) it > sleepCutoff else millis(it) >= cutoff }
        val ranges = state.completedRanges?.let { mergeRanges(it, now) }
        set(stateRef(metric), state.copy(dataThrough = through, completedRanges = ranges).document())
        delete(leaseRef(metric))
        removed + boundary
    }
}
