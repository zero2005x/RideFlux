/*
 * Copyright (C) 2026 RideFlux project contributors.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.domain.ride

/**
 * One stored ride.
 *
 * [wheelAddress] / [wheelModel] carry the **vehicle** address and model for
 * every category, including scooters: the names are historical (wheels were
 * the only vehicle that could own a trip when the column was added) and the
 * persisted column names are kept so the migration does not have to rebuild
 * the table. New code reads them as the vehicle identity; [vehicleCategory]
 * and [endReason] were added in Room version 2.
 */
data class Trip(
    val id: Long = 0L,
    val wheelAddress: String,
    val wheelModel: String? = null,
    val startedAtMillis: Long,
    val endedAtMillis: Long? = null,
    val distanceMetres: Double = 0.0,
    val durationSeconds: Long = 0L,
    val maxSpeedKmh: Float? = null,
    val avgSpeedKmh: Float? = null,
    val startBatteryPercent: Float? = null,
    val endBatteryPercent: Float? = null,
    val maxPwmPercent: Float? = null,
    val maxMosTemperatureC: Float? = null,
    /** Category of the vehicle that recorded this trip; [TripVehicleCategory.UNKNOWN] when not known. */
    val vehicleCategory: TripVehicleCategory = TripVehicleCategory.UNKNOWN,
    /** Why the recording ended, or `null` while it is running or when it was not attributable. */
    val endReason: TripEndReason? = null,
)

data class TripSample(
    val tripId: Long,
    val timestampMillis: Long,
    val speedKmh: Float? = null,
    val voltageV: Float? = null,
    val currentA: Float? = null,
    val batteryPercent: Float? = null,
    val pwmPercent: Float? = null,
    val mosTemperatureC: Float? = null,
    val latitudeDeg: Double? = null,
    val longitudeDeg: Double? = null,
    val altitudeM: Double? = null,
)
