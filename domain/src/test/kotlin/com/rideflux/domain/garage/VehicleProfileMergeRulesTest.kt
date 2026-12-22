/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.domain.garage

import com.rideflux.domain.bond.BondEntry
import com.rideflux.domain.bond.BondFamily
import com.rideflux.domain.bond.BondStore
import com.rideflux.domain.bond.BondStoreUnreadableException
import com.rideflux.domain.bond.hasCredentialFor
import com.rideflux.domain.device.PlevCategory
import com.rideflux.domain.settings.AlertThresholds
import com.rideflux.domain.wheel.WheelBatteryPackStore
import com.rideflux.domain.wheel.WheelFamily
import com.rideflux.domain.wheel.WheelIdentityEvidence
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a saved vehicle keeps, gains and must not lose when a live session
 * resolves its identity, with and without a rotated Bluetooth address.
 */
class VehicleProfileMergeRulesTest {

    // --- merge onto a rotated address ---

    @Test
    fun `a merge fills what the old record lacks from the record at the new address`() {
        val old = saved(OLD, displayName = OLD, lastConnectedAtMillis = 700L)
        val placeholder = vehicleProfile(
            address = NEW,
            category = PlevCategory.WHEEL,
            family = null,
            displayName = "Tapped in scanner",
            transportHint = "hint",
            alertThresholds = AlertThresholds(speedLimitKmh = 30f),
            calibration = VehicleCalibration(rollOffsetDegrees = 2f),
            notes = "new note",
            bondMac = THIRD,
            pinned = true,
        )

        val (next, resolution) = resolve(listOf(old, placeholder))

        val merged = resolution!!.profile
        assertEquals(OLD, resolution.mergedFromAddress)
        assertEquals(listOf(merged), next)
        assertEquals("an address is not an alias, so the model names it", MODEL, merged.displayName)
        assertEquals("hint", merged.transportHint)
        assertEquals(30f, merged.alertThresholds!!.speedLimitKmh)
        assertEquals(2f, merged.calibration.rollOffsetDegrees)
        assertEquals("new note", merged.notes)
        assertEquals(THIRD, merged.bondMac)
        assertTrue(merged.pinned)
        assertEquals("no new connection time was given", 700L, merged.lastConnectedAtMillis)
    }

    @Test
    fun `a merge prefers the old record's own settings over the new address`() {
        val old = saved(
            OLD,
            transportHint = "old hint",
            alertThresholds = AlertThresholds(speedLimitKmh = 42f),
            calibration = VehicleCalibration(pitchOffsetDegrees = 1f),
            notes = "old note",
        )
        val placeholder = vehicleProfile(
            address = NEW,
            category = PlevCategory.WHEEL,
            family = WheelFamily.G,
            transportHint = "new hint",
            alertThresholds = AlertThresholds(speedLimitKmh = 30f),
            calibration = VehicleCalibration(pitchOffsetDegrees = 9f),
            notes = "new note",
        )

        val merged = resolve(listOf(old, placeholder)).second!!.profile

        assertEquals("Commuter", merged.displayName)
        assertEquals(FAMILY, merged.family)
        assertEquals("old hint", merged.transportHint)
        assertEquals(42f, merged.alertThresholds!!.speedLimitKmh)
        assertEquals(1f, merged.calibration.pitchOffsetDegrees)
        assertEquals("old note", merged.notes)
        assertFalse(merged.pinned)
    }

    @Test
    fun `a merge works when the new address was never saved and keeps the list order`() {
        val first = saved(THIRD, displayName = "First", serialNumber = "OTHER-1")
        val last = saved(FOURTH, displayName = "Last", serialNumber = "OTHER-2")

        val (next, resolution) = resolve(listOf(first, saved(OLD), last), connectedAtMillis = 5L)

        assertEquals(listOf(THIRD, NEW, FOURTH), next.map { it.address })
        val merged = resolution!!.profile
        assertEquals(VehicleCalibration(), merged.calibration)
        assertNull(merged.alertThresholds)
        assertNull(merged.notes)
        assertNull(merged.transportHint)
        assertFalse(merged.pinned)
        assertEquals(5L, merged.lastConnectedAtMillis)
    }

