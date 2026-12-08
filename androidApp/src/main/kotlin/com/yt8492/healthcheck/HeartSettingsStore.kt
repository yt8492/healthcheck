package com.yt8492.healthcheck

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import healthcheck.HeartBucket
import healthcheck.TimeRange
import healthcheck.nowMillis
import kotlinx.coroutines.flow.map

internal val Context.heartPreferences by preferencesDataStore("heart_notifications")

internal class HeartSettingsStore(private val data: DataStore<Preferences>) {
    private val interval = intPreferencesKey("interval_minutes")
    private val threshold = intPreferencesKey("threshold_bpm")
    private val enabledAt = longPreferencesKey("enabled_at")
    private val lastLow = longPreferencesKey("last_low_at")
    private val recovered = longPreferencesKey("recovered_at")

    private fun settings(p: Preferences) = HeartSettings(p[interval] ?: MIN_INTERVAL, p[threshold], p[enabledAt])

    val settings = data.data.map(::settings)

    suspend fun save(enabled: Boolean, minutes: Int, bpm: Int?, now: Long = nowMillis()): HeartSettings {
        require(minutes >= MIN_INTERVAL && (bpm == null || bpm > 0) && (!enabled || bpm != null))
        val updated = data.edit { p ->
            val before = settings(p)
            p[interval] = minutes
            if (bpm != null) {
                p[threshold] = bpm
            } else {
                p.remove(threshold)
            }
            if (!enabled || !before.enabled || bpm != before.threshold) {
                p.remove(lastLow)
                p.remove(recovered)
                if (enabled) {
                    p[enabledAt] = now
                } else {
                    p.remove(enabledAt)
                }
            }
        }
        return settings(updated)
    }

    suspend fun process(
        requested: HeartSettings,
        range: TimeRange,
        points: List<HeartBucket>,
        post: (HeartAlert) -> Boolean,
    ) {
        // Serialize delivery with preference edits. An in-flight HTTP request
        // must not alert after a change of threshold or cancellation.
        data.edit { p ->
            if (!requested.enabled || requested != settings(p)) {
                return@edit
            }
            val previous = HeartProgress(p[lastLow], p[recovered])
            val check = checkHeart(points, range, requireNotNull(requested.threshold), previous)
            if (check.alert != null && !post(check.alert)) {
                return@edit
            }
            check.progress.lastLowAt?.let { p[lastLow] = it }
            val recovery = check.progress.recoveredAt
            if (recovery != null) {
                p[recovered] = recovery
            } else {
                p.remove(recovered)
            }
        }
    }
}
