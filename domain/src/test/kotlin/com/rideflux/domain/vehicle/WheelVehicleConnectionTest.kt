/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.domain.vehicle

import com.rideflux.domain.command.BlockedReason
import com.rideflux.domain.command.CommandOutcome
import com.rideflux.domain.command.WheelCommand
import com.rideflux.domain.connection.ConnectionState
import com.rideflux.domain.device.PlevCategory
import com.rideflux.domain.telemetry.WheelAlert
import com.rideflux.domain.telemetry.WheelTelemetry
import com.rideflux.domain.wheel.WheelFamily
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WheelVehicleConnectionTest {

    private val wheel = FakeWheelConnection()
    private val connection = WheelVehicleConnection(wheel, WHEEL_ADDRESS)

    @Test
    fun `the surface reports the address and category it was opened for`() {
        assertEquals(WHEEL_ADDRESS, connection.address)
        assertEquals(PlevCategory.WHEEL, connection.category)
    }

    @Test
    fun `telemetry starts unavailable instead of the typed empty sentinel`() {
        assertEquals(WheelTelemetry.EMPTY, wheel.telemetry.value)
        assertEquals(
            VehicleTelemetry.Unavailable(PlevCategory.WHEEL),
            connection.telemetry.value,
        )
    }

    @Test
    fun `a snapshot without a timestamp never becomes valid telemetry`() {
        // A codec that publishes a frame but cannot stamp it is still "no
        // data" at the common surface.
        wheel.telemetry.value = WheelTelemetry(timestampMillis = 0L, speedKmh = 30f)

        assertEquals(
            VehicleTelemetry.Unavailable(PlevCategory.WHEEL),
            connection.telemetry.value,
        )
    }

    @Test
    fun `a decoded frame is published as measured wheel telemetry`() {
        val frame = WheelTelemetry(timestampMillis = 2_000L, speedKmh = 31f)
        wheel.telemetry.value = frame

        val published = connection.telemetry.value as VehicleTelemetry.Wheel
        assertEquals(frame, published.value.value)
        assertEquals(VehicleProvenance.MEASURED, published.value.provenance)
    }

    @Test
    fun `telemetry emissions follow the typed flow`() = runTest {
        val seen = mutableListOf<VehicleTelemetry>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            connection.telemetry.collect { seen += it }
        }

        wheel.telemetry.value = WheelTelemetry(timestampMillis = 1_000L, speedKmh = 10f)
        wheel.telemetry.value = WheelTelemetry(timestampMillis = 2_000L, speedKmh = 20f)
        job.cancel()

        assertEquals(3, seen.size)
        assertEquals(VehicleTelemetry.Unavailable(PlevCategory.WHEEL), seen[0])
        assertEquals(10f, (seen[1] as VehicleTelemetry.Wheel).value.value.speedKmh)
        assertEquals(20f, (seen[2] as VehicleTelemetry.Wheel).value.value.speedKmh)
    }

    @Test
    fun `identity is unknown until the handshake publishes it`() {
        assertNull(connection.identity.value)

        wheel.identity.value = wheelIdentity()

        val identity = connection.identity.value
        assertEquals(WHEEL_ADDRESS, identity?.address)
        assertEquals(PlevCategory.WHEEL, identity?.category)
        assertEquals("Sherman S", identity?.model)
        assertEquals(WheelFamily.G, identity?.family)
        assertEquals("SN-1", identity?.serial)
        assertEquals("001.0.58", identity?.firmware)
    }

    @Test
    fun `capabilities fail closed before the handshake and follow it afterwards`() {
        assertEquals(VehicleCapabilities.NONE, connection.capabilities.value)

        wheel.capabilities.value = allCapabilities()

        assertTrue(connection.capabilities.value.headlight)
        assertTrue(connection.capabilities.value.asyncAlerts)
        assertFalse(connection.capabilities.value.lock)
    }

    @Test
    fun `readiness follows the wheel lifecycle`() {
        assertEquals(VehicleReadiness.Idle, connection.readiness.value)

        wheel.state.value = ConnectionState.Connecting
        assertEquals(VehicleReadiness.Connecting, connection.readiness.value)

        wheel.state.value = ConnectionState.Handshaking(WheelFamily.G)
        assertEquals(VehicleReadiness.Connecting, connection.readiness.value)

        wheel.state.value = ConnectionState.Ready
        assertEquals(VehicleReadiness.Ready, connection.readiness.value)

        wheel.state.value = ConnectionState.Failed(ConnectionState.Failed.Reason.BLE_LINK_LOST)
        assertEquals(VehicleReadiness.Idle, connection.readiness.value)
    }

    @Test
    fun `readiness emits on every lifecycle change`() = runTest {
        val seen = mutableListOf<VehicleReadiness>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            connection.readiness.collect { seen += it }
        }

        wheel.state.value = ConnectionState.Connecting
        wheel.state.value = ConnectionState.Ready
        wheel.state.value = ConnectionState.Disconnected
        job.cancel()

        assertEquals(
            listOf(
                VehicleReadiness.Idle,
                VehicleReadiness.Connecting,
                VehicleReadiness.Ready,
                VehicleReadiness.Idle,
            ),
            seen,
        )
    }

    @Test
    fun `alerts are the typed wheel stream`() = runTest {
        val alert = WheelAlert.TiltBack(timestampMillis = 1_000L, speedKmh = 40f, limit = 35f)
        wheel.alerts.emit(alert)

        assertEquals(alert, connection.alerts.first())
    }

    @Test
    fun `a wheel command is forwarded to the typed connection`() = runTest {
        val outcome = connection.dispatch(VehicleCommand.Wheel(WheelCommand.Beep))

        assertEquals(VehicleCommandOutcome.Success, outcome)
        assertEquals(listOf<WheelCommand>(WheelCommand.Beep), wheel.dispatched)
    }

    @Test
    fun `a scooter command is unsupported and writes nothing`() = runTest {
        val command = VehicleCommand.Scooter.Lock

        val outcome = connection.dispatch(command)

        assertEquals(VehicleCommandOutcome.Unsupported(command), outcome)
        assertTrue("a wrong-category command must not reach the wheel", wheel.dispatched.isEmpty())
    }

    @Test
    fun `typed control outcomes keep their shape or ride along as device outcomes`() = runTest {
        val beep = VehicleCommand.Wheel(WheelCommand.Beep)

        wheel.outcome = CommandOutcome.Unsupported(WheelCommand.Beep)
        assertEquals(VehicleCommandOutcome.Unsupported(beep), connection.dispatch(beep))

        wheel.outcome = CommandOutcome.Blocked(WheelCommand.PowerOff, BlockedReason.Moving)
        val powerOff = VehicleCommand.Wheel(WheelCommand.PowerOff)
        val blocked = connection.dispatch(powerOff)
        assertTrue(blocked is VehicleCommandOutcome.DeviceOutcome)
        blocked as VehicleCommandOutcome.DeviceOutcome
        assertEquals(powerOff, blocked.command)
        assertEquals(CommandOutcome.Blocked(WheelCommand.PowerOff, BlockedReason.Moving), blocked.outcome)

        wheel.outcome = CommandOutcome.InvalidArgument(WheelCommand.Beep, "out of range")
        val invalid = connection.dispatch(beep)
        assertTrue(invalid is VehicleCommandOutcome.DeviceOutcome)
        invalid as VehicleCommandOutcome.DeviceOutcome
        assertEquals(beep, invalid.command)
        assertTrue(invalid.outcome is CommandOutcome.InvalidArgument)

        val failure = IllegalStateException("write failed")
        wheel.outcome = CommandOutcome.TransportError(WheelCommand.Beep, failure)
        val transport = connection.dispatch(beep)
        assertTrue(transport is VehicleCommandOutcome.DeviceOutcome)
        transport as VehicleCommandOutcome.DeviceOutcome
        assertSame(failure, (transport.outcome as CommandOutcome.TransportError).cause)
    }

    @Test
    fun `close releases the typed connection exactly once`() = runTest {
        connection.close()
        connection.close()

        assertEquals(1, wheel.closeCount)
    }
}