    @Test
    fun `a merge that takes the model name does not collide with another vehicle`() {
        val other = saved(THIRD, displayName = MODEL, serialNumber = "OTHER-1")

        val merged = resolve(listOf(other, saved(OLD, displayName = OLD))).second!!.profile

        assertEquals("$MODEL (2)", merged.displayName)
    }

    @Test
    fun `the merged record points at the address that really holds the credential`() {
        fun bondAfterMerge(recorded: String?, donorHadBond: Boolean, currentHasBond: Boolean): VehicleProfile =
            resolve(
                listOf(saved(OLD, bondMac = recorded)),
                donorHadBond = donorHadBond,
                currentHasBond = currentHasBond,
            ).second!!.profile

        val recorded = bondAfterMerge(recorded = THIRD, donorHadBond = true, currentHasBond = true)
        assertEquals(THIRD, recorded.bondMac)
        assertTrue(recorded.needsRePairing)

        val atOldAddress = bondAfterMerge(recorded = null, donorHadBond = true, currentHasBond = true)
        assertEquals(OLD, atOldAddress.bondMac)
        assertTrue(atOldAddress.needsRePairing)

        val atNewAddress = bondAfterMerge(recorded = null, donorHadBond = false, currentHasBond = true)
        assertEquals(NEW, atNewAddress.bondMac)
        assertFalse(atNewAddress.needsRePairing)

        val none = bondAfterMerge(recorded = null, donorHadBond = false, currentHasBond = false)
        assertNull(none.bondMac)
        assertFalse(none.needsRePairing)
    }

    // --- what must never merge ---

    @Test
    fun `another serial, family or category never merges`() {
        val current = vehicleProfile(NEW, PlevCategory.WHEEL, family = null)
        val lookalikes = listOf(
            saved(OLD, serialNumber = "SN-OTHER"),
            saved(OLD, family = WheelFamily.G),
            saved(OLD, category = PlevCategory.SCOOTER),
            saved(OLD, serialNumber = null),
            saved(OLD, modelName = null),
            saved(OLD, family = null),
        )

        for (lookalike in lookalikes) {
            val (next, resolution) = resolve(listOf(lookalike, current))
            assertNull(resolution!!.mergedFromAddress)
            assertEquals("the other vehicle must be untouched", lookalike, next.first { it.address == OLD })
        }
    }

    @Test
    fun `a blank model or firmware changes nothing`() {
        val list = listOf(saved(OLD), vehicleProfile(NEW, PlevCategory.WHEEL, family = null))

        for ((model, firmware) in listOf(" " to "1.0", MODEL to " ")) {
            val (next, resolution) = resolve(list, modelName = model, firmwareVersion = firmware)
            assertNull(resolution)
            assertEquals(list, next)
        }
    }

    // --- identity of a vehicle that kept its address ---

    @Test
    fun `an unread serial, time or bond keeps what the record already knew`() {
        val known = saved(NEW, lastConnectedAtMillis = 700L, bondMac = THIRD)

        val profile = resolve(
            listOf(known),
            family = WheelFamily.G,
            serialNumber = "  ",
            firmwareVersion = " 2.0 ",
            currentHasBond = true,
        ).second!!.profile

        assertEquals(known.copy(firmwareVersion = "2.0"), profile)
    }

    @Test
    fun `a fresh record takes identity, time and bond from the session`() {
        val (_, resolution) = resolve(
            listOf(vehicleProfile(NEW, PlevCategory.WHEEL, family = null)),
            connectedAtMillis = 9L,
            currentHasBond = true,
        )

        val profile = resolution!!.profile
        assertEquals(MODEL, profile.displayName)
        assertEquals(FAMILY, profile.family)
        assertEquals(SERIAL, profile.serialNumber)
        assertEquals(9L, profile.lastConnectedAtMillis)
        assertEquals(NEW, profile.bondMac)
        assertFalse(profile.needsRePairing)
    }

