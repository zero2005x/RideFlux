/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.domain.garage

import com.rideflux.domain.device.PlevCategory
import com.rideflux.domain.settings.AlertThresholds
import com.rideflux.domain.wheel.WheelFamily
import com.rideflux.domain.wheel.WheelIdentityEvidence
import java.util.Locale

/**
 * Per-vehicle calibration offsets the rider has established for this device.
 *
 * These are display/estimation offsets, not a claim that the wheel accepts a
 * calibration write. They are scoped to one saved vehicle so switching
 * vehicles cannot carry one wheel's zero point to another.
 */
data class VehicleCalibration(
    val pitchOffsetDegrees: Float = 0f,
    val rollOffsetDegrees: Float = 0f,
) {
    init {
        require(pitchOffsetDegrees.isFinite() && pitchOffsetDegrees in -30f..30f) {
            "pitchOffsetDegrees must be finite and within -30..30"
        }
        require(rollOffsetDegrees.isFinite() && rollOffsetDegrees in -30f..30f) {
            "rollOffsetDegrees must be finite and within -30..30"
        }
    }
}

/**
 * Session-resolved strong fingerprint (`category + family + model + serial`)
 * capable of merging a saved record onto a rotated Bluetooth address.
 *
 * A record lacking any of the four components — in particular a weak
 * `category + model` pair without a serial number — cannot produce a
 * [StrongVehicleFingerprint] and therefore never merges silently.
 */
data class StrongVehicleFingerprint(
    val category: PlevCategory,
    val family: WheelFamily,
    val modelKey: String,
    val serialNumber: String,
) {
    init {
        require(modelKey.isNotBlank()) { "modelKey must not be blank" }
        require(serialNumber.isNotBlank()) { "serialNumber must not be blank" }
    }

    companion object {
        fun of(
            category: PlevCategory,
            family: WheelFamily?,
            modelName: String?,
            serialNumber: String?,
        ): StrongVehicleFingerprint? {
            val resolvedFamily = family ?: return null
            val cleanModel = modelName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val cleanSerial = serialNumber?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return StrongVehicleFingerprint(
                category = category,
                family = resolvedFamily,
                modelKey = cleanModel.uppercase(Locale.ROOT),
                serialNumber = cleanSerial,
            )
        }
    }
}

/**
 * One saved vehicle in the rider's garage.
 *
 * [address] is the BLE identity and the stable key; [id] is kept as an
 * explicit field so persisted records have a single stable identifier even if
 * a future transport uses a non-MAC address. [family] is an **explicit rider
 * choice or an established family**, not an advertisement guess: the
 * repository still validates it against the discovered GATT table before
 * opening a session.
 *
 * [alertThresholds] is `null` when the vehicle follows the global settings.
 * [calibration] and [displayName] are always vehicle-scoped.
 *
 * [bondMac] records the Bluetooth address at which pairing credentials were
 * bound, when applicable. A strong-fingerprint merge onto a new [address]
 * deliberately preserves [bondMac] without copying credentials, so
 * [needsRePairing] becomes `true` until the rider pairs the new address.
 */
