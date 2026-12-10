package healthcheck

import healthcheck.storage.ReadStore

// ルートを登録するだけで生成できる。DBや認証情報には触れない。
open class EmptyStore : ReadStore {
    override val emulator = true
    override fun state(metric: String) = SyncState()
    override fun sleep(range: TimeRange) = emptyList<SleepSession>()
    override fun activity(metric: ActivityMetric, range: TimeRange, resolution: String) =
        activityDisplay(range, List(range.minutes) { ActivitySample.Missing }, resolution)
    override fun heart(range: TimeRange, resolution: String): HeartDisplay {
        val parts = range.intervals(resolution)
        return heartDisplay(parts, parts.map { HeartTotals(0.0, 0, null, null, null) })
    }
}
