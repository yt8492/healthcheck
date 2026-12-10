package healthcheck.storage

import com.google.cloud.firestore.*
import healthcheck.*
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.nullable

// 心拍と活動はどちらも1時間60件。欠損の表現と表示集計の更新だけを分ける。
internal abstract class HourlySeries<T>(
    protected val store: FirestoreStore,
    val metric: String,
    val collection: CollectionReference,
    private val missing: T,
) {
    abstract fun ref(hour: Long): DocumentReference
    abstract fun read(doc: DocumentSnapshot, hour: Long): List<T>
    abstract fun numeric(sample: T): Boolean
    abstract fun encode(values: List<T>): String
    open fun updateDisplay(tx: Transaction, hours: Map<Long, List<T>>) {}

    private fun latest(hour: Long, values: List<T>): String? =
        values.indexOfLast(::numeric).takeIf { it >= 0 }?.let { iso(hour + it * MINUTE) }

    private fun write(tx: Transaction, hour: Long, values: List<T>) {
        if (values.all { it == missing }) {
            tx.delete(ref(hour))
            return
        }
        val encoded = encode(values)
        val data = mutableMapOf<String, Any?>(
            "schemaVersion" to 1, "metric" to metric, "sourceFamily" to SOURCE_FAMILY,
            "hourStart" to iso(hour), "points" to storageJson.parseToJsonElement(encoded).toField(),
            "contentHash" to sha256(encoded), "updatedAt" to iso(store.clock()),
        )
        if (metric != HEART) data["latestValueTime"] = latest(hour, values)
        tx.set(ref(hour), data)
    }

    fun replace(lease: Lease, range: TimeRange, points: List<T>): Int {
        require(lease.metric == metric && range.end - range.start in 1..7 * DAY)
        require(points.size == range.minutes && range.start % MINUTE == 0L && range.end % MINUTE == 0L)
        val hours = range.hours()
        val start = range.start
        return store.transaction {
            store.checkLease(this, lease)
            val previous = get(store.stateRef(metric)).get().readState()
            val docs = getAll(*hours.map(::ref).toTypedArray()).get()
            val existing = hours.zip(docs) { hour, doc -> hour to read(doc, hour) }.toMap()
            val updated = existing.mapValues { (hour, values) ->
                values.mapIndexed { i, old ->
                    val index = ((hour - start) / MINUTE).toInt() + i
                    if (index in points.indices) points[index] else old
                }
            }
            // 最新測定が削除されたら、置換範囲より前の測定へ戻す。省略と欠損は最新測定に含めない。
            val prior = previous.dataThrough
            val older = if (prior == null || prior >= range.from && prior < range.to) {
                val field = if (metric == HEART) "hourStart" else "latestValueTime"
                val doc = get(collection.whereLessThan(field, iso(hours.first()))
                    .orderBy(field, Query.Direction.DESCENDING).limit(1)).get().documents.firstOrNull()
                doc?.let {
                    val hour = millis(checkNotNull(it.getString("hourStart")))
                    latest(hour, read(it, hour))
                }
            } else prior
            val cutoff = iso(retentionStart(store.clock()))
            val through = (updated.mapNotNull { (hour, values) -> latest(hour, values) } + listOfNotNull(older))
                .filter { it >= cutoff }.maxOrNull()

            updateDisplay(this, updated)
            val changed = updated.filter { (hour, values) -> existing.getValue(hour) != values }
            changed.forEach { (hour, values) -> write(this, hour, values) }
            store.success(this, metric, previous, range, through)
            changed.size
        }
    }

    fun pruneBoundary(tx: Transaction, cutoff: Long): Int {
        val hour = hourStart(cutoff)
        val doc = tx.get(ref(hour)).get()
        val before = read(doc, hour)
        val after = before.mapIndexed { i, value -> if (hour + i * MINUTE < cutoff) missing else value }
        updateDisplay(tx, mapOf(hour to after))
        if (before != after) write(tx, hour, after)
        return if (before != after && after.all { it == missing }) 1 else 0
    }
}

internal class HeartSeries(store: FirestoreStore) :
    HourlySeries<HeartValue?>(store, HEART, store.db.collection("seriesHourly"), null) {
    override fun ref(hour: Long) = store.heartRef(hour)
    override fun read(doc: DocumentSnapshot, hour: Long) = doc.heartValues(hour)
    override fun numeric(sample: HeartValue?) = sample != null
    override fun encode(values: List<HeartValue?>): String {
        require(values.filterNotNull().all { it.valid() })
        return storageJson.encodeToString(ListSerializer(HeartValue.serializer().nullable), values)
    }
    override fun updateDisplay(tx: Transaction, hours: Map<Long, List<HeartValue?>>) {
        store.updateAggregates(tx, hours)
    }
}

internal class ActivitySeries(store: FirestoreStore, private val kind: ActivityMetric) :
    HourlySeries<ActivitySample>(store, kind.key, store.activityCollection(kind), ActivitySample.Missing) {
    override fun ref(hour: Long) = collection.document(iso(hour))
    override fun read(doc: DocumentSnapshot, hour: Long) = doc.activityValues(kind, hour)
    override fun numeric(sample: ActivitySample) = sample.value != null
    override fun encode(values: List<ActivitySample>) = storageJson.encodeToString(values)
    override fun updateDisplay(tx: Transaction, hours: Map<Long, List<ActivitySample>>) {
        store.updateActivityDays(tx, kind, hours.keys.map(::dayStart).distinct(), hours)
    }
}
