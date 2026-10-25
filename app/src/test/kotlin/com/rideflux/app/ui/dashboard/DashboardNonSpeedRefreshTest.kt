/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.app.ui.dashboard

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.rideflux.domain.command.CommandOutcome
import com.rideflux.domain.command.WheelCommand
import com.rideflux.domain.codec.DecodeEvent
import com.rideflux.domain.codec.WheelCodec
import com.rideflux.domain.connection.ConnectionState
import com.rideflux.domain.connection.WheelConnection
import com.rideflux.domain.repository.DiscoveredWheel
import com.rideflux.domain.repository.WheelRepository
import com.rideflux.domain.settings.AppSettings
import com.rideflux.domain.settings.SettingsRepository
import com.rideflux.domain.telemetry.WheelAlert
import com.rideflux.domain.telemetry.WheelTelemetry
import com.rideflux.domain.telemetry.WheelTelemetryMerge
import com.rideflux.domain.wheel.BegodeProtocolProfile
import com.rideflux.domain.wheel.WheelBatteryPackStore
import com.rideflux.domain.wheel.WheelCapabilities
import com.rideflux.domain.wheel.WheelFamily
import com.rideflux.domain.wheel.WheelIdentity
import com.rideflux.protocol.familyg.BegodeWheelCodec
import com.rideflux.protocol.familyi2.InmotionI2CommandBuilder
import com.rideflux.protocol.familyi2.InmotionI2WheelCodec
import com.rideflux.protocol.familyk.KingSongWheelCodec
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * X3 makes [WheelTelemetry.timestampMillis] the time of the last frame that really
 * decoded a speed, not the time of the last frame of any kind. A packet that only
 * carries voltage / current / temperature / battery therefore no longer moves the
 * stamp — it must still deliver its own reading to the dashboard.
 *
 * Each test drives a **real** family codec, merges its output exactly like
 * `WheelConnectionImpl` (`WheelTelemetryMerge.merge` with `fallbackTimestampMillis =
 * clock()`), and asserts the public [DashboardUiState] plus the [DashboardViewModel.history]
 * buffer the graph page plots. `timestampMillis` is asserted only through behaviour: the
 * dashboard still shows the retained speed, so the new reading arrived without a new
 * speed frame.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@OptIn(ExperimentalCoroutinesApi::class)
class DashboardNonSpeedRefreshTest {

    private val scheduler = TestCoroutineScheduler()
    private val collectors = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val stores = mutableMapOf<DashboardViewModel, ViewModelStore>()
    private val settingsFlow = MutableStateFlow(AppSettings())
    private val settings = mockk<SettingsRepository>()

    /** The battery-pack answer is irrelevant here (see DashboardViewModelBatteryPackTest). */
    private val noPacks = object : WheelBatteryPackStore {
        override val seriesCells = MutableStateFlow<Map<String, Int>>(emptyMap())
        override suspend fun setSeriesCells(address: String, cells: Int?) = Unit
    }

    @Before
    fun setUp() {
        every { settings.settings } returns settingsFlow
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        shadowOf(RuntimeEnvironment.getApplication()).clearStartedServices()
    }

    @After
    fun tearDown() {
        collectors.cancel()
        stores.values.forEach { it.clear() }
        Dispatchers.resetMain()
    }

    @Test
    fun anInmotionCoreOnlyRecordRefreshesTheDashboardVoltageUnderTheRetainedSpeed() {
        val connection = FakeConnection()
        val viewModel = create(FakeRepository { connection })
        collect(viewModel.uiState)

        val codec = InmotionI2WheelCodec(ADDRESS)
        val state = codec.newState()
        decoded(codec, state, carType("V11"))
        decoded(codec, state, firmware(major = 1, minor = 3, patch = 50))

        // A full V11-early record: 84.00 V, 5.00 A, 20.00 km/h.
        val live = feed(connection, codec, state, realtime(fullV11EarlyRecord(speedHundredths = 2_000)))
        assertEquals(84f, live.voltageV!!, 0.001f)
        val speed = await("the live speed") { viewModel.uiState.value.takeIf { it.speedKmh == 20f } }
        assertEquals(84f, speed.voltageV!!, 0.001f)

        // 8 bytes: long enough for the shared core (voltage + current), too short for the
        // 16-byte V11-early layout, so this record carries no speed word at all.
        val coreOnly = feed(
            connection,
            codec,
            state,
            realtime(coreOnlyRecord(voltageHundredths = 8_200, currentHundredths = 300)),
        )
        assertEquals("the core-only record still publishes its own voltage", 82f, coreOnly.voltageV!!, 0.001f)
        assertEquals(
            "the freshness stamp stays at the last speed frame",
            live.timestampMillis,
            coreOnly.timestampMillis,
        )
        assertEquals("and its own current", 3f, coreOnly.currentA!!, 0.001f)

        val after = await("the new voltage") { viewModel.uiState.value.takeIf { it.voltageV == 82f } }
        assertEquals("the speed is still the last decoded one", 20f, after.speedKmh!!, 0.001f)
        assertEquals(3f, after.currentA!!, 0.001f)

        // The graph page reads the same snapshot: its newest sample carries the new voltage.
        val sample = await("the newest history sample") {
            viewModel.history.value.lastOrNull()?.takeIf { it.voltageV == 82f }
        }
        assertEquals(20f, sample.speedKmh!!, 0.001f)
    }

