/*
 * Copyright (C) 2026 RideFlux project contributors.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.app.ui.trips

import android.content.Context
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import com.rideflux.app.R
import com.rideflux.domain.ride.Trip
import com.rideflux.domain.ride.TripEndReason
import com.rideflux.domain.ride.TripVehicleCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Trip history is the only place a rider can tell two vehicles apart after the
 * fact, so the card has to name the vehicle category and say why the recording
 * ended. A trip from before schema version 2 shows placeholders rather than an
 * invented category or reason.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TripHistoryVehicleEndReasonTest {

    @get:Rule
    val compose = createComposeRule()

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `the card names the vehicle category and the end reason`() {
        val trip = Trip(
            id = 1L,
            wheelAddress = "AA:BB:CC:DD:EE:FF",
            wheelModel = "Ninebot Max G2",
            startedAtMillis = 1_700_000_000_000L,
            endedAtMillis = 1_700_000_600_000L,
            durationSeconds = 600L,
            vehicleCategory = TripVehicleCategory.SCOOTER,
            endReason = TripEndReason.DISCONNECT,
        )

        compose.setContent { TripCard(trip, onClick = {}) }

        compose.onNodeWithText("Ninebot Max G2").assertExists()
        compose.onNodeWithText(
            context.getString(
                R.string.trip_card_meta,
                context.getString(R.string.trip_vehicle_category_scooter),
                context.getString(R.string.trip_end_reason_disconnect),
            ),
        ).assertExists()
    }

    @Test
    fun `a legacy trip shows a placeholder instead of an invented category or reason`() {
        val trip = Trip(
            id = 2L,
            wheelAddress = "AA:BB:CC:DD:EE:01",
            startedAtMillis = 1_700_000_000_000L,
            endedAtMillis = 1_700_000_600_000L,
            durationSeconds = 600L,
        )

        compose.setContent { TripCard(trip, onClick = {}) }

        val placeholder = context.getString(R.string.value_unavailable)
        compose.onNodeWithText("AA:BB:CC:DD:EE:01").assertExists()
        compose.onNodeWithText(
            context.getString(R.string.trip_card_meta, placeholder, placeholder),
        ).assertExists()
    }

    @Test
    fun `every end reason and category has its own rider-facing label`() {
        val reasonLabels = TripEndReason.entries.map { context.getString(tripEndReasonLabelRes(it)) }
        val categoryLabels = TripVehicleCategory.entries.map {
            context.getString(tripVehicleCategoryLabelRes(it))
        }

        // No two reasons may collapse onto one label, and none may be blank.
        assertEquals(TripEndReason.entries.size, reasonLabels.toSet().size)
        assertEquals(TripVehicleCategory.entries.size, categoryLabels.toSet().size)
        assertTrue(reasonLabels.none(String::isBlank))
        assertTrue(categoryLabels.none(String::isBlank))
        assertNotEquals(
            "vehicle categories must stay distinguishable",
            context.getString(R.string.trip_vehicle_category_wheel),
            context.getString(R.string.trip_vehicle_category_scooter),
        )
    }

    @Test
    fun `a trip with no end reason falls back to the placeholder`() {
        assertEquals(R.string.value_unavailable, tripEndReasonLabelRes(null))
        assertEquals(R.string.value_unavailable, tripVehicleCategoryLabelRes(TripVehicleCategory.UNKNOWN))
    }
}
