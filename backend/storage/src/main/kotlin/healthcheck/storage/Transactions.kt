package healthcheck.storage

import com.google.cloud.firestore.*
import healthcheck.*
import java.util.UUID
import java.util.concurrent.ExecutionException

internal data class Lease(val metric: String, val owner: String)
internal class LeaseBusy : IllegalStateException("別の同期が実行中です。")
internal class LeaseExpired : IllegalStateException("同期ロックの有効期限が切れました。")
class SyncFailure(val code: SyncErrorCode) : Exception(code.name)

internal fun <T> FirestoreStore.transaction(block: Transaction.() -> T): T = try {
    db.runTransaction { tx -> tx.block() }.get()
} catch (e: ExecutionException) {
    throw e.cause ?: e
}

internal fun FirestoreStore.acquire(metric: String): Lease {
    require(metric in metrics)
    val lease = Lease(metric, UUID.randomUUID().toString())
    val ref = leaseRef(metric)
    return transaction {
        val lock = get(ref).get()
        val state = get(stateRef(metric)).get().readState()
        val now = clock()
        if (lock.exists() && (lock.getLong("expiresAt") ?: 0) > now) throw LeaseBusy()
        set(ref, mapOf("owner" to lease.owner, "expiresAt" to now + 10 * MINUTE))
        set(stateRef(metric), state.copy(lastAttemptAt = iso(now)).document())
        lease
    }
}

internal fun FirestoreStore.checkLease(tx: Transaction, lease: Lease) {
    val lock = tx.get(leaseRef(lease.metric)).get()
    if (!lock.exists() || lock.getString("owner") != lease.owner || (lock.getLong("expiresAt") ?: 0) <= clock()) {
        throw LeaseExpired()
    }
}

internal fun SyncState.document() = mapOf(
    "lastAttemptAt" to lastAttemptAt, "lastSuccessAt" to lastSuccessAt,
    "lastRange" to lastRange?.let { fields(it) }, "dataThrough" to dataThrough,
    "error" to error?.let { fields(it) },
) + (completedRanges?.let { mapOf("completedRanges" to it.map { r -> fields(r) }) } ?: emptyMap())

internal fun FirestoreStore.failure(lease: Lease, code: SyncErrorCode) {
    transaction {
        val ref = leaseRef(lease.metric)
        val lock = get(ref).get()
        if (!lock.exists() || lock.getString("owner") != lease.owner) return@transaction
        val state = get(stateRef(lease.metric)).get().readState()
        val at = iso(clock())
        set(stateRef(lease.metric), state.copy(lastAttemptAt = at, error = SyncError(code, at)).document())
        delete(ref)
    }
}

// ロックは上流の取得前に取り、全ページを取得できた場合だけデータ・同期状態と一緒に解放する。
internal inline fun <T> FirestoreStore.withLease(metric: String, block: (Lease) -> T): T {
    val lease = acquire(metric)
    try {
        return block(lease)
    } catch (e: Exception) {
        failure(lease, (e as? SyncFailure)?.code ?: SyncErrorCode.STORAGE_ERROR)
        throw e
    }
}

suspend fun FirestoreStore.syncHeart(range: TimeRange, fetch: suspend () -> List<HeartValue?>): Int =
    withLease(HEART) { HeartSeries(this).replace(it, range, fetch()) }

suspend fun FirestoreStore.syncSleep(range: TimeRange, fetch: suspend () -> List<SleepSession>): Int =
    withLease(SLEEP) { replaceSleep(it, range, fetch()) }

suspend fun FirestoreStore.syncActivity(metric: ActivityMetric, range: TimeRange, fetch: suspend () -> List<ActivitySample>): Int =
    withLease(metric.key) { ActivitySeries(this, metric).replace(it, range, fetch()) }

internal fun FirestoreStore.success(tx: Transaction, metric: String, previous: SyncState, range: TimeRange, through: String?) {
    val now = clock()
    val completed = if (metric == HEART) null else mergeRanges(previous.ranges + range, now)
    tx.set(stateRef(metric), SyncState(iso(now), iso(now), range, completed, through).document())
    tx.delete(leaseRef(metric))
}

internal fun FirestoreStore.replaceSleep(lease: Lease, range: TimeRange, input: List<SleepSession>): Int {
    require(lease.metric == SLEEP && range.end - range.start in 1..7 * DAY)
    val sessions = input.map { it.checked() }.associateBy { it.id }
    require(sessions.size == input.size)
    for (session in sessions.values) {
        require(session.endTime >= range.from && session.endTime < range.to)
        require(storageJson.encodeToString(session).toByteArray().size <= 900_000)
    }
    return transaction {
        checkLease(this, lease)
        val previous = get(stateRef(SLEEP)).get().readState()
        val collection = db.collection("sleepSessions")
        val existing = get(collection).get().documents.associate { it.id to it.session() }
        val deleted = existing.values.filter { it.endTime >= range.from && it.endTime < range.to && it.id !in sessions }
        val changed = sessions.values.filter { existing[it.id] != it }
        require(deleted.size + changed.size <= 400)
        val remaining = existing - deleted.map { it.id }.toSet() + sessions
        val cutoff = iso(clock() - RETENTION_DAYS * DAY)
        val latest = remaining.values.map { it.endTime }.filter { it > cutoff }.maxOrNull()
        deleted.forEach { delete(collection.document(it.id)) }
        changed.forEach { session ->
            set(collection.document(session.id), fields(session) + mapOf(
                "schemaVersion" to 1, "sourceFamily" to SOURCE_FAMILY, "updatedAt" to iso(clock()),
                "contentHash" to sha256(storageJson.encodeToString(session)),
            ))
        }
        success(this, SLEEP, previous, range, latest)
        deleted.size + changed.size
    }
}