    @Test
    fun `only verified identity of a saved vehicle is persisted`() = runTest {
        val before = vehicleProfile(NEW, PlevCategory.WHEEL, family = null)
        val store = InMemoryVehicleProfileStore(listOf(before))
        suspend fun identify(
            address: String = NEW,
            model: String? = MODEL,
            firmware: String? = "1.0",
            evidence: WheelIdentityEvidence? = WheelIdentityEvidence.MODEL_AND_FIRMWARE,
        ) = store.updateIdentifiedIdentity(address, model, firmware, FAMILY, evidence, SERIAL)

        assertNull(identify(evidence = null))
        assertNull(identify(evidence = WheelIdentityEvidence.FAMILY_ONLY))
        assertNull(identify(evidence = WheelIdentityEvidence.MODEL_ONLY))
        assertNull(identify(model = null))
        assertNull(identify(model = " "))
        assertNull(identify(firmware = null))
        assertNull(identify(firmware = " "))
        assertNull("an unsaved vehicle must not be added", identify(address = OLD))
        assertEquals(listOf(before), store.current())

        assertEquals(MODEL, identify()!!.modelName)
    }

    @Test
    fun `a merge without battery or bond stores still moves the record`() = runTest {
        val store = InMemoryVehicleProfileStore(listOf(saved(OLD)))

        val merged = store.updateIdentifiedIdentity(
            NEW, MODEL, "1.0", FAMILY, WheelIdentityEvidence.MODEL_AND_FIRMWARE, SERIAL,
        )

        assertEquals("Commuter", merged!!.displayName)
        assertNull(merged.bondMac)
        assertEquals(listOf(NEW), store.current().map { it.address })
    }

    // --- suggestions ---

    @Test
    fun `weak matches need the same category and model`() = runTest {
        val match = saved(OLD, displayName = "Match")
        val store = InMemoryVehicleProfileStore(
            listOf(
                match,
                saved(NEW, displayName = "Scooter", category = PlevCategory.SCOOTER),
                saved(THIRD, displayName = "Other model", modelName = "V14"),
                saved(FOURTH, displayName = "No model", modelName = null),
            ),
        )

        assertEquals(listOf(match), store.findWeakFingerprintMatches(PlevCategory.WHEEL, " v12 pro "))
        assertTrue(store.findWeakFingerprintMatches(PlevCategory.WHEEL, MODEL, OLD.lowercase()).isEmpty())
        assertTrue(store.findWeakFingerprintMatches(PlevCategory.WHEEL, " ").isEmpty())
    }

    // --- defaults a minimal store inherits ---

    @Test
    fun `a minimal store saves, pins and records connections through the defaults`() = runTest {
        val store = MinimalStore()
        val outcome = store.save(saved(OLD))
        assertEquals(SaveVehicleOutcome.Saved(saved(OLD)), outcome)

        assertTrue(store.setPinned(OLD.lowercase(), true)!!.pinned)

        val bonded = store.recordConnected(OLD, connectedAtMillis = 5L, bondMac = " ${NEW.lowercase()} ")!!
        assertEquals(5L, bonded.lastConnectedAtMillis)
        assertEquals(NEW, bonded.bondMac)
        assertEquals("a blank bond must not erase one", NEW, store.recordConnected(OLD, 6L, " ")!!.bondMac)
        assertEquals(NEW, store.recordConnected(OLD, 7L)!!.bondMac)

        assertNull(store.setPinned(THIRD, true))
        assertNull(store.recordConnected(THIRD, 8L))
        assertEquals(1, store.current().size)
    }

