/*
 * Copyright (C) 2026 RideFlux project contributors.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.data.database

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "trips", indices = [Index("wheelAddress"), Index("startedAtMillis")])
data class TripEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val wheelAddress: String,
    val wheelModel: String?,
    val startedAtMillis: Long,
    val endedAtMillis: Long?,
    val distanceMetres: Double,
    val durationSeconds: Long,
    val maxSpeedKmh: Float?,
    val avgSpeedKmh: Float?,
    val startBatteryPercent: Float?,
    val endBatteryPercent: Float?,
    val maxPwmPercent: Float?,
    val maxMosTemperatureC: Float?,
    /**
     * Persisted [com.rideflux.domain.ride.TripVehicleCategory] name.
     *
     * Stored as text, not a Room enum converter: the schema stays readable in
     * `schemas/…/2.json`, and a value this build does not know degrades to
     * `UNKNOWN` on read instead of failing the query.
     *
     * The SQL default is what makes `ALTER TABLE … ADD COLUMN NOT NULL`
     * possible in `MIGRATION_1_2`; every row written by this build states the
     * value explicitly.
     */
    @ColumnInfo(defaultValue = "'UNKNOWN'") val vehicleCategory: String = "UNKNOWN",
    /** Persisted [com.rideflux.domain.ride.TripEndReason] name, or `null` when not attributable. */
    val endReason: String? = null,
)

@Entity(
    tableName = "trip_samples",
    primaryKeys = ["tripId", "timestampMillis"],
    foreignKeys = [
        ForeignKey(
            entity = TripEntity::class,
            parentColumns = ["id"],
            childColumns = ["tripId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["tripId", "timestampMillis"])],
)
data class TripSampleEntity(
    val tripId: Long,
    val timestampMillis: Long,
    val speedKmh: Float?,
    val voltageV: Float?,
    val currentA: Float?,
    val batteryPercent: Float?,
    val pwmPercent: Float?,
    val mosTemperatureC: Float?,
    val latitudeDeg: Double?,
    val longitudeDeg: Double?,
    val altitudeM: Double?,
)