    @Test
    fun aBegodePacketWithoutASpeedWordRefreshesTheDashboardPwmAndMotorTemperature() {
        val connection = FakeConnection()
        val viewModel = create(FakeRepository { connection })
        collect(viewModel.uiState)

        val codec = BegodeWheelCodec(deviceAddress = ADDRESS, profile = { BegodeProtocolProfile.A2_CAPTURED })
        val state = codec.newState()

        val live = feed(connection, codec, state, BEGODE_LIVE_VECTOR)
        val liveVoltage = requireNotNull(live.voltageV) { "fixture: the 0x00 live frame carries voltage" }
        val speed = await("the live speed") { viewModel.uiState.value.takeIf { it.speedKmh == 36f } }
        assertEquals(liveVoltage, speed.voltageV)

        // Packet 0x07: PWM and motor temperature only, no speed word, no voltage.
        val extended = feed(connection, codec, state, begodeExtended(pwm = 30, motorCelsius = 55))
        assertEquals(30f, extended.pwmPercent!!, 0.001f)
        assertEquals(55f, extended.motorTemperatureC!!, 0.001f)
        assertEquals(
            "0x07 keeps the freshness stamp of the last 0x00 speed frame",
            live.timestampMillis,
            extended.timestampMillis,
        )

        val after = await("the new PWM") { viewModel.uiState.value.takeIf { it.pwmPercent == 30f } }
        assertEquals(55f, after.motorTemperatureC!!, 0.001f)
        assertEquals("the retained speed is unchanged", 36f, after.speedKmh!!, 0.001f)
        assertEquals("voltage from the last 0x00 frame survives", liveVoltage, after.voltageV)
    }

    @Test
    fun aKingSongPageBRefreshesTheDashboardTripDistanceAndBoardTemperature() {
        val connection = FakeConnection()
        val viewModel = create(FakeRepository { connection })
        collect(viewModel.uiState)

        val codec = KingSongWheelCodec(deviceAddress = ADDRESS)
        val state = codec.newState()

        val pageA = feed(connection, codec, state, kingsongPageA(speedHundredths = 2_500))
        assertEquals(84f, pageA.voltageV!!, 0.001f)
        val live = await("the live speed") { viewModel.uiState.value.takeIf { it.speedKmh == 25f } }
        assertEquals(84f, live.voltageV!!, 0.001f)

        // Page B: trip distance, board temperature, charging — no speed, no voltage.
        val pageB = feed(connection, codec, state, kingsongPageB(tripMetres = 900))
        assertEquals(900, pageB.tripDistanceMetres)
        assertEquals(40f, pageB.boardTemperatureC!!, 0.001f)
        assertEquals(
            "page B keeps the freshness stamp of the last page A speed frame",
            pageA.timestampMillis,
            pageB.timestampMillis,
        )

        val after = await("the new board temperature") {
            viewModel.uiState.value.takeIf { it.boardTemperatureC == 40f }
        }
        assertEquals(900, after.tripDistanceMetres)
        assertEquals("the retained speed is unchanged", 25f, after.speedKmh!!, 0.001f)
        assertEquals("voltage from the last page A frame survives", 84f, after.voltageV!!, 0.001f)
    }

    // ---- fixtures ------------------------------------------------------

