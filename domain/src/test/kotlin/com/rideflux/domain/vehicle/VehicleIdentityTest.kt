/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.domain.vehicle

import com.rideflux.domain.device.BmsDevice
import com.rideflux.domain.device.PlevCategory
import com.rideflux.domain.device.ScooterDevice
import com.rideflux.domain.wheel.WheelFamily
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class VehicleIdentityTest {

    @Test
    fun `a wheel identity keeps the family, serial and firmware the handshake resolved`() {
        val identity = VehicleIdentity.fromWheel(wheelIdentity())

        assertEquals(WHEEL_ADDRESS, identity.address)
        assertEquals(PlevCategory.WHEEL, identity.category)
        assertEquals("Sherman S", identity.model)
        assertEquals(WheelFamily.G, identity.family)
        assertEquals("SN-1", identity.serial)
        assertEquals("001.0.58", identity.firmware)
    }

    @Test
    fun `a scooter identity carries only what discovery resolved`() {
        val identity = VehicleIdentity.fromScooter(ScooterDevice(FakeScooterConnection.ADDRESS, "ES2"))

        assertEquals(FakeScooterConnection.ADDRESS, identity.address)
        assertEquals(PlevCategory.SCOOTER, identity.category)
        assertEquals("ES2", identity.model)
        assertNull(identity.family)
        assertNull(identity.serial)
        assertNull(identity.firmware)
    }

    @Test
    fun `a bms identity is the same record with no transport detail`() {
        val identity = VehicleIdentity.fromBms(BmsDevice("AA:BB:CC:DD:EE:03", "Smart BMS"))

        assertEquals("AA:BB:CC:DD:EE:03", identity.address)
        assertEquals(PlevCategory.BMS, identity.category)
        assertEquals("Smart BMS", identity.model)
        assertNull(identity.family)
        assertNull(identity.serial)
        assertNull(identity.firmware)
    }

    @Test
    fun `an identity cannot be blank`() {
        assertThrows(IllegalArgumentException::class.java) {
            VehicleIdentity("", PlevCategory.WHEEL, "Sherman S")
        }
        assertThrows(IllegalArgumentException::class.java) {
            VehicleIdentity(WHEEL_ADDRESS, PlevCategory.WHEEL, "  ")
        }
    }
}
