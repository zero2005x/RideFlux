/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.domain.repository

import com.rideflux.domain.connection.ConnectionState
import com.rideflux.domain.device.PlevCategory
import com.rideflux.domain.telemetry.WheelTelemetry
import com.rideflux.domain.vehicle.FakeScooterConnection
import com.rideflux.domain.vehicle.FakeWheelConnection
import com.rideflux.domain.vehicle.Provenanced
import com.rideflux.domain.vehicle.VehicleReadiness
import com.rideflux.domain.vehicle.VehicleTelemetry
import com.rideflux.domain.vehicle.WHEEL_ADDRESS
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class PlevConnectionHandleTest {

    private val wheel = FakeWheelConnection()
    private val scooter = FakeScooterConnection()

    @Test
    fun `an owning wheel handle releases its one reference once across both entry points`() = runTest {
        val handle = PlevConnectionHandle.Wheel(wheel, WHEEL_ADDRESS)

        handle.close()
        handle.close()
        handle.connection.close()

        assertEquals(1, wheel.closeCount)
    }

    @Test
    fun `closing the shared surface first does not make the handle release again`() = runTest {
        val handle = PlevConnectionHandle.Wheel(wheel, WHEEL_ADDRESS)

        handle.connection.close()
        handle.close()

        assertEquals(1, wheel.closeCount)
    }

    @Test
    fun `a borrowed wheel handle never closes the owner's session`() = runTest {
        val owner = PlevConnectionHandle.Wheel(wheel, WHEEL_ADDRESS)
        val borrowed = PlevConnectionHandle.Wheel.borrowed(wheel, WHEEL_ADDRESS)

        borrowed.close()
        borrowed.close()
        borrowed.connection.close()

        assertEquals("an observer must not release the session", 0, wheel.closeCount)

        owner.close()
        assertEquals(1, wheel.closeCount)
    }

    @Test
    fun `the shared surface keeps its current value in the replay cache`() {
        wheel.state.value = ConnectionState.Ready

        val handle = PlevConnectionHandle.Wheel(wheel, WHEEL_ADDRESS)

        assertEquals(listOf(VehicleReadiness.Ready), handle.connection.readiness.replayCache)
    }

    @Test
    fun `a borrowed handle still reads the live session`() {
        val borrowed = PlevConnectionHandle.Wheel.borrowed(wheel, WHEEL_ADDRESS)
        wheel.state.value = ConnectionState.Ready
        wheel.telemetry.value = WheelTelemetry(timestampMillis = 1_000L, speedKmh = 22f)

        assertEquals(ConnectionState.Ready, borrowed.state.value)
        assertEquals(ConnectionState.Ready, borrowed.connection.state.value)
        assertEquals(
            VehicleTelemetry.Wheel(Provenanced.measured(WheelTelemetry(timestampMillis = 1_000L, speedKmh = 22f))),
            borrowed.connection.telemetry.value,
        )
    }

    @Test
    fun `an owning scooter handle releases once and a borrowed one releases nothing`() = runTest {
        val owner = PlevConnectionHandle.Scooter(scooter)
        val borrowed = PlevConnectionHandle.Scooter.borrowed(scooter)

        borrowed.close()
        owner.close()
        owner.close()

        assertEquals(1, scooter.closeCount)
    }

    @Test
    fun `both handle kinds expose the common surface and the legacy accessors`() {
        wheel.state.value = ConnectionState.Ready
        scooter.state.value = ConnectionState.Connecting

        val wheelHandle = PlevConnectionHandle.Wheel(wheel, WHEEL_ADDRESS)
        val scooterHandle = PlevConnectionHandle.Scooter(scooter)

        assertEquals(WHEEL_ADDRESS, wheelHandle.address)
        assertEquals(ConnectionState.Ready, wheelHandle.state.value)
        assertEquals(PlevCategory.WHEEL, wheelHandle.connection.category)
        assertSame(wheel, wheelHandle.wheel)

        assertEquals(FakeScooterConnection.ADDRESS, scooterHandle.address)
        assertEquals(ConnectionState.Connecting, scooterHandle.state.value)
        assertEquals(PlevCategory.SCOOTER, scooterHandle.connection.category)
        assertSame(scooter, scooterHandle.scooter)
    }

    @Test
    fun `a scooter surface starts unavailable and reports the device identity`() {
        val handle = PlevConnectionHandle.Scooter(scooter)

        assertEquals(
            VehicleTelemetry.Unavailable(PlevCategory.SCOOTER),
            handle.connection.telemetry.value,
        )
        assertEquals(FakeScooterConnection.ADDRESS, handle.connection.identity.value?.address)
        assertEquals("ES2", handle.connection.identity.value?.model)
    }
}
