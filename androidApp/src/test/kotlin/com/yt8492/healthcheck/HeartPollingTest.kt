package com.yt8492.healthcheck

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import healthcheck.HEART
import healthcheck.HEART_AGGREGATION
import healthcheck.HeartMetric
import healthcheck.HeartResponse
import healthcheck.HeartSummary
import healthcheck.HealthRepository
import healthcheck.MINUTE
import healthcheck.PublicStatus
import healthcheck.ReadFailure
import healthcheck.SOURCE_FAMILY
import healthcheck.TimeRange
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class HeartPollingTest {
    @get:Rule val directory = TemporaryFolder()

    private fun TestScope.store() = HeartSettingsStore(
        PreferenceDataStoreFactory.create(scope = backgroundScope) { File(directory.root, "heart.preferences_pb") },
    )

    private class FakeApi : HealthRepository {
        val calls = mutableListOf<TimeRange>()
        var state = "ok"
        var points = listOf(reading(1, 55.0))
        var onRead: suspend () -> Unit = {}

        override suspend fun heart(range: TimeRange, resolution: String): HeartResponse {
            calls += range
            assertEquals("1m", resolution)
            onRead()
            if (state == "unavailable") {
                throw ReadFailure("offline")
            }
            return HeartResponse(
                HeartMetric.HEART_RATE, "bpm", HEART_AGGREGATION, range.from, range.to, resolution, points,
                HeartSummary(null, null, null, 0, 0, null),
                PublicStatus(state, "emulator", HEART, SOURCE_FAMILY, 90, null, null, null, null, null, null),
            )
        }
        override suspend fun sleep(range: TimeRange) = error("unexpected request")
        override suspend fun activity(range: TimeRange, metric: String) = error("unexpected request")
    }

    @Test
    fun disabledByDefaultAndCancellingWhileFetchingPreventsDelivery() = runTest {
        val store = store()
        val api = FakeApi()
        assertFalse(store.settings.first().enabled)
        pollHeart(store, api, start + 15 * MINUTE) { _, _ -> error("disabled") }
        assertTrue(api.calls.isEmpty())
        store.save(true, 15, 60, start)
        api.onRead = { store.save(false, 15, 60) }
        pollHeart(store, api, start + 15 * MINUTE) { _, _ -> error("cancelled") }
        assertEquals(HeartSettings(15, 60), store.settings.first())
    }

    @Test
    fun disablingAndReenablingIgnoresHistoryAndStartsANewEpisode() = runTest {
        val store = store()
        val api = FakeApi()
        store.save(true, 15, 60, start)
        pollHeart(store, api, start + 15 * MINUTE) { _, _ -> true }
        assertEquals(HeartSettings(15, 60), store.save(false, 15, 60))
        store.save(true, 15, 60, start + 20 * MINUTE + 1)
        api.points = listOf(reading(19, 40.0), reading(20, 41.0), reading(21, 50.0))
        val sent = mutableListOf<HeartAlert>()
        pollHeart(store, api, start + 35 * MINUTE) { alert, _ -> sent.add(alert) }
        assertEquals(listOf(HeartAlert(minute(21), 50.0, 1)), sent)
    }

    @Test
    fun missedDeliveryAndSyncFailuresDoNotConsumeTheAlert() = runTest {
        val store = store()
        val api = FakeApi()
        store.save(true, 17, 60, start)
        for (state in listOf("unavailable", "error", "delayed", "not-synced")) {
            api.state = state
            pollHeart(store, api, start + 17 * MINUTE) { _, _ -> error("invalid response") }
        }
        api.state = "ok"
        val sent = mutableListOf<HeartAlert>()
        repeat(3) { index ->
            pollHeart(store, api, start + 17 * MINUTE) { alert, bpm ->
                assertEquals(60, bpm)
                sent += alert
                index != 0
            }
        }
        assertEquals(listOf(HeartAlert(minute(1), 55.0, 1), HeartAlert(minute(1), 55.0, 1)), sent)
        assertEquals(TimeRange(minute(0), minute(17)), api.calls.last())
    }

    @Test
    fun changingIntervalKeepsProgressButChangingThresholdStartsFresh() = runTest {
        val store = store()
        val api = FakeApi()
        store.save(true, 15, 60, start)
        val sent = mutableListOf<HeartAlert>()
        suspend fun poll(at: Int) {
            pollHeart(store, api, start + at * MINUTE) { alert, _ -> sent.add(alert) }
        }
        poll(15)
        store.save(true, 19, 60, start + 16 * MINUTE)
        api.points = listOf(reading(1, 55.0), reading(18, 50.0))
        poll(35)
        assertEquals(1, sent.size)
        api.onRead = { store.save(true, 19, 58, start + 55 * MINUTE) }
        api.points = listOf(reading(40, 65.0), reading(50, 55.0))
        poll(55)
        assertEquals(1, sent.size)
        api.onRead = {}
        api.points = api.points + reading(60, 57.0)
        poll(74)
        assertEquals(minute(55), api.calls.last().from)
        assertEquals(listOf(minute(1), minute(60)), sent.map { it.time })
    }
}
