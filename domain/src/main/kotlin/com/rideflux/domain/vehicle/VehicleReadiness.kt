/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.domain.vehicle

import com.rideflux.domain.connection.ConnectionState
import com.rideflux.domain.connection.MiRegistrationState
import com.rideflux.domain.connection.ScooterHandshakeState

/**
 * What the vehicle is waiting for before its data and controls are usable.
 *
 * The point of the type is that a screen can render "nobody is blocking me",
 * "wait, the vehicle needs something" and "in progress" without knowing
 * whether the connected device is a wheel or a scooter.
 *
 * A terminal connection ([ConnectionState.Disconnected] or
 * [ConnectionState.Failed]) always reports [Idle]: a dead link is not waiting
 * for the rider, and a stale native handshake value must never keep a countdown
 * alive on screen.
 */
sealed interface VehicleReadiness {

    /** Nothing is connected, or the session ended. */
    data object Idle : VehicleReadiness

    /** Link-up or handshake in progress; the rider does nothing. */
    data object Connecting : VehicleReadiness

    /** The vehicle is blocked on an explicit rider action. */
    data class AwaitingUserAction(val action: UserAction) : VehicleReadiness {
        /** Which action the rider has to perform. */
        enum class UserAction {
            /** Confirm the pairing on the vehicle itself. */
            CONFIRMATION,

            /** Grant the app consent to register with the vendor cloud/link. */
            REGISTRATION,

            /** Press the vehicle's power button so it accepts registration. */
            POWER_BUTTON,
        }
    }

    /** Telemetry and the category's supported controls are available. */
    data object Ready : VehicleReadiness

    companion object {
        /**
         * A wheel reports [Ready] once its handshake completed and [Idle]
         * when no session is live; the intermediate link states report
         * [Connecting].
         */
        fun fromWheel(state: ConnectionState): VehicleReadiness = when (state) {
            ConnectionState.Disconnected, is ConnectionState.Failed -> Idle
            ConnectionState.Ready -> Ready
            ConnectionState.Connecting,
            ConnectionState.ScooterHandshaking,
            is ConnectionState.Handshaking -> Connecting
        }

        /**
         * Maps the native retail handshake and the vendor registration states
         * into the common readiness, so the two profiles render the same way.
         *
         * The native states stay on [VehicleConnection.Scooter]; this function
         * is the only place they are interpreted.
         */
        fun fromScooter(
            state: ConnectionState,
            handshake: ScooterHandshakeState,
            registration: MiRegistrationState,
        ): VehicleReadiness {
            if (state is ConnectionState.Failed || state == ConnectionState.Disconnected) return Idle
            return when {
                registration == MiRegistrationState.CONSENT_REQUIRED ->
                    AwaitingUserAction(AwaitingUserAction.UserAction.REGISTRATION)
                registration == MiRegistrationState.WAITING_FOR_POWER_BUTTON ->
                    AwaitingUserAction(AwaitingUserAction.UserAction.POWER_BUTTON)
                handshake == ScooterHandshakeState.WAITING_FOR_USER_CONFIRMATION ||
                    handshake == ScooterHandshakeState.AWAITING_PAIRING_ACCEPTANCE ->
                    AwaitingUserAction(AwaitingUserAction.UserAction.CONFIRMATION)
                state == ConnectionState.Ready -> Ready
                else -> Connecting
            }
        }

        /** A BMS is readable once connected and idle otherwise; it never asks the rider anything. */
        fun fromBms(state: ConnectionState): VehicleReadiness =
            if (state == ConnectionState.Ready) Ready else Idle
    }
}
