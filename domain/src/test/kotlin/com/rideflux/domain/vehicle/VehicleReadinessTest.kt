/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.domain.vehicle

import com.rideflux.domain.connection.ConnectionState
import com.rideflux.domain.connection.MiRegistrationState
import com.rideflux.domain.connection.ScooterHandshakeState
import com.rideflux.domain.vehicle.VehicleReadiness.AwaitingUserAction.UserAction
import com.rideflux.domain.wheel.WheelFamily
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VehicleReadinessTest {

    // ---- Wheel ----------------------------------------------------------

    @Test
    fun `a wheel reports ready or idle plus a connecting transient`() {
        assertEquals(VehicleReadiness.Ready, VehicleReadiness.fromWheel(ConnectionState.Ready))
        assertEquals(VehicleReadiness.Idle, VehicleReadiness.fromWheel(ConnectionState.Disconnected))
        assertEquals(
            VehicleReadiness.Idle,
            VehicleReadiness.fromWheel(ConnectionState.Failed(ConnectionState.Failed.Reason.BLE_LINK_LOST)),
        )
        assertEquals(VehicleReadiness.Connecting, VehicleReadiness.fromWheel(ConnectionState.Connecting))
        assertEquals(
            VehicleReadiness.Connecting,
            VehicleReadiness.fromWheel(ConnectionState.Handshaking(WheelFamily.G)),
        )
        assertEquals(
            VehicleReadiness.Connecting,
            VehicleReadiness.fromWheel(ConnectionState.ScooterHandshaking),
        )
    }

    @Test
    fun `a wheel never asks the rider for an action`() {
        val allStates = listOf(
            ConnectionState.Disconnected,
            ConnectionState.Connecting,
            ConnectionState.ScooterHandshaking,
            ConnectionState.Handshaking(WheelFamily.G),
            ConnectionState.Ready,
            ConnectionState.Failed(ConnectionState.Failed.Reason.INTERNAL),
        )

        for (state in allStates) {
            val readiness = VehicleReadiness.fromWheel(state)
            assertTrue(
                "wheel state $state must not await a user action, got $readiness",
                readiness !is VehicleReadiness.AwaitingUserAction,
            )
        }
    }

    // ---- Scooter --------------------------------------------------------

    @Test
    fun `the native retail handshake maps to a confirmation wait`() {
        assertEquals(
            VehicleReadiness.AwaitingUserAction(UserAction.CONFIRMATION),
            scooter(handshake = ScooterHandshakeState.WAITING_FOR_USER_CONFIRMATION),
        )
        assertEquals(
            VehicleReadiness.AwaitingUserAction(UserAction.CONFIRMATION),
            scooter(handshake = ScooterHandshakeState.AWAITING_PAIRING_ACCEPTANCE),
        )
    }

    @Test
    fun `vendor registration maps to consent and power-button waits`() {
        assertEquals(
            VehicleReadiness.AwaitingUserAction(UserAction.REGISTRATION),
            scooter(registration = MiRegistrationState.CONSENT_REQUIRED),
        )
        assertEquals(
            VehicleReadiness.AwaitingUserAction(UserAction.POWER_BUTTON),
            scooter(registration = MiRegistrationState.WAITING_FOR_POWER_BUTTON),
        )
    }

    @Test
    fun `the scooter handshake start and registration work are connecting states`() {
        for (handshake in listOf(
            ScooterHandshakeState.UNBONDED,
            ScooterHandshakeState.REQUESTING_BLE_RANDOM,
        )) {
            assertEquals(VehicleReadiness.Connecting, scooter(handshake = handshake))
        }
        assertEquals(VehicleReadiness.Connecting, scooter(registration = MiRegistrationState.AUTHENTICATING))
        assertEquals(VehicleReadiness.Connecting, scooter(handshake = ScooterHandshakeState.PAIRING_COMPLETE))
    }

    @Test
    fun `a ready scooter reports ready once nothing is waiting`() {
        assertEquals(
            VehicleReadiness.Ready,
            scooter(state = ConnectionState.Ready, handshake = ScooterHandshakeState.READY_FOR_TELEMETRY),
        )
    }

    @Test
    fun `a terminal scooter session reports idle instead of a stale wait`() {
        assertEquals(
            VehicleReadiness.Idle,
            VehicleReadiness.fromScooter(
                state = ConnectionState.Failed(ConnectionState.Failed.Reason.AUTHENTICATION_FAILED),
                handshake = ScooterHandshakeState.WAITING_FOR_USER_CONFIRMATION,
                registration = MiRegistrationState.CONSENT_REQUIRED,
            ),
        )
        assertEquals(
            VehicleReadiness.Idle,
            VehicleReadiness.fromScooter(
                state = ConnectionState.Disconnected,
                handshake = ScooterHandshakeState.READY_FOR_TELEMETRY,
                registration = MiRegistrationState.NOT_REQUIRED,
            ),
        )
    }

    // ---- BMS ------------------------------------------------------------

    @Test
    fun `a bms is ready once connected and idle otherwise`() {
        assertEquals(VehicleReadiness.Ready, VehicleReadiness.fromBms(ConnectionState.Ready))
        assertEquals(VehicleReadiness.Idle, VehicleReadiness.fromBms(ConnectionState.Disconnected))
        assertEquals(VehicleReadiness.Idle, VehicleReadiness.fromBms(ConnectionState.Connecting))
        assertEquals(
            VehicleReadiness.Idle,
            VehicleReadiness.fromBms(ConnectionState.Failed(ConnectionState.Failed.Reason.GATT_ERROR)),
        )
    }

    private fun scooter(
        state: ConnectionState = ConnectionState.ScooterHandshaking,
        handshake: ScooterHandshakeState = ScooterHandshakeState.UNBONDED,
        registration: MiRegistrationState = MiRegistrationState.NOT_REQUIRED,
    ): VehicleReadiness = VehicleReadiness.fromScooter(state, handshake, registration)
}
