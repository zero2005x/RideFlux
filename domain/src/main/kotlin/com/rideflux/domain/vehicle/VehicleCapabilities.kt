/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.domain.vehicle

import com.rideflux.domain.wheel.WheelCapabilities

/**
 * One flat capability record for any category, so a control can be gated
 * without branching on vehicle type.
 *
 * The flags keep the wheel's existing names — a scooter's light and horn reuse
 * [headlight] and [horn] rather than adding a parallel vocabulary — and
 * [lock] joins them because it is the one control wheel firmware does not
 * have. A category that cannot do something reports `false`, and [NONE] is
 * what a BMS reports and what a wheel reports before its handshake publishes
 * a matrix, so "nothing advertised yet" fails closed instead of enabling a
 * control the device would reject.
 */
data class VehicleCapabilities(
    val headlight: Boolean = false,
    val horn: Boolean = false,
    val beep: Boolean = false,
    val ledStrip: Boolean = false,
    val decorativeLights: Boolean = false,
    val rideModes: Boolean = false,
    val maxSpeed: Boolean = false,
    val tiltback: Boolean = false,
    val pedalSensitivity: Boolean = false,
    val pedalHorizontal: Boolean = false,
    val calibration: Boolean = false,
    val powerOff: Boolean = false,
    val volume: Boolean = false,
    val playSound: Boolean = false,
    val pinUnlock: Boolean = false,
    /** The device emits asynchronous alerts; see [VehicleConnection.Wheel.alerts]. */
    val asyncAlerts: Boolean = false,
    /** Lock/unlock is available (scooter), or the wheel profile exposes it. */
    val lock: Boolean = false,
) {
    companion object {
        /** Nothing advertised: the fail-closed default for every category. */
        val NONE: VehicleCapabilities = VehicleCapabilities()

        /** Projects the wheel handshake matrix into the common record. */
        fun from(wheel: WheelCapabilities): VehicleCapabilities = VehicleCapabilities(
            headlight = wheel.headlight,
            horn = wheel.horn,
            beep = wheel.beep,
            ledStrip = wheel.ledStrip,
            decorativeLights = wheel.decorativeLights,
            rideModes = wheel.rideModes,
            maxSpeed = wheel.maxSpeed,
            tiltback = wheel.tiltback,
            pedalSensitivity = wheel.pedalSensitivity,
            pedalHorizontal = wheel.pedalHorizontal,
            calibration = wheel.calibration,
            powerOff = wheel.powerOff,
            volume = wheel.volume,
            playSound = wheel.playSound,
            pinUnlock = wheel.pinUnlock,
            asyncAlerts = wheel.asyncAlerts,
        )
    }
}
