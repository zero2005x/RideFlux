package com.rideflux.domain.repository

import com.rideflux.domain.connection.ConnectionState
import com.rideflux.domain.connection.ScooterConnection
import com.rideflux.domain.connection.WheelConnection
import com.rideflux.domain.device.PlevCategory
import com.rideflux.domain.device.PlevDevice
import com.rideflux.domain.device.ScooterDevice
import com.rideflux.domain.vehicle.ScooterVehicleConnection
import com.rideflux.domain.vehicle.VehicleConnection
import com.rideflux.domain.vehicle.WheelVehicleConnection
import com.rideflux.domain.wheel.WheelFamily
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.StateFlow

/**
 * A reference-counted token over one live [VehicleConnection].
 *
 * Each handle returned by [PlevRepository.connect] owns exactly one reference.
 * Closing the handle and closing [connection] funnel into the **same**
 * idempotent release, so:
 *
 * - a double close releases once,
 * - closing the shared surface releases the handle's reference too,
 * - a handle obtained from [PlevRepository.activeConnections] is borrowed and
 *   releases nothing, so an observer cannot end the owner's session through
 *   [close] or [connection].
 *
 * The two pre-#86 accessors ([address], [state]) stay so existing callers
 * compile unchanged; both delegate to [connection] and are removed by the
 * legacy-accessor cleanup, together with the typed [Wheel.wheel] and
 * [Scooter.scooter] views.
 */
sealed interface PlevConnectionHandle {

    /** The single connection surface this token refers to. */
    val connection: VehicleConnection

    /** Legacy accessor: same value as [VehicleConnection.address]. */
    val address: String get() = connection.address

    /** Legacy accessor: same flow as [VehicleConnection.state]. */
    val state: StateFlow<ConnectionState> get() = connection.state

    /** Releases this handle's one reference; a second call is a no-op. */
    suspend fun close()

    /**
     * Wheel handle.
     *
     * The two-argument constructor is the owning form used by
     * [PlevRepository.connect]; [borrowed] is the observer form used by
     * [PlevRepository.activeConnections].
     */
    class Wheel private constructor(
        /** Legacy typed accessor; the wheel-only surface lives here. */
        val wheel: WheelConnection,
        override val address: String,
        override val connection: VehicleConnection.Wheel,
    ) : PlevConnectionHandle {

        /** Owning handle: closing releases one repository reference. */
        constructor(wheel: WheelConnection, address: String) :
            this(wheel, address, WheelVehicleConnection(wheel, address))

        override suspend fun close() {
            connection.close()
        }

        companion object {
            /**
             * Observer handle over a live session. Safe to close for symmetry,
             * but it releases nothing: the session belongs to whoever
             * connected it.
             *
             * The handle still exposes the live typed connection as [Wheel.wheel];
             * closing that view bypasses this token, which is one more reason the
             * legacy typed accessor is observer-only and is removed with the
             * legacy-accessor cleanup.
             */
            fun borrowed(wheel: WheelConnection, address: String): Wheel =
                Wheel(wheel, address, WheelVehicleConnection(wheel, address) { /* borrowed */ })
        }
    }

    /** Scooter handle; see [Wheel] for the owning/borrowed split. */
    class Scooter private constructor(
        /** Legacy typed accessor; the scooter-only surface lives here. */
        val scooter: ScooterConnection,
        override val connection: VehicleConnection.Scooter,
    ) : PlevConnectionHandle {

        /** Owning handle: closing releases one repository reference. */
        constructor(scooter: ScooterConnection) :
            this(scooter, ScooterVehicleConnection(scooter))

        override suspend fun close() {
            connection.close()
        }

        companion object {
            /**
             * Observer handle over a live session; closing releases nothing.
             * The legacy [Scooter.scooter] view is still the live connection —
             * read it, do not close it.
             */
            fun borrowed(scooter: ScooterConnection): Scooter =
                Scooter(scooter, ScooterVehicleConnection(scooter) { /* borrowed */ })
        }
    }
}

/** Unified discovery and connection boundary for wheel, scooter, and future BMS devices. */
interface PlevRepository {
    fun scan(): Flow<List<PlevDevice>>

    /**
     * Wheel discovery with its native metadata (RSSI/family). Consumers that
     * need the scanner row must collect this rather than re-scanning the
     * wheel repository separately, so one discovery stream feeds both the UI
     * and the route-evidence registry.
     */
    fun scanWheels(): Flow<List<DiscoveredWheel>> = flowOf(emptyList())

    /** Scooter discovery on the same classification authority. */
    fun scanScooters(): Flow<List<ScooterDevice>> = flowOf(emptyList())

    /**
     * Address-only connection used by discovery-driven callers. A saved
     * vehicle must call [connect] with its persisted category so a cold
     * process does not depend on this process's scan cache.
     */
    suspend fun connect(address: String): PlevConnectionHandle

    /**
     * Category-aware connection. An explicit [category] from a persisted
     * profile is stronger than the process-local discovery cache; a conflict
     * with discovered evidence must fail closed instead of borrowing the
     * other transport. The default keeps existing discovery-only callers
     * source-compatible.
     */
    suspend fun connect(
        address: String,
        category: PlevCategory?,
        expectedFamily: WheelFamily? = null,
        modelHint: String? = null,
    ): PlevConnectionHandle = connect(address)
    /**
     * Borrowed live handles. Their `close()` releases nothing — an observer
     * must not be able to end the owner's session — so read the shared surface
     * here and never treat a borrowed handle as ownership.
     */
    fun activeConnections(): Flow<Map<String, PlevConnectionHandle>>
}
