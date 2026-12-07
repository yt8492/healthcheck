package healthcheck.storage

import com.google.cloud.firestore.DocumentReference
import com.google.cloud.firestore.DocumentSnapshot
import com.google.cloud.firestore.Firestore
import com.google.cloud.firestore.FirestoreOptions
import healthcheck.*
import kotlinx.serialization.json.*
import java.security.MessageDigest

internal interface ReadStore {
    val emulator: Boolean
    fun state(metric: String): SyncState
    fun heart(range: TimeRange, resolution: String): HeartDisplay
    fun sleep(range: TimeRange): List<SleepSession>
    fun activity(metric: ActivityMetric, range: TimeRange): List<ActivitySample>
}

internal fun openDatabase(
    project: String = requireNotNull(System.getenv("GOOGLE_CLOUD_PROJECT")) { "GOOGLE_CLOUD_PROJECTを設定してください。" },
    emulator: String? = System.getenv("FIRESTORE_EMULATOR_HOST"),
): Firestore {
    require(project.isNotBlank())
    val options = FirestoreOptions.newBuilder().setProjectId(project)
    if (emulator != null) {
        require(project.startsWith("demo-") && emulator.isNotBlank()) { "Emulatorには検証用のdemo-プロジェクトを指定してください。" }
        options.setEmulatorHost(emulator)
    }
    return options.build().service
}

internal fun sha256(value: String): String =
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).toHexString()

// Firestoreの数値はLong/Double。時刻は既存のドキュメントIDと同じUTCミリ秒文字列で保持する。
internal val storageJson = Json { ignoreUnknownKeys = true }

private fun asJson(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is String -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is Map<*, *> -> JsonObject(value.entries.associate { (key, child) -> key as String to asJson(child) })
    is List<*> -> JsonArray(value.map(::asJson))
    else -> error("保存形式が不正です。")
}

internal inline fun <reified T> decode(value: Any?): T =
    storageJson.decodeFromJsonElement(asJson(value))

internal fun JsonElement.toField(): Any? = when (this) {
    JsonNull -> null
    is JsonObject -> mapValues { it.value.toField() }
    is JsonArray -> map { it.toField() }
    is JsonPrimitive -> if (isString) content else booleanOrNull ?: longOrNull ?: double
}

internal inline fun <reified T> fields(value: T): Map<String, Any?> =
    storageJson.encodeToJsonElement(value).jsonObject.mapValues { it.value.toField() }

internal fun DocumentSnapshot.readState(): SyncState =
    if (exists()) decode<SyncState>(data) else SyncState()

internal fun DocumentSnapshot.checkHour(metric: String, start: Long) {
    check(getLong("schemaVersion") == 1L && getString("metric") == metric &&
        getString("sourceFamily") == SOURCE_FAMILY && getString("hourStart") == iso(start))
}

internal fun DocumentSnapshot.heartValues(start: Long): List<HeartValue?> {
    if (!exists()) return List(60) { null }
    checkHour(HEART, start)
    return decode<List<HeartValue?>>(get("points")).also { points ->
        check(points.size == 60 && points.filterNotNull().all { it.valid() })
    }
}

internal fun HeartValue.valid() = min > 0 && min <= avg && avg <= max && max.isFinite()

internal fun DocumentSnapshot.activityValues(metric: ActivityMetric, start: Long): List<ActivitySample> {
    if (!exists()) return List(60) { ActivitySample.Missing }
    checkHour(metric.key, start)
    val points = get("points") as List<*>
    check(points.size == 60)
    return points.map {
        val p = it as Map<*, *>
        check(p.containsKey("value"))
        when (p["presence"]) {
            "missing" -> ActivitySample.Missing.also { check(p["value"] == null) }
            "omitted" -> ActivitySample.Omitted.also { check(p["value"] == null) }
            "value" -> ActivitySample.known((p["value"] as Number).toDouble())
            else -> error("活動の保存形式が不正です。")
        }
    }
}

internal fun SleepSession.checked(): SleepSession {
    require(id.matches(Regex("[a-f0-9]{64}")) && wakeDate == jstDate(endTime) && type in listOf("stages", "classic", "unknown"))
    var last = startTime
    for (stage in stages) {
        require(stage.type in sleepStages && stage.startTime == last && millis(stage.endTime) > millis(last))
        last = stage.endTime
    }
    require(stages.isNotEmpty() && last == endTime)
    val totals = sleepTotals(stages, TimeRange(startTime, endTime))
    return copy(durationMinutes = totals.durationMinutes, asleepMinutes = totals.asleepMinutes, stageMinutes = totals.stageMinutes)
}

