/*
 * Copyright (C) 2026 RideFlux project contributors.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.app.ui.trips

import androidx.annotation.StringRes
import com.rideflux.app.R
import com.rideflux.domain.ride.TripEndReason
import com.rideflux.domain.ride.TripVehicleCategory

/**
 * Labels for the two facts a trip history row gained in schema version 2.
 *
 * Kept as `@StringRes` mappings rather than inline `when`s in the composable so
 * that "every category and every reason has its own translated label" is a unit
 * test, not a code review.
 *
 * [TripVehicleCategory.UNKNOWN] and a `null` [TripEndReason] map to the shared
 * placeholder: a value the app does not know is shown as "not recorded", never
 * as a guess.
 */
@StringRes
fun tripVehicleCategoryLabelRes(category: TripVehicleCategory): Int = when (category) {
    TripVehicleCategory.WHEEL -> R.string.trip_vehicle_category_wheel
    TripVehicleCategory.SCOOTER -> R.string.trip_vehicle_category_scooter
    TripVehicleCategory.UNKNOWN -> R.string.value_unavailable
}

@StringRes
fun tripEndReasonLabelRes(reason: TripEndReason?): Int = when (reason) {
    TripEndReason.USER -> R.string.trip_end_reason_user
    TripEndReason.SWITCH -> R.string.trip_end_reason_switch
    TripEndReason.DISCONNECT -> R.string.trip_end_reason_disconnect
    TripEndReason.IDLE -> R.string.trip_end_reason_idle
    TripEndReason.STALE -> R.string.trip_end_reason_stale
    TripEndReason.RECOVERED -> R.string.trip_end_reason_recovered
    null -> R.string.value_unavailable
}
