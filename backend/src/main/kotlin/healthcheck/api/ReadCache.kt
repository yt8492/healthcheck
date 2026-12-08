package healthcheck.api

import healthcheck.*
import healthcheck.storage.ReadStore
import java.util.concurrent.FutureTask

// Firestoreの同期呼び出しはIOディスパッチャーで実行する。同じキーの待ち合わせ中も別のキーは読める。
internal class ReadCache<K, V>(private val capacity: Int, private val clock: () -> Long) {
    private class Entry<V>(val expires: Long, val task: FutureTask<V>)
    private val entries = linkedMapOf<K, Entry<V>>()

    fun get(key: K, read: () -> V): V {
        val entry = synchronized(entries) {
            val now = clock()
            entries.values.removeIf { it.expires <= now }
            entries.getOrPut(key) {
                if (entries.size >= capacity) entries.remove(entries.keys.first())
                Entry(now + 30_000, FutureTask(read))
            }
        }
        entry.task.run()
        try {
            return entry.task.get()
        } catch (e: Exception) {
            synchronized(entries) { entries.remove(key, entry) }
            throw e
        }
    }
}

internal class CachedStore(private val source: ReadStore, clock: () -> Long) : ReadStore {
    override val emulator get() = source.emulator
    private val states = ReadCache<String, SyncState>(metrics.size, clock)
    private val sleep = ReadCache<TimeRange, List<SleepSession>>(16, clock)
    private val heart = listOf("1m", "5m", "1h", "1d").associateWith { ReadCache<TimeRange, HeartDisplay>(16, clock) }
    private val activity = ActivityMetric.entries.associateWith { ReadCache<Pair<TimeRange, String>, ActivityDisplay>(2, clock) }

    override fun state(metric: String) = states.get(metric) { source.state(metric) }
    override fun sleep(range: TimeRange) = sleep.get(range) { source.sleep(range) }
    override fun heart(range: TimeRange, resolution: String) =
        heart.getValue(resolution).get(range) { source.heart(range, resolution) }
    override fun activity(metric: ActivityMetric, range: TimeRange, resolution: String) =
        activity.getValue(metric).get(range to resolution) { source.activity(metric, range, resolution) }
}