internal fun DocumentSnapshot.session(): SleepSession {
    check(getLong("schemaVersion") == 1L && getString("id") == id)
    return decode<SleepSession>(data).checked()
}

internal class FirestoreStore(
    val db: Firestore,
    val clock: () -> Long = ::nowMillis,
    override val emulator: Boolean = System.getenv("FIRESTORE_EMULATOR_HOST") != null,
) : ReadStore {
    fun stateRef(metric: String) = db.document("syncState/$metric")
    fun leaseRef(metric: String) = db.document("jobLease/$metric")
    fun heartRef(start: Long) = db.document("seriesHourly/heart-rate_${iso(start)}")
    fun activityCollection(metric: ActivityMetric) = db.collection("activityHourly/${metric.key}/hours")
    fun displayRef(start: Long, daily: Boolean) =
        db.collection(if (daily) "heartDisplayDaily" else "heartDisplayHourly").document(iso(start))

    // 90日分のスナップショットを一度に保持しない。
    private fun <T> batches(refs: List<DocumentReference>, read: (DocumentSnapshot) -> T): List<T> =
        refs.chunked(128).flatMap { batch -> db.getAll(*batch.toTypedArray()).get().map(read) }

    override fun state(metric: String) = stateRef(metric).get().get().readState()

    override fun sleep(range: TimeRange): List<SleepSession> {
        val now = clock()
        val cutoff = iso(now - RETENTION_DAYS * DAY)
        return db.collection("sleepSessions").whereGreaterThan("endTime", maxOf(cutoff, range.from))
            .orderBy("endTime").get().get().documents.map { it.session() }
            .filter { it.startTime < range.to && millis(it.endTime) <= now }
            .sortedWith(compareBy(SleepSession::endTime, SleepSession::id))
    }

    override fun activity(metric: ActivityMetric, range: TimeRange): List<ActivitySample> {
        val collection = activityCollection(metric)
        val start = range.start
        val cutoff = retentionStart(clock())
        val result = MutableList(range.minutes) { ActivitySample.Missing }
        batches(range.hours().map { collection.document(iso(it)) }) { doc ->
            val hour = millis(doc.id)
            doc.activityValues(metric, hour).forEachIndexed { i, point ->
                val time = hour + i * MINUTE
                val index = ((time - start) / MINUTE).toInt()
                if (index in result.indices && time >= cutoff) result[index] = point
            }
        }
        return result
    }

    override fun heart(range: TimeRange, resolution: String): HeartDisplay {
        val spans = range.intervals(resolution)
        val duration = bucketDuration(resolution)
        fun ref(span: Interval): DocumentReference? = when {
            duration == MINUTE || span.end - span.start != duration -> null
            duration == DAY -> displayRef(span.start, true)
            else -> displayRef(hourStart(span.start), false)
        }
        val refs = spans.map(::ref)
        val stored = batches(refs.filterNotNull().distinct()) { it }.associateBy { it.reference.path }
        val saved = spans.mapIndexed { i, span ->
            val doc = refs[i]?.let { stored.getValue(it.path) } ?: return@mapIndexed null
            if (!doc.exists()) return@mapIndexed null
            check(doc.getLong("schemaVersion") == 1L && doc.getString("start") == doc.id)
            val raw = if (resolution == "5m") {
                val five = doc.get("fiveMinutes") as List<*>
                check(five.size == 12)
                five[((span.start % HOUR) / (5 * MINUTE)).toInt()]
            } else doc.get("totals")
            decode<HeartTotals>(raw).also { totals ->
                check(totals.availableMinutes in 0..span.minutes && totals.sum >= 0 && totals.sum.isFinite())
                check(totals.availableMinutes == 0 || (totals.min != null && totals.max != null && totals.latest != null))
            }
        }
        // 両端の端数と未移行区間だけを分値から復元する。APIは集計を書き戻さない。
        val missing = spans.indices.filter { saved[it] == null }.flatMap { i ->
            (hourStart(spans[i].start) until spans[i].end step HOUR).toList()
        }.distinct()
        val raw = batches(missing.map(::heartRef)) { doc ->
            val hour = millis(doc.id.removePrefix("heart-rate_"))
            hour to doc.heartValues(hour)
        }.toMap()
        val totals = spans.mapIndexed { i, span ->
            saved[i] ?: heartTotals(span.start, List(span.minutes) { m ->
                val time = span.start + m * MINUTE
                raw.getValue(hourStart(time))[(time % HOUR / MINUTE).toInt()]
            })
        }
        return heartDisplay(spans, totals)
    }
}