    /** Decodes one frame and merges it exactly like `WheelConnectionImpl` does. */
    private fun feed(
        connection: FakeConnection,
        codec: WheelCodec,
        state: WheelCodec.State,
        frame: ByteArray,
    ): WheelTelemetry {
        val updates = decoded(codec, state, frame)
        assertTrue("fixture: the codec must publish telemetry for this frame", updates.isNotEmpty())
        val merged = updates.fold(connection.telemetry.value) { acc, update ->
            WheelTelemetryMerge.merge(
                base = acc,
                delta = update.snapshot,
                invalidated = update.invalidated,
                fallbackTimestampMillis = System.currentTimeMillis(),
            )
        }
        connection.telemetry.value = merged
        return merged
    }

    private fun decoded(
        codec: WheelCodec,
        state: WheelCodec.State,
        frame: ByteArray,
    ): List<DecodeEvent.TelemetryUpdate> =
        codec.decodeSafely(state, frame).filterIsInstance<DecodeEvent.TelemetryUpdate>()

    // Family I2 frames go through the production wire builder, so the fixture cannot
    // drift from the escape/checksum contract.
    private fun realtime(data: ByteArray): ByteArray =
        InmotionI2CommandBuilder.build(FLAGS_DEFAULT, InmotionI2CommandBuilder.CMD_REALTIME, data)

    private fun carType(name: String): ByteArray = InmotionI2CommandBuilder.build(
        FLAGS_INIT,
        InmotionI2CommandBuilder.CMD_MAIN_INFO,
        byteArrayOf(InmotionI2CommandBuilder.MAIN_INFO_CAR_TYPE.toByte()) + name.toByteArray(Charsets.US_ASCII),
    )

    private fun firmware(major: Int, minor: Int, patch: Int): ByteArray = InmotionI2CommandBuilder.build(
        FLAGS_INIT,
        InmotionI2CommandBuilder.CMD_MAIN_INFO,
        ByteArray(25).also { raw ->
            raw[0] = InmotionI2CommandBuilder.MAIN_INFO_VERSION.toByte()
            raw[11] = patch.toByte()
            raw[12] = 0
            raw[13] = minor.toByte()
            raw[14] = major.toByte()
        },
    )

    /** V11 early layout (>= 16 bytes): voltage, current and a speed word at offset 4. */
    private fun fullV11EarlyRecord(speedHundredths: Int): ByteArray = ByteArray(56).also { data ->
        data[0] = 0xD0.toByte(); data[1] = 0x20 // 84.00 V
        data[2] = 0xF4.toByte(); data[3] = 0x01 // 5.00 A
        data[4] = (speedHundredths and 0xFF).toByte()
        data[5] = ((speedHundredths ushr 8) and 0xFF).toByte()
        data[12] = 0x64; data[13] = 0x00 // 1000 m
        data[16] = 85
        data[17] = 0xD3.toByte() // 35 C
    }

    /** Core-only record: 4 <= size < 16, so only voltage and current are decoded. */
    private fun coreOnlyRecord(voltageHundredths: Int, currentHundredths: Int): ByteArray =
        ByteArray(8).also { data ->
            data[0] = (voltageHundredths and 0xFF).toByte()
            data[1] = ((voltageHundredths ushr 8) and 0xFF).toByte()
            data[2] = (currentHundredths and 0xFF).toByte()
            data[3] = ((currentHundredths ushr 8) and 0xFF).toByte()
        }

    /** Packet 0x07: PWM and motor temperature, no speed word. */
    private fun begodeExtended(pwm: Int, motorCelsius: Int): ByteArray = ByteArray(24).also { frame ->
        frame[0] = 0x55
        frame[1] = 0xAA.toByte()
        frame[6] = 0x00
        frame[7] = motorCelsius.toByte()
        frame[8] = (pwm ushr 8).toByte()
        frame[9] = pwm.toByte()
        frame[18] = 0x07
        for (i in 20..23) frame[i] = 0x5A
    }

    /** Page A (`0xA9`): the only page with a speed and voltage field. */
    private fun kingsongPageA(speedHundredths: Int): ByteArray = ByteArray(20).also { bytes ->
        bytes[0] = 0xAA.toByte()
        bytes[1] = 0x55
        bytes[2] = 0xD0.toByte(); bytes[3] = 0x20 // 84.00 V
        bytes[4] = (speedHundredths and 0xFF).toByte()
        bytes[5] = ((speedHundredths ushr 8) and 0xFF).toByte()
        bytes[14] = 1
        bytes[15] = 0xE0.toByte() // mode marker present
        bytes[16] = 0xA9.toByte()
        bytes[18] = 0x5A
        bytes[19] = 0x5A
    }

