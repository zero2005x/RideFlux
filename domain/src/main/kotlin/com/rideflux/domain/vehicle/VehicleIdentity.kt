/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.domain.vehicle

import com.rideflux.domain.device.BmsDevice
import com.rideflux.domain.device.PlevCategory
import com.rideflux.domain.device.ScooterDevice
import com.rideflux.domain.wheel.WheelFamily
import com.rideflux.domain.wheel.WheelIdentity

/**
 * One identity record for any connected category, so a screen can label the
 * vehicle without knowing its type.
 *
 * Only [address], [category] and [model] are always present. [family] is a
 * wheel-only fact; [serial] and [firmware] are best-effort for every category
 * and stay `null` when the device (or the category, today) does not report
 * them — a scooter record, for example, carries the discovered model only.
 *
 * Equality includes every field, so this object is not a cross-session map
 * key; key saved devices by [address] instead.
 */
data class VehicleIdentity(
    val address: String,
    val category: PlevCategory,
    val model: String,
    val family: WheelFamily? = null,
    val serial: String? = null,
    val firmware: String? = null,
) {
    init {
        require(address.isNotBlank()) { "address must not be blank" }
        require(model.isNotBlank()) { "model must not be blank" }
    }

    companion object {
        /** Projects the wheel handshake result into the common record. */
        fun fromWheel(identity: WheelIdentity): VehicleIdentity = VehicleIdentity(
            address = identity.address,
            category = PlevCategory.WHEEL,
            model = identity.modelName,
            family = identity.family,
            serial = identity.serialNumber,
            firmware = identity.firmwareVersion,
        )

        /** Projects a discovered scooter; transport details are not identity. */
        fun fromScooter(device: ScooterDevice): VehicleIdentity = VehicleIdentity(
            address = device.address,
            category = PlevCategory.SCOOTER,
            model = device.model,
        )

        /** Projects a discovered BMS; no BMS reports serial or firmware yet. */
        fun fromBms(device: BmsDevice): VehicleIdentity = VehicleIdentity(
            address = device.address,
            category = PlevCategory.BMS,
            model = device.model,
        )
    }
}
