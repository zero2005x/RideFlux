/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.app.ui.dashboard

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.rideflux.domain.command.CommandOutcome
import com.rideflux.domain.command.WheelCommand
import com.rideflux.domain.connection.ConnectionState
import com.rideflux.domain.connection.MiRegistrationState
import com.rideflux.domain.connection.ScooterConnection
import com.rideflux.domain.connection.ScooterHandshakeState
import com.rideflux.domain.connection.WheelConnection
import com.rideflux.domain.device.PlevCategory
import com.rideflux.domain.device.PlevDevice
import com.rideflux.domain.device.ScooterDevice
import com.rideflux.domain.repository.DiscoveredWheel
import com.rideflux.domain.repository.PlevConnectionHandle
import com.rideflux.domain.repository.PlevRepository
import com.rideflux.domain.repository.PlevRouteConflictException
import com.rideflux.domain.repository.WheelRepository
import com.rideflux.domain.settings.AppSettings
import com.rideflux.domain.settings.SettingsRepository
import com.rideflux.domain.telemetry.ScooterTelemetry
import com.rideflux.domain.telemetry.WheelAlert
import com.rideflux.domain.telemetry.WheelTelemetry
import com.rideflux.domain.vehicle.VehicleReadiness
import com.rideflux.domain.vehicle.VehicleReadiness.AwaitingUserAction
import com.rideflux.domain.vehicle.VehicleReadiness.AwaitingUserAction.UserAction
import com.rideflux.domain.wheel.WheelBatteryPackStore
import com.rideflux.domain.wheel.WheelCapabilities
import com.rideflux.domain.wheel.WheelFamily
import com.rideflux.domain.wheel.WheelIdentity
import com.rideflux.domain.wheel.WheelSupport
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** One fake connection per category, walked through every readiness it can report (#90). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@OptIn(ExperimentalCoroutinesApi::class)
class DashboardReadinessViewModelTest {

    private val scheduler = TestCoroutineScheduler()
    private val dispatcher = UnconfinedTestDispatcher(scheduler)
    private val collectors = CoroutineScope(SupervisorJob() + dispatcher)
    private val stores = mutableListOf<ViewModelStore>()
    private val settings = mockk<SettingsRepository>()

    @Before
    fun setUp() {
        every { settings.settings } returns MutableStateFlow(AppSettings())
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        collectors.cancel()
        stores.forEach { it.clear() }
        Dispatchers.resetMain()
    }

    @Test
    fun `a retail scooter goes from connecting through confirmation to ready`() {
        val scooter = FakeScooter()
        val vm = viewModel(PlevCategory.SCOOTER) { PlevConnectionHandle.Scooter(scooter) }
        awaitReadiness(vm, VehicleReadiness.Connecting)

        scooter.handshakeState.value = ScooterHandshakeState.WAITING_FOR_USER_CONFIRMATION
        awaitReadiness(vm, AwaitingUserAction(UserAction.CONFIRMATION))
        until("countdown") { vm.uiState.value.handshakeRemainingSeconds == 20 }
        advanceSeconds(3)
        assertEquals(17, vm.uiState.value.handshakeRemainingSeconds)

        scooter.handshakeState.value = ScooterHandshakeState.READY_FOR_TELEMETRY
        scooter.state.value = ConnectionState.Ready
        scooter.telemetry.value = ScooterTelemetry(1_000L, speedKmh = 12f, batteryPercent = 70f)
        awaitReadiness(vm, VehicleReadiness.Ready)
        until("telemetry") { vm.uiState.value.speedKmh == 12f && vm.uiState.value.batteryPercent == 70f }
        assertNull(vm.uiState.value.handshakeRemainingSeconds)
    }

    @Test
    fun `a xiaomi scooter reports consent and then the power button`() {
        val scooter = FakeScooter()
        scooter.registrationState.value = MiRegistrationState.CONSENT_REQUIRED
        val vm = viewModel(PlevCategory.SCOOTER) { PlevConnectionHandle.Scooter(scooter) }
        awaitReadiness(vm, AwaitingUserAction(UserAction.REGISTRATION))
        assertNull("consent does not expire", vm.uiState.value.handshakeRemainingSeconds)

        scooter.registrationState.value = MiRegistrationState.WAITING_FOR_POWER_BUTTON
        awaitReadiness(vm, AwaitingUserAction(UserAction.POWER_BUTTON))
        until("countdown") { vm.uiState.value.handshakeRemainingSeconds == 30 }

        scooter.registrationState.value = MiRegistrationState.AUTHENTICATING
        awaitReadiness(vm, VehicleReadiness.Connecting)

        scooter.registrationState.value = MiRegistrationState.NOT_REQUIRED
        scooter.state.value = ConnectionState.Ready
        awaitReadiness(vm, VehicleReadiness.Ready)
    }

    @Test
    fun `a session that dies while waiting is idle and has no countdown left`() {
        val scooter = FakeScooter()
        scooter.handshakeState.value = ScooterHandshakeState.WAITING_FOR_USER_CONFIRMATION
        val vm = viewModel(PlevCategory.SCOOTER) { PlevConnectionHandle.Scooter(scooter) }
        until("countdown") { vm.uiState.value.handshakeRemainingSeconds == 20 }

        // The native handshake value is deliberately left at "waiting".
        scooter.state.value = ConnectionState.Failed(ConnectionState.Failed.Reason.HANDSHAKE_TIMEOUT)

        awaitReadiness(vm, VehicleReadiness.Idle)
        advanceSeconds(2)
        assertNull(vm.uiState.value.handshakeRemainingSeconds)
    }

    @Test
    fun `a wheel reports connecting ready and idle and never waits for the rider`() {
        val wheel = FakeWheel()
        val vm = viewModel(PlevCategory.WHEEL) { PlevConnectionHandle.Wheel(wheel, ADDRESS) }
        awaitReadiness(vm, VehicleReadiness.Connecting)

        wheel.state.value = ConnectionState.Ready
        wheel.telemetry.value = WheelTelemetry(timestampMillis = 1_000L, speedKmh = -21f, voltageV = 80f)
        awaitReadiness(vm, VehicleReadiness.Ready)
        until("telemetry") { vm.uiState.value.speedKmh == 21f && vm.uiState.value.voltageV == 80f }
        assertNull(vm.uiState.value.handshakeRemainingSeconds)

        wheel.state.value = ConnectionState.Disconnected
        awaitReadiness(vm, VehicleReadiness.Idle)
    }

    /** No BMS connection boundary is wired yet (#95); the router refuses the category. */
    @Test
    fun `a bms that cannot connect stays idle and is not presented as a wheel`() {
        var attempts = 0
        val vm = viewModel(PlevCategory.BMS) {
            attempts++
            throw PlevRouteConflictException(ADDRESS, PlevCategory.BMS, "no BMS connection boundary is wired")
        }
        until("connect attempted") { attempts == 1 }

        assertEquals(PlevCategory.BMS, vm.uiState.value.deviceCategory)
        assertEquals(VehicleReadiness.Idle, vm.uiState.value.readiness)
        assertEquals(PlevCategory.BMS, vm.deviceCategory)
        assertFalse(vm.uiState.value.readiness is AwaitingUserAction)
    }

    private fun viewModel(
        category: PlevCategory,
        connect: () -> PlevConnectionHandle,
    ): DashboardViewModel {
        val vm = DashboardViewModel(
            wheelRepository = object : WheelRepository {
                override fun scan() = flowOf(emptyList<DiscoveredWheel>())
                override fun activeConnections() = flowOf(emptyMap<String, WheelConnection>())
                override suspend fun connect(address: String, expectedFamily: WheelFamily?): WheelConnection =
                    throw UnsupportedOperationException("routed through PlevRepository")
            },
            settingsRepository = settings,
            batteryPacks = object : WheelBatteryPackStore {
                override val seriesCells = MutableStateFlow<Map<String, Int>>(emptyMap())
                override suspend fun setSeriesCells(address: String, cells: Int?) = Unit
            },
            appContext = RuntimeEnvironment.getApplication(),
            savedStateHandle = SavedStateHandle(
                mapOf(
                    DashboardViewModel.ARG_ADDRESS to ADDRESS,
                    DashboardViewModel.ARG_CATEGORY to category.name,
                ),
            ),
            plevRepository = object : PlevRepository {
                override fun scan(): Flow<List<PlevDevice>> = flowOf(emptyList())
                override suspend fun connect(address: String): PlevConnectionHandle = connect()
                override fun activeConnections(): Flow<Map<String, PlevConnectionHandle>> = flowOf(emptyMap())
            },
        )
        stores += ViewModelStore().apply { put("vm", vm) }
        collectors.launch { vm.uiState.collect {} }
        return vm
    }

    private fun awaitReadiness(vm: DashboardViewModel, expected: VehicleReadiness) =
        until("readiness $expected, was ${vm.uiState.value.readiness}") { vm.uiState.value.readiness == expected }

    private fun advanceSeconds(seconds: Int) {
        scheduler.advanceTimeBy(seconds * 1_000L)
        scheduler.runCurrent()
    }

    private fun until(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000L * 1_000_000L
        while (true) {
            scheduler.runCurrent()
            if (condition()) return
            if (System.nanoTime() > deadline) fail("timed out waiting for $what")
            Thread.sleep(5)
        }
    }

    private class FakeScooter : ScooterConnection {
        override val device = ScooterDevice(ADDRESS, "ES2")
        override val state = MutableStateFlow<ConnectionState>(ConnectionState.ScooterHandshaking)
        override val telemetry = MutableStateFlow<ScooterTelemetry?>(null)
        override val handshakeState = MutableStateFlow(ScooterHandshakeState.REQUESTING_BLE_RANDOM)
        override val registrationState = MutableStateFlow(MiRegistrationState.NOT_REQUIRED)
        override suspend fun start() = Unit
        override suspend fun close() = Unit
        override suspend fun lock(): CommandOutcome = CommandOutcome.Success
        override suspend fun unlock(): CommandOutcome = CommandOutcome.Success
        override suspend fun readRegister(register: Int, readLength: Int): ByteArray? = null
    }

    private class FakeWheel : WheelConnection {
        override val state = MutableStateFlow<ConnectionState>(ConnectionState.Connecting)
        override val identity = MutableStateFlow<WheelIdentity?>(null)
        override val capabilities = MutableStateFlow<WheelCapabilities?>(null)
        override val support = MutableStateFlow<WheelSupport?>(null)
        override val telemetry = MutableStateFlow(WheelTelemetry.EMPTY)
        override val alerts = MutableSharedFlow<WheelAlert>(extraBufferCapacity = 8)
        override val speedKmh = MutableStateFlow<Float?>(null)
        override val voltageV = MutableStateFlow<Float?>(null)
        override val batteryPercent = MutableStateFlow<Float?>(null)
        override val currentA = MutableStateFlow<Float?>(null)
        override val mosTemperatureC = MutableStateFlow<Float?>(null)
        override val totalDistanceMetres = MutableStateFlow<Long?>(null)
        override suspend fun dispatch(command: WheelCommand): CommandOutcome =
            CommandOutcome.Unsupported(command)
        override suspend fun close() = Unit
    }

    private companion object {
        const val ADDRESS = "AA:BB:CC:DD:EE:FF"
    }
}
