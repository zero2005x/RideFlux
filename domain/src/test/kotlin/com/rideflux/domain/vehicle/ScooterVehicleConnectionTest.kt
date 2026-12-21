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
import com.rideflux.domain.connection.MiRegistrationState
import com.rideflux.domain.connection.ScooterHandshakeState
import com.rideflux.domain.device.PlevCategory
import com.rideflux.domain.telemetry.ScooterTelemetry
import com.rideflux.domain.vehicle.VehicleReadiness.AwaitingUserAction.UserAction
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
class ScooterVehicleConnectionTest {

    private val scooter = FakeScooterConnection()
    private val connection = ScooterVehicleConnection(scooter)

    @Test
    fun `the surface reports the discovered address and category`() {
        assertEquals(FakeScooterConnection.ADDRESS, connection.address)
        assertEquals(PlevCategory.SCOOTER, connection.category)
    }

    @Test
    fun `identity comes from the discovered device`() {
        val identity = connection.identity.value

        assertEquals(FakeScooterConnection.ADDRESS, identity?.address)
        assertEquals(PlevCategory.SCOOTER, identity?.category)
        assertEquals("ES2", identity?.model)
        assertNull(identity?.family)
        assertNull(identity?.serial)
        assertNull(identity?.firmware)
    }

    @Test
    fun `telemetry starts unavailable and a frame becomes measured scooter telemetry`() {
        assertEquals(
            VehicleTelemetry.Unavailable(PlevCategory.SCOOTER),
            connection.telemetry.value,
        )

        val frame = ScooterTelemetry(timestampMillis = 1_000L, speedKmh = 15f)
        scooter.telemetry.value = frame

        val published = connection.telemetry.value as VehicleTelemetry.Scooter
        assertEquals(frame, published.value.value)
        assertEquals(VehicleProvenance.MEASURED, published.value.provenance)
    }

    @Test
    fun `capabilities advertise only a verified lock profile`() {
        assertEquals(VehicleCapabilities.NONE, connection.capabilities.value)

        val verified = ScooterVehicleConnection(FakeScooterConnection(lockSupported = true))

        assertTrue(verified.capabilities.value.lock)
        assertFalse("a scooter exposes no light command today", verified.capabilities.value.headlight)
        assertFalse(verified.capabilities.value.horn)
        assertFalse(verified.capabilities.value.maxSpeed)
        assertFalse(verified.capabilities.value.asyncAlerts)
    }

    @Test
    fun `readiness maps the native handshake and registration states`() {
        scooter.state.value = ConnectionState.ScooterHandshaking
        assertEquals(VehicleReadiness.Connecting, connection.readiness.value)

        scooter.handshakeState.value = ScooterHandshakeState.WAITING_FOR_USER_CONFIRMATION
        assertEquals(
            VehicleReadiness.AwaitingUserAction(UserAction.CONFIRMATION),
            connection.readiness.value,
        )

        scooter.handshakeState.value = ScooterHandshakeState.READY_FOR_TELEMETRY
        scooter.state.value = ConnectionState.Ready
        assertEquals(VehicleReadiness.Ready, connection.readiness.value)

        scooter.registrationState.value = MiRegistrationState.CONSENT_REQUIRED
        assertEquals(
            VehicleReadiness.AwaitingUserAction(UserAction.REGISTRATION),
            connection.readiness.value,
        )

        scooter.registrationState.value = MiRegistrationState.WAITING_FOR_POWER_BUTTON
        assertEquals(
            VehicleReadiness.AwaitingUserAction(UserAction.POWER_BUTTON),
            connection.readiness.value,
        )

        scooter.registrationState.value = MiRegistrationState.AUTHENTICATING
        assertEquals(VehicleReadiness.Ready, connection.readiness.value)

        scooter.state.value = ConnectionState.Failed(ConnectionState.Failed.Reason.AUTHENTICATION_FAILED)
        assertEquals(VehicleReadiness.Idle, connection.readiness.value)
    }

