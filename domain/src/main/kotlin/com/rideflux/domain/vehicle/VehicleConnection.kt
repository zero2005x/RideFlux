/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.domain.vehicle

import com.rideflux.domain.connection.ConnectionState
import com.rideflux.domain.connection.MiRegistrationState
import com.rideflux.domain.connection.ScooterConnection
import com.rideflux.domain.connection.ScooterHandshakeState
import com.rideflux.domain.connection.WheelConnection
import com.rideflux.domain.device.PlevCategory
import com.rideflux.domain.telemetry.WheelAlert
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The single surface every category implements, so a screen never branches on
 * vehicle type to read a value.
 *
 * It carries [address], [category], [identity], [capabilities], [state],
 * [readiness], [telemetry], [dispatch] and [close]. Category-only facts stay on
 * the subinterfaces ([Wheel], [Scooter]) — alerts and the typed wheel handle
 * for a wheel, the native handshake/registration states and the typed scooter
 * handle for a scooter — and a BMS adds nothing today.
 *
 * The existing typed accessors are unchanged beside this surface: nothing that
 * used [WheelConnection] or [ScooterConnection] directly has to move, and no
 * behaviour is re-routed through here yet. That migration, and the removal of
 * the legacy accessors, is a later slice.
 *
 * ### Telemetry
 *
 * [telemetry] is non-null and starts at [VehicleTelemetry.Unavailable]. A
 * category's internal empty sentinel is never published through it.
 *
 * ### Ownership
 *
 * [close] releases this connection's single reference and is idempotent: a
 * second call does nothing. The repository's handle and this connection
 * therefore funnel into one release, and an observer that only borrowed the
 * live connection releases nothing.
 */
interface VehicleConnection {

    /** Stable device identifier (MAC on Android), as reported by the transport. */
    val address: String

    /** Which kind of vehicle this is; never inferred from telemetry. */
    val category: PlevCategory

    /** Identity resolved by the category's handshake; `null` until it is known. */
    val identity: StateFlow<VehicleIdentity?>

    /**
     * Advertised capabilities. Non-null and fail-closed: [VehicleCapabilities.NONE]
     * until the device publishes its matrix, so a control is never enabled on a
     * guess.
     */
    val capabilities: StateFlow<VehicleCapabilities>

    /** Lifecycle of the underlying link, unchanged from the typed layer. */
    val state: StateFlow<ConnectionState>

    /** What the vehicle is waiting for; see [VehicleReadiness]. */
    val readiness: StateFlow<VehicleReadiness>

    /** The one telemetry value for this connection; never `null`. */
    val telemetry: StateFlow<VehicleTelemetry>

    /**
     * Send [command] to this vehicle.
     *
     * A command addressed to a different category returns
     * [VehicleCommandOutcome.Unsupported] and writes nothing; it does not throw.
     * Cancellation is always propagated, as in the typed layers.
     */
    suspend fun dispatch(command: VehicleCommand): VehicleCommandOutcome

    /** Releases this connection's reference once; a second call is a no-op. */
    suspend fun close()

    /** Category-only additions for a wheel. */
    interface Wheel : VehicleConnection {

        /** The typed wheel connection; the legacy accessors live here. */
        val wheel: WheelConnection

        /** Asynchronous safety alerts, unchanged from the typed layer. */
        val alerts: SharedFlow<WheelAlert>
    }

    /** Category-only additions for a scooter. */
    interface Scooter : VehicleConnection {

        /** The typed scooter connection; the legacy accessors live here. */
        val scooter: ScooterConnection

        /** Native retail pairing progress. */
        val handshakeState: StateFlow<ScooterHandshakeState>

        /** Vendor registration progress (consent, power button). */
        val registrationState: StateFlow<MiRegistrationState>
    }
}
