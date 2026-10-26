/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.data.preferences

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.rideflux.domain.device.PlevCategory
import com.rideflux.domain.garage.vehicleProfile
import com.rideflux.domain.settings.AppSettings
import com.rideflux.domain.wheel.BegodeProtocolProfile
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * A single transient [IOException] from `DataStore.data` must not end the published flows:
 * the rider's saved vehicles/settings have to reappear once the disk is readable again.
 *
 * Each test drives one of the store read sites with a fake [DataStore] whose `data` flow
 * fails its first collection and then serves the already-persisted preferences. All delays
 * are virtual ([runTest]), so the test neither waits for the real backoff nor depends on
 * machine load.
 *
 * These tests are RED before the retry policy exists: the old `.catch` emits an empty
 * snapshot once and completes, so the eager `StateFlow`/`current()` keeps reporting the
 * initial value although the file contains a record.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DataStoreTransientReadFailureTest {

    private val address = "AA:BB:CC:DD:EE:FF"

    private val vehicleRecord = listOf(
        "v1", address, address, "WHEEL", "G", "Commuter", "V11Y", "1.3.0",
        "35", "70", "10", "80", "true", "1.5", "-0.5", "note",
    ).joinToString("|")

    // ---- 1. DataStoreVehicleProfileStore.profiles -----------------------

    @Test
    fun vehicleProfilesStateFlowPublishesStoredProfilesAfterATransientIOException() = runTest {
        val dataStore = ScriptedPreferencesStore(
            mutablePreferencesOf(stringPreferencesKey("vehicle_$address") to vehicleRecord),
        )
        dataStore.mode = ScriptedPreferencesStore.Mode.FAIL_NEXT_COLLECTION
        val store = DataStoreVehicleProfileStore(dataStore, backgroundScope)

        runCurrent()
        advanceTimeBy(DataStoreReadPolicy.INITIAL_BACKOFF_MILLIS)
        runCurrent()

        assertEquals(listOf("Commuter"), store.profiles.value.map { it.displayName })
        assertEquals(2, dataStore.collections)
    }

    // ---- 2. DataStoreVehicleProfileStore.current() ----------------------

    @Test
    fun vehicleCurrentReadsStoredProfilesAfterATransientIOException() = runTest {
        val dataStore = ScriptedPreferencesStore(
            mutablePreferencesOf(stringPreferencesKey("vehicle_$address") to vehicleRecord),
        )
        val store = DataStoreVehicleProfileStore(dataStore, backgroundScope)
        runCurrent() // the eager flow consumes the healthy snapshot
        dataStore.mode = ScriptedPreferencesStore.Mode.FAIL_NEXT_COLLECTION

        val current = store.current()

        assertEquals(listOf("Commuter"), current.map { it.displayName })
    }

    // ---- 3. DataStoreSettingsRepository.settings ------------------------

    @Test
    fun settingsStateFlowPublishesStoredSettingsAfterATransientIOException() = runTest {
        val dataStore = ScriptedPreferencesStore(
            mutablePreferencesOf(
                booleanPreferencesKey("use_metric") to false,
                floatPreferencesKey("speed_limit_kmh") to 30f,
            ),
        )
        dataStore.mode = ScriptedPreferencesStore.Mode.FAIL_NEXT_COLLECTION
        val repository = DataStoreSettingsRepository(dataStore, backgroundScope)

        runCurrent()
        advanceTimeBy(DataStoreReadPolicy.INITIAL_BACKOFF_MILLIS)
        runCurrent()

        assertFalse(repository.settings.value.useMetric)
        assertEquals(30f, repository.settings.value.alertThresholds.speedLimitKmh)
    }

    // ---- 4. DataStoreSettingsRepository.current() -----------------------

    @Test
    fun settingsCurrentReadsStoredSettingsAfterATransientIOException() = runTest {
        val dataStore = ScriptedPreferencesStore(
            mutablePreferencesOf(
                booleanPreferencesKey("use_metric") to false,
                floatPreferencesKey("speed_limit_kmh") to 30f,
            ),
        )
        val repository = DataStoreSettingsRepository(dataStore, backgroundScope)
        runCurrent()
        dataStore.mode = ScriptedPreferencesStore.Mode.FAIL_NEXT_COLLECTION

        val current = repository.current()

        assertFalse(current.useMetric)
        assertEquals(30f, current.alertThresholds.speedLimitKmh)
    }

    // ---- 5. DataStoreBegodeProfileStore.profiles ------------------------

    @Test
    fun begodeProfilesStateFlowPublishesStoredProfileAfterATransientIOException() = runTest {
        val dataStore = ScriptedPreferencesStore(
            mutablePreferencesOf(
                stringPreferencesKey("profile_$address") to BegodeProtocolProfile.A2_CAPTURED.name,
            ),
        )
        dataStore.mode = ScriptedPreferencesStore.Mode.FAIL_NEXT_COLLECTION
        val store = DataStoreBegodeProfileStore(dataStore, backgroundScope)

        runCurrent()
        advanceTimeBy(DataStoreReadPolicy.INITIAL_BACKOFF_MILLIS)
        runCurrent()

        assertEquals(mapOf(address to BegodeProtocolProfile.A2_CAPTURED), store.profiles.value)
    }

    // ---- 6. DataStoreWheelBatteryPackStore.seriesCells ------------------

    @Test
    fun wheelBatteryPackStateFlowPublishesStoredCellsAfterATransientIOException() = runTest {
        val dataStore = ScriptedPreferencesStore(
            mutablePreferencesOf(intPreferencesKey("cells_$address") to 20),
        )
        dataStore.mode = ScriptedPreferencesStore.Mode.FAIL_NEXT_COLLECTION
        val store = DataStoreWheelBatteryPackStore(dataStore, backgroundScope)

        runCurrent()
        advanceTimeBy(DataStoreReadPolicy.INITIAL_BACKOFF_MILLIS)
        runCurrent()

        assertEquals(mapOf(address to 20), store.seriesCells.value)
    }

    // ---- The first-read/first-write race ---------------------------------

    @Test
    fun aWriteReadsTheStoreBeforeMutatingSoTheFirstReadCannotDropItsUpdate() = runTest {
        val dataStore = ScriptedPreferencesStore(emptyPreferences())
        val store = DataStoreVehicleProfileStore(dataStore, backgroundScope, RecordingDiagnostics())
        runCurrent() // eager read of the empty store
        dataStore.events.clear()

        store.upsert(
            vehicleProfile(
                address = address,
                category = PlevCategory.WHEEL,
                family = null,
                displayName = "Commuter",
            ),
        )

        assertEquals(listOf("read", "update"), dataStore.events)
    }

    // ---- Persistent failures, corruption ---------------------------------

    @Test
    fun persistentIOExceptionIsRetriedInBoundedBurstsAndNeverGivesUp() = runTest {
        val dataStore = ScriptedPreferencesStore(mutablePreferencesOf(intPreferencesKey("cells_$address") to 20))
        dataStore.mode = ScriptedPreferencesStore.Mode.ALWAYS_FAIL
        val diagnostics = RecordingDiagnostics()
        val store = DataStoreWheelBatteryPackStore(dataStore, backgroundScope, diagnostics)

        runCurrent()
        // 100 + 200 + 400 + 800 + 1600 ms of virtual backoff: six failed collections.
        advanceTimeBy(3_101)
        assertEquals(DataStoreReadPolicy.MAX_CONSECUTIVE_ATTEMPTS, dataStore.collections)
        assertEquals(listOf(DataStoreReadPolicy.MAX_CONSECUTIVE_ATTEMPTS), diagnostics.exhaustedAttempts)
        assertTrue(store.seriesCells.value.isEmpty())

        // Not a busy loop: the next attempt is a minute away, not milliseconds.
        advanceTimeBy(30_000)
        assertEquals(DataStoreReadPolicy.MAX_CONSECUTIVE_ATTEMPTS, dataStore.collections)

        // The collector never completes: after the cooldown a new burst keeps trying.
        advanceTimeBy(31_000)
        assertTrue(dataStore.collections > DataStoreReadPolicy.MAX_CONSECUTIVE_ATTEMPTS)
    }

    @Test
    fun persistentIOExceptionKeepsTheLastPublishedValue() = runTest {
        val dataStore = ScriptedPreferencesStore(mutablePreferencesOf(intPreferencesKey("cells_$address") to 20))
        dataStore.mode = ScriptedPreferencesStore.Mode.EMIT_THEN_FAIL
        val diagnostics = RecordingDiagnostics()
        val store = DataStoreWheelBatteryPackStore(dataStore, backgroundScope, diagnostics)

        runCurrent()
        advanceTimeBy(3_101)

        assertEquals(DataStoreReadPolicy.MAX_CONSECUTIVE_ATTEMPTS, dataStore.collections)
        assertEquals(listOf(DataStoreReadPolicy.MAX_CONSECUTIVE_ATTEMPTS), diagnostics.exhaustedAttempts)
        assertEquals(mapOf(address to 20), store.seriesCells.value)

        advanceTimeBy(30_000)
        assertEquals(DataStoreReadPolicy.MAX_CONSECUTIVE_ATTEMPTS, dataStore.collections)
        assertEquals(mapOf(address to 20), store.seriesCells.value)
    }

    @Test
    fun corruptionIsReportedOncePerReadAndIsNotRetried() = runTest {
        val dataStore = ScriptedPreferencesStore(
            mutablePreferencesOf(booleanPreferencesKey("use_metric") to false),
        )
        dataStore.mode = ScriptedPreferencesStore.Mode.CORRUPT
        val diagnostics = RecordingDiagnostics()
        val repository = DataStoreSettingsRepository(dataStore, backgroundScope, diagnostics)

        runCurrent()
        assertEquals(1, dataStore.collections)
        // Corruption cannot be repaired by retrying: the flow keeps the initial defaults.
        assertEquals(AppSettings(), repository.settings.value)
        assertEquals(1, diagnostics.corruptions)

        // The one-shot read reports corruption as well instead of inventing stored settings.
        assertEquals(AppSettings(), repository.current())
        assertEquals(2, dataStore.collections)
        assertEquals(2, diagnostics.corruptions)
    }

    /**
     * Read-only [DataStore] whose `data` flow always replays the same preferences.
     *
     * [Mode.FAIL_NEXT_COLLECTION] fails exactly one collection and then serves the snapshot,
     * so a retrying reader recovers while a `.catch`-and-complete reader stays on its initial
     * value. [collections] lets a test prove how many times the reader actually subscribed.
     */
    private class ScriptedPreferencesStore(
        private val preferences: Preferences,
    ) : DataStore<Preferences> {
        enum class Mode {
            HEALTHY,
            FAIL_NEXT_COLLECTION,
            ALWAYS_FAIL,
            EMIT_THEN_FAIL,
            CORRUPT,
        }

        var mode: Mode = Mode.HEALTHY
            set(value) {
                field = value
                if (value == Mode.FAIL_NEXT_COLLECTION) failuresRemaining = 1
            }

        private var failuresRemaining = 0

        var collections: Int = 0
            private set

        val events = mutableListOf<String>()

        private var current = preferences

        override val data: Flow<Preferences> = flow {
            collections += 1
            events += "read"
            if (failuresRemaining > 0) {
                failuresRemaining -= 1
                throw IOException("transient disk failure")
            }
            when (mode) {
                Mode.HEALTHY, Mode.FAIL_NEXT_COLLECTION -> emit(current)
                Mode.ALWAYS_FAIL -> throw IOException("persistent disk failure")
                Mode.EMIT_THEN_FAIL -> {
                    emit(current)
                    throw IOException("persistent disk failure after a successful read")
                }
                Mode.CORRUPT -> throw CorruptionException("corrupt preference bytes")
            }
        }

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            events += "update"
            current = transform(current)
            return current
        }
    }

    private class RecordingDiagnostics : DataStoreReadDiagnostics {
        val exhaustedAttempts = mutableListOf<Int>()
        var corruptions = 0
            private set

        override fun onTransientReadFailuresExhausted(
            store: String,
            attempts: Int,
            error: IOException,
        ) {
            exhaustedAttempts += attempts
        }

        override fun onCorruption(store: String, error: CorruptionException) {
            corruptions += 1
        }
    }
}
