package healthcheck.sync

import healthcheck.*
import healthcheck.storage.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

private const val USAGE = """connect [--client PATH] [--sleep] [--activity]
sync [--metric heart-rate|sleep|activity|steps|distance|total-calories|active-zone-minutes|all] [--from RFC3339 --to RFC3339]
aggregate-heart [--from RFC3339 --to RFC3339]
aggregate-activity [--from RFC3339 --to RFC3339]
prune"""

internal suspend fun syncMetrics(
    store: FirestoreStore, selected: List<String>, range: TimeRange, client: () -> GoogleHealth,
): Map<String, Boolean> {
    require(range.end - range.start in 1..7 * DAY)
    val results = linkedMapOf<String, Boolean>()
    for (metric in selected) {
        var ok = true
        try {
            store.withLease(metric) { lease ->
                val api = client()
                api.verifyIdentity()
                when (metric) {
                    HEART -> HeartSeries(store).replace(lease, range, api.heart(range))
                    SLEEP -> store.replaceSleep(lease, range, api.sleep(range))
                    else -> {
                        val kind = ActivityMetric.entries.single { it.key == metric }
                        ActivitySeries(store, kind).replace(lease, range, api.activity(kind, range))
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ok = false
        }
        // 上流の障害中でも保存期限は進む。他の指標の同期を止めない。
        try {
            store.prune(metric)
        } catch (_: Exception) {
            ok = false
        }
        results[metric] = ok
    }
    return results
}

internal fun runCli(args: List<String>): Boolean = try {
    runBlocking { execute(args) }
} catch (_: Exception) {
    // OAuth・SDKの例外本文には秘密が含まれることがある。
    System.err.println("処理に失敗しました。接続設定、権限、期間、引数を確認してください。\n$USAGE")
    false
}

private suspend fun execute(args: List<String>): Boolean {
    if ("--help" in args) {
        println(USAGE)
        return true
    }
    val command = args.first()
    val allowed = when (command) {
        "connect" -> setOf("--client", "--sleep", "--activity")
        "sync" -> setOf("--from", "--to", "--metric")
        "aggregate-heart", "aggregate-activity" -> setOf("--from", "--to")
        "prune" -> emptySet()
        else -> error(USAGE)
    }
    val options = mutableMapOf<String, String>()
    val iterator = args.drop(1).iterator()
    while (iterator.hasNext()) {
        val flag = iterator.next()
        val key = flag.substringBefore('=')
        require(key in allowed && key !in options)
        options[key] = when {
            key == "--sleep" || key == "--activity" -> "true".also { require(key == flag) }
            '=' in flag -> flag.substringAfter('=')
            else -> iterator.next()
        }
    }
    val now = nowMillis()
    val range = if ("--from" in options || "--to" in options) {
        validateRange(options["--from"], options["--to"], now)
    } else presetRange(if (command.startsWith("aggregate-")) RETENTION_DAYS else 2, now)
    val selected = when (val metric = options["--metric"] ?: "all") {
        "all" -> metrics
        "activity" -> ActivityMetric.entries.map { it.key }
        else -> listOf(metric.also { require(it in metrics) })
    }
    HttpClient(Java) {
        followRedirects = false
        install(HttpTimeout) { requestTimeoutMillis = 30_000 }
    }.use { http ->
        if (command == "connect") {
            connect(http, options["--client"], "--sleep" in options, "--activity" in options)
            return true
        }
        openDatabase().use { db ->
            val store = FirestoreStore(db)
            when (command) {
                "aggregate-activity" -> {
                    for (metric in ActivityMetric.entries) {
                        val count = store.rebuildActivityDays(metric, range)
                        println("${metric.key} の日別集計を${count}件更新しました。")
                    }
                    return true
                }
                "aggregate-heart" -> {
                    var count = 0
                    for (start in range.start until range.end step 7 * DAY) {
                        count += store.rebuildAggregates(TimeRange(iso(start), iso(minOf(start + 7 * DAY, range.end))))
                    }
                    println("表示用集計を${count}件更新しました。")
                    return true
                }
                "prune" -> {
                    var success = true
                    for (metric in selected) {
                        try {
                            println("$metric の期限削除 ${store.prune(metric)}件")
                        } catch (_: Exception) {
                            System.err.println("$metric の期限削除に失敗しました。")
                            success = false
                        }
                    }
                    return success
                }
                else -> {
                    val client by lazy { GoogleHealth(http, loadTokenProvider()) }
                    val results = syncMetrics(store, selected, range) { client }
                    results.forEach { (metric, ok) ->
                        println("$metric " + if (ok) "同期と期限削除が完了しました。" else "失敗しました。同期状態を確認してください。")
                    }
                    return results.values.all { it }
                }
            }
        }
    }
}
