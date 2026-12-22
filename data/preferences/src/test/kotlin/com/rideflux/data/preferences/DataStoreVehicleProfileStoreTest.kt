/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.data.preferences

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.rideflux.domain.bond.BondEntry
import com.rideflux.domain.bond.BondFamily
import com.rideflux.domain.device.PlevCategory
import com.rideflux.domain.garage.SaveVehicleOutcome
import com.rideflux.domain.garage.VehicleCalibration
import com.rideflux.domain.garage.updateIdentifiedIdentity
import com.rideflux.domain.garage.vehicleProfile
import com.rideflux.domain.settings.AlertThresholds
import com.rideflux.domain.wheel.WheelFamily
import com.rideflux.domain.wheel.WheelIdentityEvidence
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Persistence and isolation contract for the saved-vehicle garage.
 *
 * The restart cases build a second store over the persisted DataStore file,
 * which is the JVM equivalent of recreating the repository after process death.
 */
class DataStoreVehicleProfileStoreTest {

    private val a = "AA:BB:CC:DD:EE:FF"
    private val b = "11:22:33:44:55:66"
    private val c = "02:00:00:00:00:03"

    private fun profiles() = listOf(
        vehicleProfile(
            address = a,
            category = PlevCategory.WHEEL,
            family = WheelFamily.G,
            displayName = "Begode commuter",
            alertThresholds = AlertThresholds(speedLimitKmh = 35f, temperatureLimitC = 70f),
            calibration = VehicleCalibration(pitchOffsetDegrees = 1.5f),
        ),
        vehicleProfile(
            address = b,
            category = PlevCategory.WHEEL,
            family = WheelFamily.I2,
            displayName = "Inmotion tourer",
            alertThresholds = AlertThresholds(speedLimitKmh = 50f, lowBatteryPercent = 15f),
            calibration = VehicleCalibration(pitchOffsetDegrees = -2f, rollOffsetDegrees = 0.5f),
        ),
        vehicleProfile(
            address = c,
            category = PlevCategory.SCOOTER,
            family = null,
            displayName = "Ninebot scooter",
        ),
    )