    @Test
    fun `the default identity update never merges and keeps known values`() = runTest {
        val store = MinimalStore()
        store.save(saved(OLD))
        store.save(vehicleProfile(NEW, PlevCategory.WHEEL, family = null))
        suspend fun identify(address: String, serial: String?, connectedAt: Long?, bonded: Boolean) =
            store.resolveVerifiedIdentity(
                address = address,
                category = PlevCategory.WHEEL,
                family = FAMILY,
                modelName = " $MODEL ",
                serialNumber = serial,
                firmwareVersion = " 1.0 ",
                evidence = WheelIdentityEvidence.MODEL_AND_FIRMWARE,
                connectedAtMillis = connectedAt,
                currentHasBond = bonded,
            )

        val first = identify(NEW, SERIAL, connectedAt = 5L, bonded = true)!!
        assertNull(first.mergedFromAddress)
        assertEquals(MODEL, first.profile.displayName)
        assertEquals(FAMILY, first.profile.family)
        assertEquals(NEW, first.profile.bondMac)
        assertEquals(saved(OLD), store.profile(OLD))

        store.update(NEW) { it.copy(displayName = "Alias") }
        val second = identify(NEW, serial = " ", connectedAt = null, bonded = false)!!.profile
        assertEquals("Alias", second.displayName)
        assertEquals(SERIAL, second.serialNumber)
        assertEquals(5L, second.lastConnectedAtMillis)
        assertEquals(NEW, second.bondMac)

        assertNull(identify(THIRD, SERIAL, connectedAt = null, bonded = false))
    }

    // --- credentials and battery size ---

    @Test
    fun `credential lookup matches the address and wipes every secret it read`() = runTest {
        val bonds = RecordingBondStore()

        assertTrue(bonds.hasCredentialFor(" ${OLD.lowercase()} "))
        assertFalse(bonds.hasCredentialFor(NEW))
        assertEquals(2, bonds.handedOut.size)
        bonds.handedOut.forEach { assertArrayEquals(ByteArray(16), it.credential()) }

        assertFalse("not a Bluetooth address", bonds.hasCredentialFor("usb-1"))
        assertEquals("an invalid address must not read secrets", 2, bonds.handedOut.size)
        assertFalse(BondStore.empty().hasCredentialFor(OLD))
    }

    @Test
    fun `an unreadable bond store counts as no credential`() = runTest {
        val unreadable = object : BondStore by BondStore.empty() {
            override suspend fun list(): List<BondEntry> = throw BondStoreUnreadableException()
        }

        assertFalse(unreadable.hasCredentialFor(OLD))
    }

    @Test
    fun `battery size moves once and is never lost`() = runTest {
        val packs = MemoryPacks(mapOf(OLD to 20))

        packs.moveSeriesCells(OLD, OLD.lowercase())
        packs.moveSeriesCells(" ", NEW)
        packs.moveSeriesCells(OLD, " ")
        packs.moveSeriesCells(THIRD, NEW)
        assertEquals(mapOf(OLD to 20), packs.seriesCells.value)

        packs.moveSeriesCells(OLD.lowercase(), NEW)
        assertEquals(mapOf(NEW to 20), packs.seriesCells.value)
    }

    @Test
    fun `a fingerprint cannot be built from blank parts`() {
        assertThrows(IllegalArgumentException::class.java) {
            StrongVehicleFingerprint(PlevCategory.WHEEL, FAMILY, " ", SERIAL)
        }
        assertThrows(IllegalArgumentException::class.java) {
            StrongVehicleFingerprint(PlevCategory.WHEEL, FAMILY, MODEL, " ")
        }
        assertNull(StrongVehicleFingerprint.of(PlevCategory.WHEEL, FAMILY, " ", SERIAL))
        assertNull(StrongVehicleFingerprint.of(PlevCategory.WHEEL, FAMILY, MODEL, " "))
    }

