package healthcheck

data class ActivitySpec(val label: String, val unit: String)

val activitySpecs = linkedMapOf(
    ActivityMetric.STEPS.key to ActivitySpec("歩数", "歩"),
    ActivityMetric.DISTANCE.key to ActivitySpec("距離", "m"),
    ActivityMetric.CALORIES.key to ActivitySpec("総消費カロリー", "kcal"),
    ActivityMetric.ZONE.key to ActivitySpec("アクティブゾーン時間", "ポイント"),
)

val heartResolutionLabels = linkedMapOf("auto" to "自動", "1m" to "1分", "5m" to "5分", "1h" to "1時間", "1d" to "1日（JST）")
val sleepLabels = linkedMapOf(
    "awake" to "覚醒・離床", "restless" to "落ち着かない", "rem" to "レム睡眠",
    "light" to "浅い睡眠", "deep" to "深い睡眠", "asleep" to "睡眠（段階なし）", "unknown" to "段階未提供",
)

fun syncErrorMessage(code: SyncErrorCode): String = when (code) {
    SyncErrorCode.REAUTH_REQUIRED -> "本人のGoogle連携を更新する必要があります。"
    SyncErrorCode.ACCESS_DENIED -> "Google Health APIの利用権限を確認する必要があります。"
    SyncErrorCode.UPSTREAM_UNAVAILABLE -> "Google Health APIとの通信に失敗しました。"
    SyncErrorCode.INVALID_UPSTREAM_DATA -> "取得データの整合性を確認できませんでした。"
    SyncErrorCode.STORAGE_ERROR -> "データの保存に失敗しました。"
}
