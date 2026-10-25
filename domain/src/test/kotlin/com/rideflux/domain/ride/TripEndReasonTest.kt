/*
 * Copyright (C) 2026 RideFlux project contributors.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.domain.ride

import com.rideflux.domain.device.PlevCategory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TripEndReasonTest {

    @Test
    fun `every end reason survives a persistence round trip`() {
        for (reason in TripEndReason.entries) {
            assertEquals(reason, TripEndReason.fromStored(reason.name))
        }
        assertEquals(6, TripEndReason.entries.size)
    }

    @Test
    fun `an unrecorded or unrecognised end reason is not invented`() {
        assertNull(TripEndReason.fromStored(null))
        assertNull(TripEndReason.fromStored(""))
        assertNull(TripEndReason.fromStored("gokart"))
        assertNull(TripEndReason.fromStored("user"))
    }

    @Test
    fun `every vehicle category survives a persistence round trip`() {
        for (category in TripVehicleCategory.entries) {
            assertEquals(category, TripVehicleCategory.fromStored(category.name))
        }
        assertEquals(
            listOf("WHEEL", "SCOOTER", "UNKNOWN"),
            TripVehicleCategory.entries.map { it.name },
        )
    }

    @Test
    fun `an unknown stored category degrades to UNKNOWN rather than to a wheel`() {
        assertEquals(TripVehicleCategory.UNKNOWN, TripVehicleCategory.fromStored(null))
        assertEquals(TripVehicleCategory.UNKNOWN, TripVehicleCategory.fromStored(""))
        assertEquals(TripVehicleCategory.UNKNOWN, TripVehicleCategory.fromStored("gokart"))
        assertEquals(TripVehicleCategory.UNKNOWN, TripVehicleCategory.fromStored("wheel"))
    }

    @Test
    fun `a BMS can never own a trip`() {
        assertEquals(TripVehicleCategory.WHEEL, PlevCategory.WHEEL.toTripVehicleCategory())
        assertEquals(TripVehicleCategory.SCOOTER, PlevCategory.SCOOTER.toTripVehicleCategory())
        assertNull(PlevCategory.BMS.toTripVehicleCategory())
    }
}
