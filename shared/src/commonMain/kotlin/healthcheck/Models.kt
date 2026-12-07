package healthcheck

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

const val SOURCE_FAMILY = "users/me/dataSourceFamilies/google-wearables"
const val HEART = "heart-rate"
const val SLEEP = "sleep"
const val HEART_AGGREGATION = "mean-of-valid-minute-averages"
const val ACTIVITY_AGGREGATION = "sum-of-known-minute-values"

@Serializable
data class TimeRange(val from: String, val to: String)

@Serializable
enum class SyncErrorCode {
    @SerialName("reauth-required") REAUTH_REQUIRED,
    @SerialName("access-denied") ACCESS_DENIED,
    @SerialName("upstream-unavailable") UPSTREAM_UNAVAILABLE,
    @SerialName("invalid-upstream-data") INVALID_UPSTREAM_DATA,
    @SerialName("storage-error") STORAGE_ERROR,
}

@Serializable
data class SyncError(val code: SyncErrorCode, val at: String)

@Serializable
data class PublicStatus(
    val state: String,
    val environment: String,
    val metric: String,
    val sourceFamily: String,
    val retentionDays: Int,
    val lastRange: TimeRange?,
    val completedRanges: List<TimeRange>? = null,
    val lastSuccessAt: String?,
    val lastAttemptAt: String?,
    val dataThrough: String?,
    val error: SyncError?,
)

@Serializable
data class HeartValue(val avg: Double, val min: Double, val max: Double)

@Serializable
data class LatestHeart(val time: String, val avg: Double)

@Serializable
data class HeartBucket(
    val time: String,
    val to: String,
    val value: HeartValue?,
    val sum: Double,
    val availableMinutes: Int,
    val totalMinutes: Int,
)

@Serializable
data class HeartSummary(
    val avg: Double?,
    val min: Double?,
    val max: Double?,
    val availableMinutes: Int,
    val totalMinutes: Int,
    val latest: LatestHeart?,
)

@Serializable
enum class HeartMetric { @SerialName("heart-rate") HEART_RATE }

@Serializable
enum class ActivityMetric(val key: String, val unit: String) {
    @SerialName("steps") STEPS("steps", "steps"),
    @SerialName("distance") DISTANCE("distance", "m"),
    @SerialName("total-calories") CALORIES("total-calories", "kcal"),
    @SerialName("active-zone-minutes") ZONE("active-zone-minutes", "zone-minutes"),
}

@Serializable
data class HeartResponse(
    val metric: HeartMetric,
    val unit: String,
    val aggregation: String,
    val from: String,
    val to: String,
    val resolution: String,
    val points: List<HeartBucket>,
    val summary: HeartSummary,
    val status: PublicStatus,
)

@Serializable
data class SleepStage(val startTime: String, val endTime: String, val type: String)

@Serializable
data class SleepSession(
    val id: String,
    val startTime: String,
    val endTime: String,
    val wakeDate: String,
    val type: String,
    val nap: Boolean?,
    val stages: List<SleepStage>,
    val durationMinutes: Double,
    val asleepMinutes: Double?,
    val stageMinutes: Map<String, Double>,
)

@Serializable
data class SleepResponse(
    val from: String,
    val to: String,
    val metric: String,
    val unit: String,
    val sessions: List<SleepSession>,
    val nextCursor: String?,
    val status: PublicStatus,
    val coverage: String,
)

@Serializable
data class ActivityBucket(
    val from: String,
    val to: String,
    val total: Double?,
    val availableMinutes: Int,
    val omittedMinutes: Int,
    val missingMinutes: Int,
    val totalMinutes: Int,
)

@Serializable
data class ActivityDay(
    val from: String,
    val to: String,
    val omittedMinutes: Int,
    val missingMinutes: Int,
    val date: String,
    val total: Double?,
    val availableMinutes: Int,
    val totalMinutes: Int,
    val partialDay: Boolean,
)

@Serializable
data class ActivitySummary(
    val total: Double?,
    val availableMinutes: Int,
    val omittedMinutes: Int,
    val missingMinutes: Int,
    val totalMinutes: Int,
    val days: List<ActivityDay>,
)

@Serializable
data class ActivityResponse(
    val from: String,
    val to: String,
    val metric: ActivityMetric,
    val unit: String,
    val aggregation: String,
    val resolution: String,
    val points: List<ActivityBucket>,
    val summary: ActivitySummary,
    val status: PublicStatus,
    val coverage: String,
)

@Serializable
data class HealthResponse(val ok: Boolean)

@Serializable
data class StatusResponse(val metrics: Map<String, PublicStatus>)

@Serializable
data class HeartReport(val unit: String, val aggregation: String, val summary: HeartSummary, val status: PublicStatus)

@Serializable
data class ActivityReport(
    val metric: ActivityMetric,
    val unit: String,
    val aggregation: String,
    val summary: ActivitySummary,
    val status: PublicStatus,
    val coverage: String,
)

@Serializable
data class DailySleepReport(val date: String, val sessionCount: Int, val totals: SleepTotals)

@Serializable
data class SleepReport(
    val unit: String,
    val sessionCount: Int,
    val totals: SleepTotals,
    val days: List<DailySleepReport>,
    val status: PublicStatus,
    val coverage: String,
)

@Serializable
data class SummaryResponse(
    val from: String,
    val to: String,
    val heart: HeartReport,
    val sleep: SleepReport,
    val activity: Map<String, ActivityReport>,
)

@Serializable
data class ApiError(val code: String, val message: String)

@Serializable
data class ErrorResponse(val error: ApiError)
