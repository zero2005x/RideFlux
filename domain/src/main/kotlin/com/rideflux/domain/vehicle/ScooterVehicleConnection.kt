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
import com.rideflux.domain.device.PlevCategory
import com.rideflux.domain.telemetry.ScooterTelemetry
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * [VehicleConnection] over a live [ScooterConnection].
 *
 * Like the wheel adapter this only translates: a `null` telemetry snapshot
 * becomes [VehicleTelemetry.Unavailable], the native handshake and
 * registration flows are mapped by [VehicleReadiness.fromScooter], and the
 * capability record advertises the one control a scooter has — lock/unlock,
 * and only when the connection reports a verified write profile.
 *
 * [close] releases exactly one reference of the typed connection and is
 * idempotent; a no-op [release] makes this an observer-only adapter.
 */
class ScooterVehicleConnection(
    override val scooter: ScooterConnection,
    private val release: suspend () -> Unit = { scooter.close() },
) : VehicleConnection.Scooter {

    private val released = AtomicBoolean(false)

    override val address: String get() = scooter.device.address

    override val category: PlevCategory get() = PlevCategory.SCOOTER

    override val state: StateFlow<ConnectionState> get() = scooter.state

    override val handshakeState: StateFlow<ScooterHandshakeState> get() = scooter.handshakeState

    override val registrationState: StateFlow<MiRegistrationState> get() = scooter.registrationState

    /**
     * Discovery already resolved the address and the model, so the identity is
     * known from the moment the connection exists; the handshake adds no
     * further identity fields for a scooter.
     */
    override val identity: StateFlow<VehicleIdentity?> =
        MutableStateFlow<VehicleIdentity?>(VehicleIdentity.fromScooter(scooter.device)).asStateFlow()

    /**
     * The scooter command set is lock/unlock, and lock stays closed unless the
     * connection reports a verified write profile. Everything else is `false`
     * — the scooter exposes no light, horn or tuning command today.
     */
    override val capabilities: StateFlow<VehicleCapabilities> = MutableStateFlow(
        VehicleCapabilities.NONE.copy(lock = scooter.lockSupported),
    ).asStateFlow()

    override val readiness: StateFlow<VehicleReadiness> = DerivedStateFlow(
        read = {
            VehicleReadiness.fromScooter(
                state = scooter.state.value,
                handshake = scooter.handshakeState.value,
                registration = scooter.registrationState.value,
            )
        },
        changes = {
            combine(scooter.state, scooter.handshakeState, scooter.registrationState) { state, handshake, registration ->
                VehicleReadiness.fromScooter(state, handshake, registration)
            }.distinctUntilChanged()
        },
    )

    override val telemetry: StateFlow<VehicleTelemetry> = DerivedStateFlow(
        read = { publish(scooter.telemetry.value) },
        changes = { scooter.telemetry.map(::publish).distinctUntilChanged() },
    )

    override suspend fun dispatch(command: VehicleCommand): VehicleCommandOutcome = when (command) {
        is VehicleCommand.Scooter.Lock -> VehicleCommandOutcome.from(command, scooter.lock())
        is VehicleCommand.Scooter.Unlock -> VehicleCommandOutcome.from(command, scooter.unlock())
        // A wheel command addressed to a scooter is rejected before any write.
        is VehicleCommand.Wheel -> VehicleCommandOutcome.Unsupported(command)
    }

    override suspend fun close() {
        if (!released.compareAndSet(false, true)) return
        release()
    }

    private companion object {
        fun publish(snapshot: ScooterTelemetry?): VehicleTelemetry =
            if (snapshot == null) {
                VehicleTelemetry.Unavailable(PlevCategory.SCOOTER)
            } else {
                VehicleTelemetry.Scooter(Provenanced.measured(snapshot))
            }
    }
}