    @Test
    fun `readiness emits when any native state changes`() = runTest {
        val seen = mutableListOf<VehicleReadiness>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            connection.readiness.collect { seen += it }
        }

        scooter.state.value = ConnectionState.ScooterHandshaking
        scooter.handshakeState.value = ScooterHandshakeState.WAITING_FOR_USER_CONFIRMATION
        scooter.state.value = ConnectionState.Ready
        scooter.handshakeState.value = ScooterHandshakeState.READY_FOR_TELEMETRY
        job.cancel()

        assertEquals(
            listOf(
                VehicleReadiness.Idle,
                VehicleReadiness.Connecting,
                VehicleReadiness.AwaitingUserAction(UserAction.CONFIRMATION),
                // The link going Ready while the handshake still waits for the
                // rider is the same readiness, so it is not re-emitted.
                VehicleReadiness.Ready,
            ),
            seen,
        )
    }

    @Test
    fun `lock and unlock are forwarded to the typed connection`() = runTest {
        assertEquals(VehicleCommandOutcome.Success, connection.dispatch(VehicleCommand.Scooter.Lock))
        assertEquals(VehicleCommandOutcome.Success, connection.dispatch(VehicleCommand.Scooter.Unlock))

        assertEquals(1, scooter.lockCalls)
        assertEquals(1, scooter.unlockCalls)
    }

    @Test
    fun `a wheel command is unsupported and writes nothing`() = runTest {
        scooter.state.value = ConnectionState.Ready
        val command = VehicleCommand.Wheel(WheelCommand.Beep)

        val outcome = connection.dispatch(command)

        assertEquals(VehicleCommandOutcome.Unsupported(command), outcome)
        assertEquals("a wrong-category command must not lock", 0, scooter.lockCalls)
        assertEquals("a wrong-category command must not unlock", 0, scooter.unlockCalls)
    }

    @Test
    fun `typed control outcomes keep their shape or ride along as device outcomes`() = runTest {
        val lock = VehicleCommand.Scooter.Lock

        scooter.lockOutcome = CommandOutcome.Unsupported(WheelCommand.Raw(byteArrayOf(0x70)))
        assertEquals(VehicleCommandOutcome.Unsupported(lock), connection.dispatch(lock))

        scooter.lockOutcome = CommandOutcome.Blocked(WheelCommand.Raw(byteArrayOf(0x70)), BlockedReason.Moving)
        val blocked = connection.dispatch(lock)
        assertTrue(blocked is VehicleCommandOutcome.DeviceOutcome)
        blocked as VehicleCommandOutcome.DeviceOutcome
        assertEquals(lock, blocked.command)
        assertEquals(
            CommandOutcome.Blocked(WheelCommand.Raw(byteArrayOf(0x70)), BlockedReason.Moving),
            blocked.outcome,
        )

        scooter.lockOutcome = CommandOutcome.InvalidArgument(WheelCommand.Raw(byteArrayOf(0x70)), "out of range")
        val invalid = connection.dispatch(lock)
        assertTrue(invalid is VehicleCommandOutcome.DeviceOutcome)
        invalid as VehicleCommandOutcome.DeviceOutcome
        assertEquals(lock, invalid.command)
        assertTrue(invalid.outcome is CommandOutcome.InvalidArgument)

        val failure = IllegalStateException("write failed")
        scooter.unlockOutcome = CommandOutcome.TransportError(WheelCommand.Raw(byteArrayOf(0x71)), failure)
        val transport = connection.dispatch(VehicleCommand.Scooter.Unlock)
        assertTrue(transport is VehicleCommandOutcome.DeviceOutcome)
        transport as VehicleCommandOutcome.DeviceOutcome
        assertSame(failure, (transport.outcome as CommandOutcome.TransportError).cause)
    }

    @Test
    fun `close releases the typed connection once even through the shared surface`() = runTest {
        connection.close()
        connection.close()

        assertEquals(1, scooter.closeCount)
    }
}
