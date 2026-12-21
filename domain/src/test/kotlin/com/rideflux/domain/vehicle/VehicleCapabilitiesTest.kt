/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.domain.vehicle

import com.rideflux.domain.wheel.WheelCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VehicleCapabilitiesTest {

    @Test
    fun `nothing is advertised by default`() {
        val none = VehicleCapabilities.NONE

        assertFalse(none.headlight)
        assertFalse(none.horn)
        assertFalse(none.beep)
        assertFalse(none.lock)
        assertFalse(none.asyncAlerts)
        assertEquals(none, VehicleCapabilities())
    }

    @Test
    fun `every wheel flag is projected onto the flat record`() {
        val projected = VehicleCapabilities.from(allCapabilities())

        assertTrue(projected.headlight)
        assertTrue(projected.horn)
        assertTrue(projected.beep)
        assertTrue(projected.ledStrip)
        assertTrue(projected.decorativeLights)
        assertTrue(projected.rideModes)
        assertTrue(projected.maxSpeed)
        assertTrue(projected.tiltback)
        assertTrue(projected.pedalSensitivity)
        assertTrue(projected.pedalHorizontal)
        assertTrue(projected.calibration)
        assertTrue(projected.powerOff)
        assertTrue(projected.volume)
        assertTrue(projected.playSound)
        assertTrue(projected.pinUnlock)
        assertTrue(projected.asyncAlerts)
        // A wheel does not advertise a lock it cannot perform.
        assertFalse(projected.lock)
    }

    @Test
    fun `a wheel capability that is false stays false`() {
        val onlyLights = WheelCapabilities(
            headlight = true,
            horn = false,
            beep = false,
            ledStrip = false,
            decorativeLights = false,
            rideModes = false,
            maxSpeed = false,
            tiltback = false,
            pedalSensitivity = false,
            pedalHorizontal = false,
            calibration = false,
            powerOff = false,
            volume = false,
            playSound = false,
            pinUnlock = false,
            asyncAlerts = false,
        )

        assertEquals(VehicleCapabilities.NONE.copy(headlight = true), VehicleCapabilities.from(onlyLights))
    }
}
