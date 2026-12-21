/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.domain.vehicle

import com.rideflux.domain.connection.ConnectionState
import com.rideflux.domain.connection.WheelConnection
import com.rideflux.domain.device.PlevCategory
import com.rideflux.domain.telemetry.WheelAlert
import com.rideflux.domain.telemetry.WheelTelemetry
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * [VehicleConnection] over a live [WheelConnection].
 *
 * This is an adapter, not a second wheel implementation: every value is read
 * from the typed connection, and the only translation is the pair of empty
 * cases —
 *
 * - [WheelTelemetry.EMPTY] (and any snapshot with [WheelTelemetry.timestampMillis]
 *   `<= 0`, which the typed layer documents as "no frame") is published as
 *   [VehicleTelemetry.Unavailable] instead of valid telemetry,
 * - a `null` capability matrix is published as [VehicleCapabilities.NONE].
 *
 * [close] releases exactly one reference of the typed connection, which is the
 * repository's refcount decrement; it is idempotent because the repository
 * handle and this connection must funnel into one release. Passing a no-op
 * [release] (see [com.rideflux.domain.repository.PlevConnectionHandle.Wheel.borrowed])
 * makes this an observer-only adapter that cannot close the owner's session.
 */
class WheelVehicleConnection(
    override val wheel: WheelConnection,
    override val address: String,
    private val release: suspend () -> Unit = { wheel.close() },
) : VehicleConnection.Wheel {

    private val released = AtomicBoolean(false)

    override val category: PlevCategory get() = PlevCategory.WHEEL

    override val state: StateFlow<ConnectionState> get() = wheel.state

    override val alerts: SharedFlow<WheelAlert> get() = wheel.alerts

    override val identity: StateFlow<VehicleIdentity?> = DerivedStateFlow(
        read = { wheel.identity.value?.let(VehicleIdentity::fromWheel) },
        changes = { wheel.identity.map { it?.let(VehicleIdentity::fromWheel) }.distinctUntilChanged() },
    )

    override val capabilities: StateFlow<VehicleCapabilities> = DerivedStateFlow(
        read = { wheel.capabilities.value?.let(VehicleCapabilities::from) ?: VehicleCapabilities.NONE },
        changes = {
            wheel.capabilities
                .map { it?.let(VehicleCapabilities::from) ?: VehicleCapabilities.NONE }
                .distinctUntilChanged()
        },
    )

    override val readiness: StateFlow<VehicleReadiness> = DerivedStateFlow(
        read = { VehicleReadiness.fromWheel(wheel.state.value) },
        changes = { wheel.state.map(VehicleReadiness::fromWheel).distinctUntilChanged() },
    )

    override val telemetry: StateFlow<VehicleTelemetry> = DerivedStateFlow(
        read = { publish(wheel.telemetry.value) },
        changes = { wheel.telemetry.map(::publish).distinctUntilChanged() },
    )

    override suspend fun dispatch(command: VehicleCommand): VehicleCommandOutcome = when (command) {
        is VehicleCommand.Wheel -> VehicleCommandOutcome.from(command, wheel.dispatch(command.command))
        // A scooter command addressed to a wheel is rejected before any write.
        is VehicleCommand.Scooter -> VehicleCommandOutcome.Unsupported(command)
    }

    override suspend fun close() {
        if (!released.compareAndSet(false, true)) return
        release()
    }

    private companion object {
        fun publish(snapshot: WheelTelemetry): VehicleTelemetry =
            if (snapshot.timestampMillis <= 0L) {
                // The typed layer's "no frame" sentinel must never become a
                // valid common value.
                VehicleTelemetry.Unavailable(PlevCategory.WHEEL)
            } else {
                VehicleTelemetry.Wheel(Provenanced.measured(snapshot))
            }
    }
}
