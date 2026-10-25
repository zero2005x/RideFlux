/*
 * Copyright (C) 2026 RideFlux project contributors.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.domain.ride

import com.rideflux.domain.device.PlevCategory

/**
 * Device category a stored trip belongs to.
 *
 * Deliberately a separate type from [PlevCategory]: a trip can only belong to
 * a vehicle the rider actually rode, so there is no `BMS` member. A battery
 * management system is read-only telemetry and never owns a ride — see
 * [com.rideflux.domain.ride.TripVehicleCategory.UNKNOWN].
 *
 * [UNKNOWN] is the honest answer for rows that predate this field on a build
 * whose provenance could not be established, and for trips imported from a
 * backup written before the field existed. The UI shows a placeholder for it
 * rather than guessing a vehicle.
 */
enum class TripVehicleCategory {
    WHEEL,
    SCOOTER,
    UNKNOWN,
    ;

    companion object {
        /**
         * Parse a persisted or imported value without throwing.
         *
         * Unknown, legacy or corrupt strings stay [UNKNOWN]: a value the app
         * cannot attribute must never be presented as a wheel.
         */
        fun fromStored(raw: String?): TripVehicleCategory =
            entries.firstOrNull { it.name == raw } ?: UNKNOWN
    }
}

/**
 * Why a recording ended.
 *
 * The rider-facing set is fixed by the product spec (user / switch /
 * disconnect / idle / stale / recovered); the recorder maps its internal stop
 * reasons onto these values in one place so a new internal state cannot leak
 * into history. `null` is reserved for a trip whose end could not be
 * attributed to any of them — an unexpected internal failure — and for rows
 * from before this field existed.
 */
enum class TripEndReason {
    /** The rider stopped the recording. */
    USER,

    /** A device switch ended the trip; the new device is connected afterwards. */
    SWITCH,

    /** The link was gone: the connection failed, or never became ready. */
    DISCONNECT,

    /** The vehicle stayed stationary long enough for the recorder to stop. */
    IDLE,

    /** The link was up but telemetry stopped arriving. */
    STALE,

    /**
     * The trip was not ended by the recorder at all: the process died with the
     * row still open, and the app's startup recovery closed it afterwards.
     */
    RECOVERED,
    ;

    companion object {
        /** Parse a persisted or imported value without throwing. */
        fun fromStored(raw: String?): TripEndReason? = entries.firstOrNull { it.name == raw }
    }
}

/**
 * Trip category for a connected device, or `null` when that category can never
 * own a ride ([PlevCategory.BMS]).
 */
fun PlevCategory.toTripVehicleCategory(): TripVehicleCategory? = when (this) {
    PlevCategory.WHEEL -> TripVehicleCategory.WHEEL
    PlevCategory.SCOOTER -> TripVehicleCategory.SCOOTER
    PlevCategory.BMS -> null
}
