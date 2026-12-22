/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.app.ui.dashboard

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.rideflux.domain.connection.ConnectionState
import com.rideflux.domain.connection.MiRegistrationState
import com.rideflux.domain.device.PlevCategory
import com.rideflux.domain.vehicle.VehicleReadiness
import com.rideflux.domain.vehicle.VehicleReadiness.AwaitingUserAction
import com.rideflux.domain.vehicle.VehicleReadiness.AwaitingUserAction.UserAction
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What the rider reads for each thing a vehicle can be waiting for (#90). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DashboardReadinessComposeTest {

    @get:Rule
    val compose = createComposeRule()

    private val state = mutableStateOf(DashboardUiState())
    private val consents = mutableListOf<Boolean>()

    private fun render(initial: DashboardUiState) {
        state.value = initial
        compose.setContent {
            DashboardScreen(
                uiState = state.value,
                history = emptyList(),
                events = emptyList(),
                activeAlert = null,
                bridgeAvailable = true,
                onNavigateUp = {},
                onMiRegistrationConsent = { consents += it },
            )
        }
    }

    private fun scooter(readiness: VehicleReadiness, remaining: Int? = null) = DashboardUiState(
        connectionState = ConnectionState.ScooterHandshaking,
        deviceCategory = PlevCategory.SCOOTER,
        handshakeRemainingSeconds = remaining,
        readiness = readiness,
    )

    @Test
    fun `a retail handshake asks the rider to confirm on the scooter until it is ready`() {
        render(scooter(AwaitingUserAction(UserAction.CONFIRMATION), remaining = 17))

        compose.onNodeWithText(CONFIRM).assertExists()
        compose.onNodeWithText("17 s").assertExists()
        compose.onNodeWithText(POWER_BUTTON).assertDoesNotExist()

        state.value = scooter(VehicleReadiness.Ready).copy(connectionState = ConnectionState.Ready)
        compose.waitForIdle()
        compose.onNodeWithText(CONFIRM).assertDoesNotExist()
    }

    @Test
    fun `xiaomi consent is a question the rider can answer and not a countdown`() {
        render(scooter(AwaitingUserAction(UserAction.REGISTRATION)))

        compose.onNodeWithText("Vehicle Registration Required").assertExists()
        compose.onNodeWithText(CONFIRM).assertDoesNotExist()
        compose.onNodeWithText(POWER_BUTTON).assertDoesNotExist()

        compose.onNodeWithText("Proceed").performClick()
        assertEquals(listOf(true), consents)
    }

    @Test
    fun `xiaomi power button wait is distinct from the retail confirmation`() {
        render(scooter(AwaitingUserAction(UserAction.POWER_BUTTON), remaining = 30))

        compose.onNodeWithText(POWER_BUTTON).assertExists()
        compose.onNodeWithText("30 s").assertExists()
        compose.onNodeWithText(CONFIRM).assertDoesNotExist()
        compose.onNodeWithText("Vehicle Registration Required").assertDoesNotExist()
    }

    @Test
    fun `an ended session drops a stale consent request`() {
        render(
            scooter(VehicleReadiness.Idle).copy(
                connectionState = ConnectionState.Disconnected,
                miRegistrationState = MiRegistrationState.CONSENT_REQUIRED,
            ),
        )

        compose.onNodeWithText("Vehicle Registration Required").assertDoesNotExist()
    }

    @Test
    fun `a bms offers neither the glasses nor wheel controls`() {
        render(
            DashboardUiState(
                connectionState = ConnectionState.Ready,
                deviceCategory = PlevCategory.BMS,
                readiness = VehicleReadiness.Ready,
            ),
        )

        compose.onNodeWithTag("dashboard_bridge_toggle").assertIsNotEnabled()
        compose.onNodeWithTag("dashboard_control_headlight").assertDoesNotExist()
        compose.onNodeWithTag("dashboard_control_power_off").assertDoesNotExist()
    }

    @Test
    fun `a wheel keeps its controls and can be sent to the glasses`() {
        render(
            DashboardUiState(
                connectionState = ConnectionState.Ready,
                readiness = VehicleReadiness.Ready,
            ),
        )

        compose.onNodeWithTag("dashboard_bridge_toggle").assertIsEnabled()
        compose.onNodeWithTag("dashboard_control_headlight").assertExists()
    }

    private companion object {
        const val CONFIRM = "Confirm on the scooter: press its power button once"
        const val POWER_BUTTON = "Press vehicle power button to pair"
    }
}
