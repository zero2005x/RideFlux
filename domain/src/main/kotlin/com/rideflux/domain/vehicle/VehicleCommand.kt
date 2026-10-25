/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.domain.vehicle

import com.rideflux.domain.command.CommandOutcome
import com.rideflux.domain.command.WheelCommand

/**
 * One command union across categories, so a caller can address a vehicle
 * without first branching on its type.
 *
 * The wheel members wrap the existing typed [WheelCommand] rather than
 * duplicating it; the scooter members are the lock/unlock pair the retail
 * profile already has. There is no BMS member because a BMS is read-only
 * today — a command addressed to one resolves to
 * [VehicleCommandOutcome.Unsupported], exactly like any other category
 * mismatch.
 */
sealed interface VehicleCommand {

    /** A wheel command, forwarded unchanged to the typed wheel connection. */
    data class Wheel(val command: WheelCommand) : VehicleCommand

    /** The scooter command set. */
    sealed interface Scooter : VehicleCommand {
        data object Lock : Scooter
        data object Unlock : Scooter
    }
}

/**
 * Typed result of [VehicleConnection.dispatch].
 *
 * The surface adds one outcome the typed layers cannot express —
 * [Unsupported] for a command addressed to the wrong category — and forwards
 * everything the device's own control layer decides as [DeviceOutcome], so a
 * control layer that grows another variant (for example the typed `Blocked`
 * of #91) reaches a common-surface caller without a second, parallel outcome
 * type.
 */
sealed interface VehicleCommandOutcome {

    /** The command reached the device's transport. The device is not inferred to have acted. */
    data object Success : VehicleCommandOutcome

    /**
     * The command does not belong to this vehicle's category, or the device's
     * profile does not implement it. Nothing was written.
     */
    data class Unsupported(val command: VehicleCommand) : VehicleCommandOutcome

    /**
     * The device's control layer rejected or failed the command; [outcome] is
     * its own typed result, preserved verbatim.
     */
    data class DeviceOutcome(
        val command: VehicleCommand,
        val outcome: CommandOutcome,
    ) : VehicleCommandOutcome

    companion object {
        /** Projects a typed control-layer outcome onto the common surface. */
        fun from(command: VehicleCommand, outcome: CommandOutcome): VehicleCommandOutcome = when (outcome) {
            CommandOutcome.Success -> Success
            is CommandOutcome.Unsupported -> Unsupported(command)
            else -> DeviceOutcome(command, outcome)
        }
    }
}
