/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.domain.vehicle

import com.rideflux.domain.device.PlevCategory
import com.rideflux.domain.telemetry.BmsFrame
import com.rideflux.domain.telemetry.ScooterTelemetry
import com.rideflux.domain.telemetry.SmartBmsTelemetry
import com.rideflux.domain.telemetry.WheelTelemetry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class VehicleTelemetryTest {

    @Test
    fun `every category starts at unavailable with its own category`() {
        for (category in PlevCategory.values()) {
            val initial = VehicleTelemetry.initialFor(category)
            assertEquals(VehicleTelemetry.Unavailable(category), initial)
            assertEquals(category, initial.category)
        }
    }

    @Test
    fun `a wheel snapshot keeps its category and provenance`() {
        val snapshot = WheelTelemetry(timestampMillis = 1_000L, speedKmh = 24f)
        val telemetry = VehicleTelemetry.Wheel(Provenanced.measured(snapshot))

        assertEquals(PlevCategory.WHEEL, telemetry.category)
        assertEquals(snapshot, telemetry.value.value)
        assertEquals(VehicleProvenance.MEASURED, telemetry.value.provenance)
    }

    @Test
    fun `a scooter snapshot keeps its category and provenance`() {
        val snapshot = ScooterTelemetry(timestampMillis = 1_000L, speedKmh = 12f)
        val telemetry = VehicleTelemetry.Scooter(Provenanced.measured(snapshot))

        assertEquals(PlevCategory.SCOOTER, telemetry.category)
        assertEquals(snapshot, telemetry.value.value)
        assertEquals(VehicleProvenance.MEASURED, telemetry.value.provenance)
    }

    @Test
    fun `a bms variant wraps only the interpretation and leaves raw bytes unwrapped`() {
        val raw = BmsFrame.Raw(typeCode = 0x03, subIndex = 0, bytes = listOf(0x01, 0x02))
        val decoded = SmartBmsTelemetry(timestampMillis = 1_000L, totalVoltageV = 84f)
        val telemetry = VehicleTelemetry.Bms(
            decoded = Provenanced(decoded, VehicleProvenance.UNVERIFIED_PROTOCOL),
            raw = listOf(raw),
        )

        assertEquals(PlevCategory.BMS, telemetry.category)
        assertEquals(VehicleProvenance.UNVERIFIED_PROTOCOL, telemetry.decoded?.provenance)
        assertEquals(decoded, telemetry.decoded?.value)
        assertEquals(listOf<BmsFrame>(raw), telemetry.raw)
    }

    @Test
    fun `a bms with no interpretation still carries the observed bytes`() {
        val raw = BmsFrame.Raw(typeCode = 0x04, subIndex = 1, bytes = listOf(0x7f))
        val telemetry = VehicleTelemetry.Bms(decoded = null, raw = listOf(raw))

        assertNull(telemetry.decoded)
        assertEquals(listOf<BmsFrame>(raw), telemetry.raw)
    }

    @Test
    fun `unavailable is never a valid frame`() {
        val unavailable: VehicleTelemetry = VehicleTelemetry.Unavailable(PlevCategory.WHEEL)

        assertEquals(PlevCategory.WHEEL, unavailable.category)
        // The only "no data" representation: it cannot be confused with a
        // wheel snapshot, which is a different variant.
        assertFalse(unavailable is VehicleTelemetry.Wheel)
        assertFalse(unavailable is VehicleTelemetry.Scooter)
    }
}