    private fun saved(
        address: String,
        category: PlevCategory = PlevCategory.WHEEL,
        family: WheelFamily? = FAMILY,
        displayName: String = "Commuter",
        modelName: String? = MODEL,
        serialNumber: String? = SERIAL,
        transportHint: String? = null,
        alertThresholds: AlertThresholds? = null,
        calibration: VehicleCalibration = VehicleCalibration(),
        notes: String? = null,
        lastConnectedAtMillis: Long? = null,
        bondMac: String? = null,
    ): VehicleProfile = vehicleProfile(
        address = address,
        category = category,
        family = family,
        displayName = displayName,
        modelName = modelName,
        serialNumber = serialNumber,
        firmwareVersion = "1.0",
        identityEvidence = WheelIdentityEvidence.MODEL_AND_FIRMWARE,
        transportHint = transportHint,
        alertThresholds = alertThresholds,
        calibration = calibration,
        notes = notes,
        lastConnectedAtMillis = lastConnectedAtMillis,
        bondMac = bondMac,
    )

    /** A verified session at [NEW], as the vehicle saved by [saved] would report it. */
    private fun resolve(
        ordered: List<VehicleProfile>,
        family: WheelFamily? = FAMILY,
        modelName: String = MODEL,
        serialNumber: String? = SERIAL,
        firmwareVersion: String = "1.0",
        connectedAtMillis: Long? = null,
        donorHadBond: Boolean = false,
        currentHasBond: Boolean = false,
    ): Pair<List<VehicleProfile>, IdentityResolution?> = VehicleProfileListRules.resolveVerifiedIdentity(
        ordered = ordered,
        address = NEW,
        category = PlevCategory.WHEEL,
        family = family,
        modelName = modelName,
        serialNumber = serialNumber,
        firmwareVersion = firmwareVersion,
        evidence = WheelIdentityEvidence.MODEL_AND_FIRMWARE,
        connectedAtMillis = connectedAtMillis,
        donorHadBond = donorHadBond,
        currentHasBond = currentHasBond,
    )

    /** Implements only the abstract members, so every default is exercised. */
    private class MinimalStore : VehicleProfileStore {
        override val profiles = MutableStateFlow<List<VehicleProfile>>(emptyList())
        override val familyHints: StateFlow<Map<String, WheelFamily>> = MutableStateFlow(emptyMap())

        override suspend fun current(): List<VehicleProfile> = profiles.value

        override suspend fun profile(address: String): VehicleProfile? =
            profiles.value.firstOrNull { it.address == normalizeVehicleAddress(address) }

        override suspend fun upsert(profile: VehicleProfile) {
            profiles.value = profiles.value.filterNot { it.id == profile.id } + profile
        }

        override suspend fun remove(address: String) {
            profiles.value = profiles.value.filterNot { it.address == normalizeVehicleAddress(address) }
        }
    }

    private class RecordingBondStore : BondStore by BondStore.empty() {
        val handedOut = mutableListOf<BondEntry>()

        override suspend fun list(): List<BondEntry> =
            listOf(BondEntry(OLD, BondFamily.NINEBOT_CRYPTO, ByteArray(16) { 7 })).also { handedOut += it }
    }

    private class MemoryPacks(initial: Map<String, Int>) : WheelBatteryPackStore {
        override val seriesCells = MutableStateFlow(initial)

        override suspend fun setSeriesCells(address: String, cells: Int?) {
            val key = WheelBatteryPackStore.key(address)
            seriesCells.value = if (cells == null) seriesCells.value - key else seriesCells.value + (key to cells)
        }
    }

    private companion object {
        const val OLD = "AA:BB:CC:DD:EE:01"
        const val NEW = "AA:BB:CC:DD:EE:02"
        const val THIRD = "AA:BB:CC:DD:EE:03"
        const val FOURTH = "AA:BB:CC:DD:EE:04"
        const val MODEL = "V12 PRO"
        const val SERIAL = "SN-1"
        val FAMILY = WheelFamily.I2
    }
}
