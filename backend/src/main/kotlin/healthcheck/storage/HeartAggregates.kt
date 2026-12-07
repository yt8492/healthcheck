package healthcheck.storage

import com.google.cloud.firestore.Transaction
import healthcheck.*
import kotlinx.serialization.Serializable

@Serializable
private data class DisplayDocument(
    val schemaVersion: Int,
    val start: String,
    val totals: HeartTotals,
    val fiveMinutes: List<HeartTotals>? = null,
)

// 分値に変更がなくても未作成の表示集計を補う。呼び出し前に他の読み取りをすべて終える。
internal fun FirestoreStore.updateAggregates(tx: Transaction, changed: Map<Long, List<HeartValue?>>): Int {
    val days = changed.keys.map(::dayStart).distinct()
    val others = days.flatMap { (it until it + DAY step HOUR).toList() }.filterNot(changed::containsKey)
    val raw = if (others.isEmpty()) emptyList() else tx.getAll(*others.map(::heartRef).toTypedArray()).get()
    val values = changed + others.zip(raw) { start, doc -> start to doc.heartValues(start) }
    val cutoff = retentionStart(clock())
    val filtered = values.mapValues { (hour, data) ->
        if (hour >= cutoff) data else data.mapIndexed { i, v -> if (hour + i * MINUTE < cutoff) null else v }
    }
    val totals = filtered.mapValues { (hour, data) -> heartTotals(hour, data) }
    val updates = changed.keys.associate { hour ->
        val five = filtered.getValue(hour).chunked(5).mapIndexed { i, part -> heartTotals(hour + i * 5 * MINUTE, part) }
        displayRef(hour, false) to DisplayDocument(1, iso(hour), totals.getValue(hour), five)
    } + days.associate { day ->
        val daily = mergeHeart((day until day + DAY step HOUR).map(totals::getValue))
        displayRef(day, true) to DisplayDocument(1, iso(day), daily)
    }
    val existing = tx.getAll(*updates.keys.toTypedArray()).get()
    var count = 0
    for (doc in existing) {
        val value = updates.getValue(doc.reference)
        if (doc.exists() && decode<DisplayDocument>(doc.data) == value) continue
        tx.set(doc.reference, fields(value) + mapOf(
            "contentHash" to sha256(storageJson.encodeToString(value)), "updatedAt" to iso(clock()),
        ))
        count++
    }
    return count
}

internal fun FirestoreStore.rebuildAggregates(range: TimeRange): Int = withLease(HEART) { lease ->
    require(range.end - range.start in 1..7 * DAY)
    transaction {
        checkLease(this, lease)
        val hours = range.hours()
        val docs = getAll(*hours.map(::heartRef).toTypedArray()).get()
        val count = updateAggregates(this, hours.zip(docs) { h, d -> h to d.heartValues(h) }.toMap())
        delete(leaseRef(HEART))
        count
    }
}
