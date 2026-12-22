/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.domain.garage

import com.rideflux.domain.bond.BondEntry
import com.rideflux.domain.bond.BondFamily
import com.rideflux.domain.bond.BondStore
import com.rideflux.domain.device.PlevCategory
import com.rideflux.domain.settings.AlertThresholds
import com.rideflux.domain.wheel.WheelBatteryPackStore
import com.rideflux.domain.wheel.WheelFamily
import com.rideflux.domain.wheel.WheelIdentityEvidence
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VehicleProfileStoreRulesTest {

    @Test
    fun `display name defaults to model is editable and deduplicates collisions`() = runBlocking {
        val store = InMemoryVehicleProfileStore()

        val first = (store.save(
            vehicleProfile(
                address = "AA:BB:CC:DD:EE:01",
                category = PlevCategory.WHEEL,
                family = WheelFamily.V,
                modelName = "Veteran Patton",
            ),
        ) as SaveVehicleOutcome.Saved).profile
        assertEquals("Veteran Patton", first.displayName)

        val second = (store.save(
            vehicleProfile(
                address = "AA:BB:CC:DD:EE:02",
                category = PlevCategory.WHEEL,
                family = WheelFamily.V,
                modelName = "Veteran Patton",
            ),
        ) as SaveVehicleOutcome.Saved).profile
        assertEquals("Veteran Patton (2)", second.displayName)

        val third = (store.save(
            vehicleProfile(
                address = "AA:BB:CC:DD:EE:03",
                category = PlevCategory.WHEEL,
                family = WheelFamily.V,
                modelName = "Veteran Patton",
            ),
        ) as SaveVehicleOutcome.Saved).profile
        assertEquals("Veteran Patton (3)", third.displayName)

        // Saving the first profile again must not collide with itself.
        val resavedFirst = (store.save(first) as SaveVehicleOutcome.Saved).profile
        assertEquals("Veteran Patton", resavedFirst.displayName)

        // Renaming the third profile to an existing name de-duplicates cleanly.
        val renamed = store.update("AA:BB:CC:DD:EE:03") { it.copy(displayName = "Veteran Patton") }!!
        assertEquals("Veteran Patton (3)", renamed.displayName)

        // Editing to a unique name keeps the exact rider choice.
        val custom = store.update("AA:BB:CC:DD:EE:02") { it.copy(displayName = "Weekend wheel") }!!
        assertEquals("Weekend wheel", custom.displayName)
    }

    @Test
    fun `strong fingerprint merges onto new address moves battery cells and flags needs repairing when bonded`() =
        runBlocking {
            val oldMac = "AA:BB:CC:DD:EE:10"
            val newMac = "AA:BB:CC:DD:EE:11"
            val store = InMemoryVehicleProfileStore(
                listOf(
                    vehicleProfile(
                        address = oldMac,
                        category = PlevCategory.WHEEL,
                        family = WheelFamily.I2,
                        displayName = "Commuter V12",
                        modelName = "V12 PRO",
                        serialNumber = "SN-2026-0001",
                        firmwareVersion = "1.4.0",
                        identityEvidence = WheelIdentityEvidence.MODEL_AND_FIRMWARE,
                        alertThresholds = AlertThresholds(speedLimitKmh = 42f),
                        calibration = VehicleCalibration(pitchOffsetDegrees = 1.25f),
                        notes = "front tire 34 psi",
                        pinned = true,
                    ),
                    // Placeholder created when the rider tapped the rotated address in the scanner.
                    vehicleProfile(
                        address = newMac,
                        category = PlevCategory.WHEEL,
                        family = null,
                        displayName = newMac,
                    ),
                ),
            )
            val packs = FakeBatteryPackStore(mapOf(oldMac to 20))
            val bonds = FakeBondStore().apply {
                put(BondEntry(oldMac, BondFamily.NINEBOT_CRYPTO, ByteArray(16) { (it + 1).toByte() }))
            }

            val merged = store.updateIdentifiedIdentity(
                address = newMac,
                modelName = "V12 PRO",
                firmwareVersion = "1.4.2",
                family = WheelFamily.I2,
                evidence = WheelIdentityEvidence.MODEL_AND_FIRMWARE,
                serialNumber = "SN-2026-0001",
                category = PlevCategory.WHEEL,
                batteryPacks = packs,
                bondStore = bonds,
                connectedAtMillis = 9_000L,
            )

            assertNotNull(merged)
            assertNull("old address record must move, not duplicate", store.profile(oldMac))
            val saved = store.profile(newMac)!!
            assertEquals("Commuter V12", saved.displayName)
            assertEquals("V12 PRO", saved.modelName)
            assertEquals("SN-2026-0001", saved.serialNumber)
            assertEquals("1.4.2", saved.firmwareVersion)
            assertTrue(saved.pinned)
            assertEquals(42f, saved.alertThresholds!!.speedLimitKmh)
            assertEquals(1.25f, saved.calibration.pitchOffsetDegrees)
            assertEquals("front tire 34 psi", saved.notes)
            assertEquals(9_000L, saved.lastConnectedAtMillis)

            // Battery cell-count moved to newMac and cleared from oldMac.
            assertNull(packs.seriesCells.value[oldMac])
            assertEquals(20, packs.seriesCells.value[newMac])

            // Pairing credentials stayed at oldMac, surfacing needsRePairing on newMac.
            assertEquals(listOf(oldMac), bonds.storedMacs())
            assertEquals(oldMac, saved.bondMac)
            assertTrue(saved.needsRePairing)
        }

    @Test
    fun `weak fingerprint without serial never merges silently and only suggests`() = runBlocking {
        val oldMac = "AA:BB:CC:DD:EE:20"
        val newMac = "AA:BB:CC:DD:EE:21"
        val store = InMemoryVehicleProfileStore(
            listOf(
                vehicleProfile(
                    address = oldMac,
                    category = PlevCategory.WHEEL,
                    family = WheelFamily.I2,
                    displayName = "First V11Y",
                    modelName = "V11Y",
                    firmwareVersion = "1.3.0",
                    identityEvidence = WheelIdentityEvidence.MODEL_AND_FIRMWARE,
                ),
                vehicleProfile(
                    address = newMac,
                    category = PlevCategory.WHEEL,
                    family = null,
                    displayName = newMac,
                ),
            ),
        )

        val updated = store.updateIdentifiedIdentity(
            address = newMac,
            modelName = "V11Y",
            firmwareVersion = "1.3.1",
            family = WheelFamily.I2,
            evidence = WheelIdentityEvidence.MODEL_AND_FIRMWARE,
            serialNumber = null,
        )

        assertNotNull(updated)
        assertNotNull("existing wheel with same model must stay intact", store.profile(oldMac))
        assertEquals("First V11Y", store.profile(oldMac)!!.displayName)
        assertEquals("V11Y", store.profile(newMac)!!.displayName)

        val suggestions = store.findWeakFingerprintMatches(
            category = PlevCategory.WHEEL,
            modelName = "V11Y",
            excludeAddress = newMac,
        )
        assertEquals(listOf(oldMac), suggestions.map { it.address })
    }

    @Test
    fun `33rd device evicts oldest unpinned and refuses when all 32 are pinned`() = runBlocking {
        val store = InMemoryVehicleProfileStore()
        for (i in 1..32) {
            val mac = "AA:BB:CC:DD:00:%02X".format(i)
            val outcome = store.save(
                vehicleProfile(
                    address = mac,
                    category = PlevCategory.WHEEL,
                    family = WheelFamily.G,
                    displayName = "Wheel $i",
                    // Slot 1 is pinned; slot 5 has the oldest unpinned timestamp (100L).
                    pinned = (i == 1),
                    lastConnectedAtMillis = if (i == 5) 100L else (1_000L + i),
                ),
            )
            assertTrue(outcome is SaveVehicleOutcome.Saved)
        }
        assertEquals(32, store.current().size)

        val added33 = store.save(
            vehicleProfile(
                address = "AA:BB:CC:DD:01:01",
                category = PlevCategory.WHEEL,
                family = WheelFamily.G,
                displayName = "Wheel 33",
                lastConnectedAtMillis = 5_000L,
            ),
        )
        assertTrue(added33 is SaveVehicleOutcome.Saved)
        val evicted = (added33 as SaveVehicleOutcome.Saved).evicted
        assertEquals("AA:BB:CC:DD:00:05", evicted?.address)
        assertNull(store.profile("AA:BB:CC:DD:00:05"))
        assertNotNull("pinned device must never be evicted", store.profile("AA:BB:CC:DD:00:01"))
        assertEquals(32, store.current().size)

        // Pin all 32 remaining entries; adding another new device must be refused.
        for (profile in store.current()) {
            store.setPinned(profile.address, true)
        }
        val refused = store.save(
            vehicleProfile(
                address = "AA:BB:CC:DD:01:02",
                category = PlevCategory.WHEEL,
                family = WheelFamily.G,
                displayName = "Wheel 34",
            ),
        )
        assertEquals(SaveVehicleOutcome.RefusedAllPinned(32), refused)
        assertNull(store.profile("AA:BB:CC:DD:01:02"))
        assertEquals(32, store.current().size)
    }

    private class FakeBatteryPackStore(initial: Map<String, Int>) : WheelBatteryPackStore {
        override val seriesCells = MutableStateFlow(
            initial.mapKeys { WheelBatteryPackStore.key(it.key) },
        )

        override suspend fun setSeriesCells(address: String, cells: Int?) {
            val key = WheelBatteryPackStore.key(address)
            val next = seriesCells.value.toMutableMap()
            if (cells == null) next.remove(key) else next[key] = cells
            seriesCells.value = next
        }
    }

    private class FakeBondStore : BondStore {
        private val map = linkedMapOf<String, ByteArray>()
        private val families = linkedMapOf<String, BondFamily>()

        override suspend fun list(): List<BondEntry> =
            map.map { (mac, bytes) -> BondEntry(mac, families.getValue(mac), bytes) }

        override suspend fun put(entry: BondEntry) {
            val secret = entry.credential()
            map[entry.mac] = secret.copyOf()
            families[entry.mac] = entry.family
            secret.fill(0)
        }

        override suspend fun remove(mac: String): Boolean =
            map.remove(BondEntry.normalizeMac(mac)) != null

        fun storedMacs(): List<String> = map.keys.toList()
    }
}
