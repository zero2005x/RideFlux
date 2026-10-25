/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.domain.vehicle

import com.rideflux.domain.device.PlevCategory
import com.rideflux.domain.telemetry.BmsFrame
import com.rideflux.domain.telemetry.ScooterTelemetry
import com.rideflux.domain.telemetry.SmartBmsTelemetry
import com.rideflux.domain.telemetry.WheelTelemetry

/**
 * The one telemetry value a screen reads, whichever category is connected.
 *
 * The type is non-null and sealed: "no frame yet", "disconnected" and
 * "failed" all have exactly one representation, [Unavailable], which is also
 * the value every connection starts with. A category's internal empty
 * sentinel — notably [WheelTelemetry.EMPTY] — is never published as valid
 * common data; the wheel adapter converts it to [Unavailable] instead.
 *
 * Typed access is a `when` over the variants. Category subinterfaces on
 * [VehicleConnection] deliberately do **not** re-expose a typed telemetry
 * flow: one representation per fact.
 */
sealed interface VehicleTelemetry {

    /** The category this snapshot belongs to. */
    val category: PlevCategory

    /** A wheel frame decoded by its family codec. */
    data class Wheel(
        val value: Provenanced<WheelTelemetry>,
    ) : VehicleTelemetry {
        override val category: PlevCategory get() = PlevCategory.WHEEL
    }

    /** A scooter frame decoded by its profile codec. */
    data class Scooter(
        val value: Provenanced<ScooterTelemetry>,
    ) : VehicleTelemetry {
        override val category: PlevCategory get() = PlevCategory.SCOOTER
    }

    /**
     * A battery-management reading.
     *
     * [raw] is unwrapped on purpose: the bytes are what was observed, so they
     * need no trust level, while [decoded] is an interpretation and carries
     * one. This is the only variant that holds two trust levels at once, and
     * the reason the wrapper sits on the value instead of on the snapshot.
     */
    data class Bms(
        val decoded: Provenanced<SmartBmsTelemetry>?,
        val raw: List<BmsFrame>,
    ) : VehicleTelemetry {
        override val category: PlevCategory get() = PlevCategory.BMS
    }

    /**
     * No usable frame has arrived for a connection of [category] yet.
     *
     * [category] is the connected category, not an unknown: an
     * `Unavailable(WHEEL)` is a wheel with nothing to show, never a scooter.
     */
    data class Unavailable(
        override val category: PlevCategory,
    ) : VehicleTelemetry

    companion object {
        /**
         * The value every connection of [category] starts at, and the only
         * value published while a connection has no usable frame.
         */
        fun initialFor(category: PlevCategory): VehicleTelemetry = Unavailable(category)
    }
}