data class VehicleProfile(
    val id: String,
    val address: String,
    val category: PlevCategory,
    val family: WheelFamily?,
    val displayName: String,
    val modelName: String? = null,
    val serialNumber: String? = null,
    val firmwareVersion: String? = null,
    /**
     * Evidence class that justified [modelName]/[firmwareVersion]. Null means
     * legacy/unprovenance data; it must not be treated as verified identity.
     */
    val identityEvidence: WheelIdentityEvidence? = null,
    /**
     * Advertisement/classifier model used only to choose a scooter transport
     * profile (for example ES2 vs Mi). It is deliberately separate from the
     * verified identity fields and must never authorise controls.
     */
    val transportHint: String? = null,
    val alertThresholds: AlertThresholds? = null,
    val calibration: VehicleCalibration = VehicleCalibration(),
    val notes: String? = null,
    val lastConnectedAtMillis: Long? = null,
    val bondMac: String? = null,
    val pinned: Boolean = false,
) {
    init {
        require(id.isNotBlank()) { "id must not be blank" }
        require(address.isNotBlank()) { "address must not be blank" }
        require(displayName.isNotBlank()) { "displayName must not be blank" }
        require(id == normalizeVehicleAddress(address)) {
            "id must be the normalized address for this profile"
        }
        require(bondMac == null || bondMac == normalizeVehicleAddress(bondMac)) {
            "bondMac must be normalized when present"
        }
    }

    /**
     * True when pairing credentials remain bound to a previous Bluetooth
     * address ([bondMac]) that differs from the current [address].
     */
    val needsRePairing: Boolean
        get() = bondMac != null && bondMac != address

    /** Session-verified strong fingerprint, or `null` when any component is absent. */
    fun strongFingerprint(): StrongVehicleFingerprint? =
        StrongVehicleFingerprint.of(
            category = category,
            family = family,
            modelName = modelName,
            serialNumber = serialNumber,
        )
}

/**
 * Stable identifier for a BLE address. Android MACs are case-insensitive; the
 * uppercase form keeps persisted records and in-memory lookups identical.
 */
fun normalizeVehicleAddress(address: String): String = address.trim().uppercase(Locale.ROOT)

/**
 * De-duplicate [requestedName] against [takenNames] belonging to other saved
 * devices. Keeps [requestedName] when free; otherwise appends `" (2)"`, `" (3)"`, …
 */
fun deduplicateVehicleDisplayName(
    requestedName: String,
    takenNames: Set<String>,
    fallback: String,
): String {
    val base = requestedName.trim().ifEmpty { fallback.trim() }
    if (base !in takenNames) return base
    var suffix = 2
    while ("$base ($suffix)" in takenNames) {
        suffix++
    }
    return "$base ($suffix)"
}

/**
 * Build a profile with an id derived from [address].
 *
 * When [displayName] is omitted or blank, it defaults to [modelName] and only
 * falls back to the normalized [address] when no model is known yet.
 */
fun vehicleProfile(
    address: String,
    category: PlevCategory,
    family: WheelFamily?,
    displayName: String = "",
    modelName: String? = null,
    firmwareVersion: String? = null,
    identityEvidence: WheelIdentityEvidence? = null,
    transportHint: String? = null,
    alertThresholds: AlertThresholds? = null,
    calibration: VehicleCalibration = VehicleCalibration(),
    notes: String? = null,
    serialNumber: String? = null,
    lastConnectedAtMillis: Long? = null,
    bondMac: String? = null,
    pinned: Boolean = false,
): VehicleProfile {
    val normalizedAddress = normalizeVehicleAddress(address)
    val cleanModel = modelName?.trim()?.takeIf { it.isNotEmpty() }
    val cleanSerial = serialNumber?.trim()?.takeIf { it.isNotEmpty() }
    val cleanFirmware = firmwareVersion?.trim()?.takeIf { it.isNotEmpty() }
    val cleanBondMac = bondMac?.trim()?.takeIf { it.isNotEmpty() }?.let(::normalizeVehicleAddress)
    val resolvedName = displayName.trim()
        .ifEmpty { cleanModel.orEmpty() }
        .ifEmpty { normalizedAddress }
    return VehicleProfile(
        id = normalizedAddress,
        address = normalizedAddress,
        category = category,
        family = family,
        displayName = resolvedName,
        modelName = cleanModel,
        serialNumber = cleanSerial,
        firmwareVersion = cleanFirmware,
        identityEvidence = identityEvidence,
        transportHint = transportHint?.trim()?.takeIf { it.isNotEmpty() },
        alertThresholds = alertThresholds,
        calibration = calibration,
        notes = notes?.takeIf { it.isNotBlank() },
        lastConnectedAtMillis = lastConnectedAtMillis,
        bondMac = cleanBondMac,
        pinned = pinned,
    )
}