    @Test
    fun threeProfilesAcrossTwoFamiliesSurviveARecreatedStoreAndKeepTheirScope() = runBlocking {
        val file = File.createTempFile("vehicle-profiles", ".preferences_pb")
        file.delete()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val dataStore = PreferenceDataStoreFactory.create(scope = scope) { file }
            val store1 = DataStoreVehicleProfileStore(dataStore, scope)
            profiles().forEach { store1.upsert(it) }
            awaitProfiles(store1, 3)
            assertTrue("the profile file must be written before a restart", file.length() > 0L)

            val restarted = DataStoreVehicleProfileStore(dataStore, scope)
            val restored = awaitProfiles(restarted, 3)
            assertEquals(setOf(WheelFamily.G, WheelFamily.I2), restored.mapNotNull { it.family }.toSet())
            assertEquals(2, restored.count { it.category == PlevCategory.WHEEL })
            assertEquals(1, restored.count { it.category == PlevCategory.SCOOTER })
            assertEquals(mapOf(a to WheelFamily.G, b to WheelFamily.I2), restarted.familyHints.value)

            val firstA = restarted.profile(a)!!
            val firstB = restarted.profile(b)!!
            val secondA = restarted.profile(a)!!
            assertEquals(WheelFamily.G, firstA.family)
            assertEquals(35f, firstA.alertThresholds!!.speedLimitKmh)
            assertEquals(1.5f, firstA.calibration.pitchOffsetDegrees)
            assertEquals(WheelFamily.I2, firstB.family)
            assertEquals(50f, firstB.alertThresholds!!.speedLimitKmh)
            assertEquals(-2f, firstB.calibration.pitchOffsetDegrees)
            assertEquals(firstA, secondA)

            restarted.remove(a)
            awaitProfiles(restarted, 2)
            assertNull(restarted.profile(a))
            assertEquals(WheelFamily.I2, restarted.profile(b)!!.family)
            assertEquals(PlevCategory.SCOOTER, restarted.profile(c)!!.category)
        } finally {
            scope.cancel()
            file.delete()
        }
    }

    @Test
    fun addingRenamingPinningAndDeletingSurviveARestart() = runBlocking {
        val file = File.createTempFile("vehicle-pin-restart", ".preferences_pb")
        file.delete()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val dataStore = PreferenceDataStoreFactory.create(scope = scope) { file }
            val store = DataStoreVehicleProfileStore(dataStore, scope)
            store.save(vehicleProfile(a, PlevCategory.WHEEL, WheelFamily.V, modelName = "Patton"))
            store.save(vehicleProfile(b, PlevCategory.WHEEL, WheelFamily.V, modelName = "Patton"))
            awaitProfiles(store, 2)

            store.update(b) { it.copy(displayName = "Trail Patton") }
            store.setPinned(b, true)
            withTimeout(5_000) {
                store.profiles.first { list ->
                    list.firstOrNull()?.address == b && list.first().pinned
                }
            }

            val restarted = DataStoreVehicleProfileStore(dataStore, scope)
            val restored = awaitProfiles(restarted, 2)
            assertEquals("pinned devices sort ahead of unpinned ones", b, restored.first().address)
            assertTrue(restored.first().pinned)
            assertEquals("Trail Patton", restored.first().displayName)
            assertEquals("Patton", restarted.profile(a)!!.displayName)
            assertFalse(restarted.profile(a)!!.pinned)

            restarted.remove(b)
            awaitProfiles(restarted, 1)
            val restartedAgain = DataStoreVehicleProfileStore(dataStore, scope)
            assertEquals(listOf(a), awaitProfiles(restartedAgain, 1).map { it.address })
        } finally {
            scope.cancel()
            file.delete()
        }
    }

    @Test
    fun namesAndMetadataContainingSeparatorsSurviveTheEncodingRoundTrip() = runBlocking {
        val file = File.createTempFile("vehicle-separators", ".preferences_pb")
        file.delete()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val dataStore = PreferenceDataStoreFactory.create(scope = scope) { file }
            val store = DataStoreVehicleProfileStore(dataStore, scope)
            val trickyName = "My | Wheel\\Main\nLine2\r\nEnd|"
            val trickyModel = "Lynx|50S\\Pro"
            val trickySerial = "SN|001\\A\nB"
            val trickyNote = "32 psi | check\\valve\nsecond line\rthird"

            store.save(
                vehicleProfile(
                    address = a,
                    category = PlevCategory.WHEEL,
                    family = WheelFamily.V,
                    displayName = trickyName,
                    modelName = trickyModel,
                    serialNumber = trickySerial,
                    firmwareVersion = "001.0|58\\rc1",
                    identityEvidence = WheelIdentityEvidence.MODEL_AND_FIRMWARE,
                    notes = trickyNote,
                    pinned = true,
                ),
            )
            store.save(
                vehicleProfile(
                    address = b,
                    category = PlevCategory.SCOOTER,
                    family = null,
                    displayName = "Second | Scooter\n#2",
                ),
            )
            awaitProfiles(store, 2)

            val restarted = DataStoreVehicleProfileStore(dataStore, scope)
            awaitProfiles(restarted, 2)
            val reloadedA = restarted.profile(a)!!
            assertEquals(trickyName, reloadedA.displayName)
            assertEquals(trickyModel, reloadedA.modelName)
            assertEquals(trickySerial, reloadedA.serialNumber)
            assertEquals("001.0|58\\rc1", reloadedA.firmwareVersion)
            assertEquals(trickyNote, reloadedA.notes)
            assertTrue(reloadedA.pinned)
            assertEquals("Second | Scooter\n#2", restarted.profile(b)!!.displayName)
        } finally {
            scope.cancel()
            file.delete()
        }
    }

    @Test
    fun strongFingerprintMergeMovesBatteryPackCellsWithoutMovingBondCredentials() = runBlocking {
        val profileFile = File.createTempFile("vehicle-merge-profiles", ".preferences_pb")
        val packFile = File.createTempFile("vehicle-merge-packs", ".preferences_pb")
        val bondFile = File.createTempFile("vehicle-merge-bonds", ".bin")
        profileFile.delete()
        packFile.delete()
        bondFile.delete()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val profileDataStore = PreferenceDataStoreFactory.create(scope = scope) { profileFile }
            val packDataStore = PreferenceDataStoreFactory.create(scope = scope) { packFile }
            val store = DataStoreVehicleProfileStore(profileDataStore, scope)
            val packs = DataStoreWheelBatteryPackStore(packDataStore, scope)
            val bonds = EncryptedFileBondStore(
                file = bondFile,
                cipher = object : BondCipher {
                    override fun encrypt(plain: ByteArray): ByteArray = plain.copyOf()
                    override fun decrypt(blob: ByteArray): ByteArray = blob.copyOf()
                },
            )

            store.save(
                vehicleProfile(
                    address = a,
                    category = PlevCategory.WHEEL,
                    family = WheelFamily.G,
                    displayName = "My A2",
                    modelName = "Begode A2",
                    serialNumber = "BG-778899",
                    firmwareVersion = "2.0",
                    identityEvidence = WheelIdentityEvidence.MODEL_AND_FIRMWARE,
                    pinned = true,
                ),
            )
            packs.setSeriesCells(a, 20)
            bonds.put(BondEntry(a, BondFamily.NINEBOT_CRYPTO, ByteArray(16) { 0x42 }))
            withTimeout(5_000) { packs.seriesCells.first { it[a] == 20 } }

            // Rotated BLE address connects and resolves the same strong fingerprint.
            val merged = store.updateIdentifiedIdentity(
                address = b,
                modelName = "Begode A2",
                firmwareVersion = "2.1",
                family = WheelFamily.G,
                evidence = WheelIdentityEvidence.MODEL_AND_FIRMWARE,
                serialNumber = "BG-778899",
                category = PlevCategory.WHEEL,
                batteryPacks = packs,
                bondStore = bonds,
                connectedAtMillis = 12_345L,
            )
            assertNotNull(merged)

            val restartedProfiles = DataStoreVehicleProfileStore(profileDataStore, scope)
            val restartedPacks = DataStoreWheelBatteryPackStore(packDataStore, scope)
            val restored = awaitProfiles(restartedProfiles, 1).single()
            assertEquals(b, restored.address)
            assertEquals("My A2", restored.displayName)
            assertEquals("BG-778899", restored.serialNumber)
            assertEquals("2.1", restored.firmwareVersion)
            assertTrue(restored.pinned)
            assertEquals(a, restored.bondMac)
            assertTrue("mismatch between bondMac and rotated address signals re-pairing", restored.needsRePairing)

            val restoredCells = withTimeout(5_000) {
                restartedPacks.seriesCells.first { it.isNotEmpty() }
            }
            assertNull(restoredCells[a])
            assertEquals(20, restoredCells[b])

            val remainingBonds = bonds.list()
            try {
                assertEquals(listOf(a), remainingBonds.map { it.mac })
            } finally {
                remainingBonds.forEach(BondEntry::wipe)
            }
        } finally {
            scope.cancel()
            profileFile.delete()
            packFile.delete()
            bondFile.delete()
        }
    }

    @Test
    fun capOf32EvictsOldestUnpinnedAcrossRestartAndRefusesWhenAllPinned() = runBlocking {
        val file = File.createTempFile("vehicle-cap-32", ".preferences_pb")
        file.delete()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val dataStore = PreferenceDataStoreFactory.create(scope = scope) { file }
            val store = DataStoreVehicleProfileStore(dataStore, scope)
            // Insert 32 devices with no lastConnectedAtMillis; slot 1 is pinned,
            // so slot 2 ("Zebra 02", alphabetically last!) is the oldest unpinned by insertion order.
            for (i in 1..32) {
                val addr = "AA:BB:CC:DD:10:%02X".format(i)
                val name = if (i == 2) "Zebra 02" else "Alpha %02d".format(i)
                store.save(
                    vehicleProfile(
                        address = addr,
                        category = PlevCategory.WHEEL,
                        family = WheelFamily.G,
                        displayName = name,
                        pinned = (i == 1),
                    ),
                )
            }
            awaitProfiles(store, 32)

            val restarted = DataStoreVehicleProfileStore(dataStore, scope)
            awaitProfiles(restarted, 32)
            val outcome33 = restarted.save(
                vehicleProfile(
                    address = "AA:BB:CC:DD:11:01",
                    category = PlevCategory.WHEEL,
                    family = WheelFamily.G,
                    displayName = "Newcomer",
                ),
            )
            assertTrue(outcome33 is SaveVehicleOutcome.Saved)
            assertEquals("AA:BB:CC:DD:10:02", (outcome33 as SaveVehicleOutcome.Saved).evicted?.address)
            assertNull(restarted.profile("AA:BB:CC:DD:10:02"))
            assertNotNull(restarted.profile("AA:BB:CC:DD:10:01"))

            for (p in restarted.current()) {
                restarted.setPinned(p.address, true)
            }
            val refused = restarted.save(
                vehicleProfile(
                    address = "AA:BB:CC:DD:11:02",
                    category = PlevCategory.WHEEL,
                    family = WheelFamily.G,
                    displayName = "Refused 34",
                ),
            )
            assertEquals(SaveVehicleOutcome.RefusedAllPinned(32), refused)
            assertNull(restarted.profile("AA:BB:CC:DD:11:02"))
        } finally {
            scope.cancel()
            file.delete()
        }
    }

    @Test
    fun concurrentAtomicUpdatesMergeAgainstTheLatestStoredRecord() = runBlocking {
        val file = File.createTempFile("vehicle-atomic", ".preferences_pb")
        file.delete()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val dataStore = PreferenceDataStoreFactory.create(scope = scope) { file }
            val store = DataStoreVehicleProfileStore(dataStore, scope)
            store.upsert(
                vehicleProfile(
                    address = a,
                    category = PlevCategory.WHEEL,
                    family = WheelFamily.G,
                    displayName = "Original",
                ),
            )
            awaitProfiles(store, 1)

            kotlinx.coroutines.coroutineScope {
                launch { store.update(a) { it.copy(displayName = "New name") } }
                launch { store.update(a) { it.copy(family = WheelFamily.V) } }
            }
            val merged = store.profile(a)!!
            assertEquals("New name", merged.displayName)
            assertEquals(WheelFamily.V, merged.family)
        } finally {
            scope.cancel()
            file.delete()
        }
    }

    @Test
    fun malformedOrCategoryUnknownRecordsAreDroppedInsteadOfGuessed() = runBlocking {
        val file = File.createTempFile("vehicle-profiles-bad", ".preferences_pb")
        file.delete()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val dataStore = PreferenceDataStoreFactory.create(scope = scope) { file }
            dataStore.edit { preferences ->
                preferences[stringPreferencesKey("vehicle_AA:BB:CC:DD:EE:FF")] = "v1|not-an-address|bad"
                preferences[stringPreferencesKey("vehicle_11:22:33:44:55:66")] =
                    listOf("v1", b, b, "NOT_A_CATEGORY", "", "name", "", "", "", "", "", "", "", "0", "0", "")
                        .joinToString("|")
                preferences[DataStoreVehicleProfileStore.LIST_PREF_KEY] = "v3|corrupt"
            }
            val store = DataStoreVehicleProfileStore(dataStore, scope)
            assertEquals(emptyList<Any>(), store.current())
            assertTrue(store.profiles.first().isEmpty())
        } finally {
            scope.cancel()
            file.delete()
        }
    }

    @Test
    fun legacyV1RecordMigratesToSingleListKeyV3AndRetiresPerVehicleKey() = runBlocking {
        val file = File.createTempFile("vehicle-v1-migration", ".preferences_pb")
        file.delete()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val dataStore = PreferenceDataStoreFactory.create(scope = scope) { file }
            val legacy = listOf(
                "v1", a, a, "WHEEL", "G", "Legacy alias", "V11Y", "1.3.0",
                "35", "70", "10", "80", "true", "1.5", "-0.5", "legacy note",
            ).joinToString("|")
            dataStore.edit { it[stringPreferencesKey("vehicle_$a")] = legacy }
            val store = DataStoreVehicleProfileStore(dataStore, scope)
            val before = awaitProfiles(store, 1).single()
            assertEquals("V11Y", before.modelName)
            assertEquals("1.3.0", before.firmwareVersion)
            assertNull("v1 data has no evidence class", before.identityEvidence)
            assertNull(before.transportHint)
            assertEquals("Legacy alias", before.displayName)
            assertEquals(1.5f, before.calibration.pitchOffsetDegrees)

            val updated = store.updateIdentifiedIdentity(
                address = a,
                modelName = "V12",
                firmwareVersion = "1.4.0",
                family = WheelFamily.I2,
                evidence = WheelIdentityEvidence.MODEL_AND_FIRMWARE,
            )
            assertNotNull(updated)
            assertEquals(WheelIdentityEvidence.MODEL_AND_FIRMWARE, updated!!.identityEvidence)
            val prefs = dataStore.data.first()
            assertNull("legacy per-vehicle key is retired on write", prefs[stringPreferencesKey("vehicle_$a")])
            val raw = prefs[DataStoreVehicleProfileStore.LIST_PREF_KEY]!!
            assertTrue("migrated list must be written under saved_vehicles as v3", raw.startsWith("v3|"))

            val restarted = DataStoreVehicleProfileStore(dataStore, scope)
            val after = awaitProfiles(restarted, 1).single()
            assertEquals("V12", after.modelName)
            assertEquals(WheelIdentityEvidence.MODEL_AND_FIRMWARE, after.identityEvidence)
            assertEquals("Legacy alias", after.displayName)
        } finally {
            scope.cancel()
            file.delete()
        }
    }

    private suspend fun awaitProfiles(
        store: DataStoreVehicleProfileStore,
        count: Int,
    ) = withTimeout(15_000) { store.profiles.first { it.size == count } }
}