    /** Page B (`0xB9`): trip distance, board temperature, charging — no speed. */
    private fun kingsongPageB(tripMetres: Long): ByteArray = ByteArray(20).also { bytes ->
        bytes[0] = 0xAA.toByte()
        bytes[1] = 0x55
        bytes[2] = (tripMetres and 0xFF).toByte()
        bytes[3] = ((tripMetres ushr 8) and 0xFF).toByte()
        bytes[12] = 0x01
        bytes[13] = 0x01
        bytes[14] = 0xA0.toByte(); bytes[15] = 0x0F // 40.00 C
        bytes[16] = 0xB9.toByte()
        bytes[18] = 0x5A
        bytes[19] = 0x5A
    }

    // ---- helpers -------------------------------------------------------

    private fun create(repository: WheelRepository): DashboardViewModel {
        val store = ViewModelStore()
        // No family hint: the codec under test is what produces the telemetry, and the
        // repository here is a fake that ignores the requested family.
        val handle = SavedStateHandle(mapOf(DashboardViewModel.ARG_ADDRESS to ADDRESS))
        val viewModel = ViewModelProvider(
            store,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    DashboardViewModel(repository, settings, noPacks, RuntimeEnvironment.getApplication(), handle) as T
            },
        )[DashboardViewModel::class.java]
        stores[viewModel] = store
        return viewModel
    }

    /** Keeps a `WhileSubscribed` state flow hot for the duration of the test. */
    private fun collect(flow: StateFlow<*>) {
        collectors.launch { flow.collect { } }
    }

    private fun <T : Any> await(what: String, timeoutMillis: Long = 10_000L, probe: () -> T?): T {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
        while (true) {
            scheduler.runCurrent()
            probe()?.let { return it }
            if (System.nanoTime() > deadline) fail("timed out waiting for $what")
            Thread.sleep(5)
        }
    }

    private class FakeRepository(private val onConnect: suspend () -> WheelConnection) : WheelRepository {
        val requests = CopyOnWriteArrayList<Pair<String, WheelFamily?>>()
        override fun scan() = flowOf(emptyList<DiscoveredWheel>())
        override fun activeConnections() = flowOf(emptyMap<String, WheelConnection>())
        override suspend fun connect(address: String, expectedFamily: WheelFamily?): WheelConnection {
            requests += address to expectedFamily
            return onConnect()
        }
    }

    private class FakeConnection : WheelConnection {
        val closeCount = AtomicInteger()
        override val state = MutableStateFlow<ConnectionState>(ConnectionState.Ready)
        override val telemetry = MutableStateFlow(WheelTelemetry.EMPTY)
        override val identity = MutableStateFlow<WheelIdentity?>(null)
        override val capabilities = MutableStateFlow<WheelCapabilities?>(null)
        override val alerts = MutableSharedFlow<WheelAlert>(extraBufferCapacity = 256)
        override val speedKmh = MutableStateFlow<Float?>(null)
        override val voltageV = MutableStateFlow<Float?>(null)
        override val batteryPercent = MutableStateFlow<Float?>(null)
        override val currentA = MutableStateFlow<Float?>(null)
        override val mosTemperatureC = MutableStateFlow<Float?>(null)
        override val totalDistanceMetres = MutableStateFlow<Long?>(null)

        override suspend fun dispatch(command: WheelCommand) = CommandOutcome.Success

        override suspend fun close() {
            closeCount.incrementAndGet()
        }
    }

    private companion object {
        const val ADDRESS = "AA:BB:CC:DD:EE:FF"

        /** `PROTOCOL_SPEC.md` §2.7.2 FLAGS values; the builder's `build` takes them raw. */
        const val FLAGS_INIT = 0x11
        const val FLAGS_DEFAULT = 0x14

        /** Documented 0x00 live frame with a 36 km/h speed word. */
        val BEGODE_LIVE_VECTOR = byteArrayOf(
            0x55, 0xAA.toByte(), 0x19, 0xF0.toByte(), 0x03, 0xE8.toByte(), 0x00, 0x00,
            0x00, 0x00, 0x01, 0x2C, 0xFD.toByte(), 0xCA.toByte(), 0x00, 0x01,
            0xFF.toByte(), 0xF8.toByte(), 0x00, 0x18, 0x5A, 0x5A, 0x5A, 0x5A,
        )
    }
}
