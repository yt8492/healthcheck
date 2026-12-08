@file:OptIn(io.ktor.utils.io.ExperimentalKtorApi::class)

package healthcheck

import healthcheck.api.PAGE_SIZE
import healthcheck.api.healthRoutes
import healthcheck.api.text
import healthcheck.storage.ReadStore
import io.ktor.openapi.*
import io.ktor.server.routing.*
import io.ktor.server.routing.openapi.*
import io.ktor.server.testing.*
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.Json
import java.io.File

// ルートを登録するだけで生成できる。DBや認証情報には触れない。
internal open class EmptyStore : ReadStore {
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

internal fun generateSpec(): OpenApiDoc {
    lateinit var doc: OpenApiDoc
    testApplication {
        application {
            routing { healthRoutes(EmptyStore(), ::nowMillis) }
            doc = OpenApiDoc(openapi = "3.1.0", info = OpenApiInfo("Healthcheck API", "0.5.0",
                "日時はタイムゾーン付きRFC 3339。活動と心拍は直近90日、睡眠は終了時刻から90日。")) + routingRoot.descendants()
        }
        startApplication()
    }
    val components = checkNotNull(doc.components)
    val descriptors = mutableMapOf<String, SerialDescriptor>()
    fun visit(d: SerialDescriptor) {
        if (d.kind == StructureKind.CLASS) {
            val name = d.serialName.removeSuffix("?").substringAfterLast(".")
            if (descriptors.putIfAbsent(name, d) != null) return
        }
        for (i in 0 until d.elementsCount) visit(d.getElementDescriptor(i))
    }
    listOf(HealthResponse.serializer(), HeartResponse.serializer(), ActivityResponse.serializer(), SleepResponse.serializer(),
        StatusResponse.serializer(), SummaryResponse.serializer(), ErrorResponse.serializer()).forEach { visit(it.descriptor) }

    // Ktor 3.6はnullableな項目を一律に省略可能と推論する。必須キーはSerializerの定義に合わせる。
    val schemas = components.schemas.orEmpty().mapValues { (name, schema) ->
        val d = descriptors[name] ?: return@mapValues schema
        val required = (0 until d.elementsCount).filterNot(d::isElementOptional).map(d::getElementName)
        val properties = schema.properties?.mapValues { (key, ref) ->
            ref.mapValue {
                when (key) {
                    "from", "to", "time", "startTime", "endTime", "at", "lastSuccessAt", "lastAttemptAt", "dataThrough" ->
                        it.copy(format = "date-time")
                    "date", "wakeDate" -> it.copy(format = "date")
                    "points" -> it.copy(maxItems = MAX_POINTS)
                    "sessions" -> it.copy(maxItems = PAGE_SIZE)
                    "id" -> it.copy(pattern = "^[a-f0-9]{64}$")
                    "environment" -> it.copy(enum = listOf("emulator", "production").map(::text))
                    "state" -> it.copy(enum = listOf("ok", "not-synced", "delayed", "error").map(::text))
                    "coverage" -> it.copy(enum = listOf("fetched", "partial", "not-fetched").map(::text))
                    "resolution" -> it.copy(enum = (if (name == "HeartResponse") listOf("1m", "5m", "1h", "1d")
                        else listOf("1m", "1h", "1d")).map(::text))
                    "metric" -> when (name) {
                        "PublicStatus" -> it.copy(enum = metrics.map(::text))
                        "SleepResponse" -> it.copy(enum = listOf(text(SLEEP)))
                        else -> it
                    }
                    "type" -> when (name) {
                        "SleepStage" -> it.copy(enum = sleepStages.map(::text))
                        "SleepSession" -> it.copy(enum = listOf("stages", "classic", "unknown").map(::text))
                        else -> it
                    }
                    // lastRangeはnullになり得るが、completedRangesの各要素は常にオブジェクト。
                    "completedRanges" -> it.copy(items = ReferenceOr.Value(JsonSchema(type = JsonType.OBJECT,
                        allOf = listOf(checkNotNull(it.items)))))
                    else -> it
                }
            }
        }
        schema.copy(required = required.ifEmpty { null }, properties = properties)
    }
    return doc.copy(components = components.copy(schemas = schemas))
}

private val prettyJson = Json { prettyPrint = true }

fun main(args: Array<String>) {
    val file = File(args[1])
    val formatted = prettyJson.encodeToString(generateSpec()) + "\n"
    when (args[0]) {
        "generate" -> file.writeText(formatted)
        "check" -> check(file.isFile && file.readText() == formatted) {
            "OpenAPI定義を更新してください。./gradlew :backend:generateOpenApi"
        }
        else -> error("Unknown command")
    }
}
