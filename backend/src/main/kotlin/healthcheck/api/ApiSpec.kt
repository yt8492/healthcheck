package healthcheck.api

import healthcheck.*
import io.ktor.http.HttpStatusCode
import io.ktor.openapi.*
import kotlinx.serialization.builtins.serializer

internal fun text(value: String) = GenericElement.encodeToElement(String.serializer(), value)

private fun Operation.Builder.period() {
    parameters {
        query("from") {
            description = "開始時刻を含む。toと同時に分境界で指定。両方省略すると直近24時間。"
            schema = jsonSchema<String>().copy(format = "date-time")
        }
        query("to") {
            description = "終了時刻を含まない。完了した分まで、保存期間は直近90日。"
            schema = jsonSchema<String>().copy(format = "date-time")
        }
    }
}

private fun Operation.Builder.readResponses(result: JsonSchema, hasQuery: Boolean = true) {
    responses {
        HttpStatusCode.OK {
            description = "取得成功。欠損や不明な値はnull。"
            schema = result
        }
        if (hasQuery) {
            HttpStatusCode.BadRequest {
                description = "期間・指標・粒度・件数上限・カーソルの指定が不正"
                schema = jsonSchema<ErrorResponse>()
            }
        }
        HttpStatusCode.ServiceUnavailable {
            description = "保存データの読み取りに失敗"
            schema = jsonSchema<ErrorResponse>()
        }
    }
}

internal fun Operation.Builder.healthSpec() {
    operationId = "getHealth"
    summary = "DBや同期状態に依存しないプロセスの稼働確認"
    responses {
        HttpStatusCode.OK {
            description = "起動済み"
            schema = jsonSchema<HealthResponse>()
        }
    }
}

internal fun Operation.Builder.statusSpec() {
    operationId = "getStatus"
    summary = "指標ごとの同期状態、最終成功時刻と最新測定時刻"
    readResponses(jsonSchema<StatusResponse>(), hasQuery = false)
}

internal fun Operation.Builder.timeseriesSpec() {
    operationId = "getTimeseries"
    summary = "心拍または活動の時系列と集計"
    description = "心拍は有効な分平均の算術平均。活動は既知値だけの合計で、0・値省略・欠損を区別する。" +
        "最大4096区間。日境界はJST。autoは心拍で24時間・7日・30日、活動で2日・14日を境に粒度を切り替える。"
    period()
    parameters {
        query("metric") {
            schema = jsonSchema<String>().copy(enum = (listOf(HEART) + ActivityMetric.entries.map { it.key }).map(::text),
                default = text(HEART))
        }
        query("resolution") {
            description = "5mは心拍のみ"
            schema = jsonSchema<String>().copy(enum = listOf("auto", "1m", "5m", "1h", "1d").map(::text), default = text("auto"))
        }
    }
    readResponses(JsonSchema(oneOf = listOf(
        ReferenceOr.Value(jsonSchema<HeartResponse>()),
        ReferenceOr.Value(jsonSchema<ActivityResponse>()),
    )))
}

internal fun Operation.Builder.sleepSpec() {
    operationId = "getSleep"
    summary = "期間と重なる睡眠を終了時刻・ID順で取得"
    description = "終了から90日以内のセッション全体を最大${PAGE_SIZE}件返す。nextCursorがnullになるまで同じ期間で取得する。"
    period()
    parameters {
        query("cursor") {
            description = "前の応答のnextCursor"
            schema = jsonSchema<String>().copy(maxLength = 1024)
        }
    }
    readResponses(jsonSchema<SleepResponse>())
}

internal fun Operation.Builder.summarySpec() {
    operationId = "getSummary"
    summary = "心拍、睡眠、活動4指標の集計と同期状態"
    description = "睡眠は指定期間と重なる時間を、元セッションのJST起床日に集計する。"
    period()
    readResponses(jsonSchema<SummaryResponse>())
}
