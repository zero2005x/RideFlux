/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.hud

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.rideflux.domain.command.CommandOutcome
import com.rideflux.domain.command.WheelCommand
import com.rideflux.domain.codec.DecodeEvent
import com.rideflux.domain.codec.WheelCodec
import com.rideflux.domain.connection.ConnectionState
import com.rideflux.domain.connection.WheelConnection
import com.rideflux.domain.repository.WheelRepository
import com.rideflux.domain.settings.AlertThresholds
import com.rideflux.domain.settings.AppSettings
import com.rideflux.domain.settings.SettingsRepository
import com.rideflux.domain.telemetry.WheelAlert
import com.rideflux.domain.telemetry.WheelTelemetry
import com.rideflux.domain.telemetry.WheelTelemetryMerge
import com.rideflux.domain.wheel.BegodeProtocolProfile
import com.rideflux.domain.wheel.WheelCapabilities
import com.rideflux.domain.wheel.WheelFamily
import com.rideflux.domain.wheel.WheelIdentity
import com.rideflux.hud.storage.HudMacStore
import com.rideflux.protocol.familyg.BegodeWheelCodec
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/**
 * Direct-mode HUD: the glasses own the wheel link, so the only freshness check
 * between the wheel and the STALE badge is the telemetry snapshot's timestamp.
 *
 * A packet that re-dates the speed it re-sends keeps that check satisfied, so the
 * rider keeps seeing a speed (and the speed-threshold border) from a live stream
 * that stopped. Telemetry here comes from the real Family-G codec, merged exactly
 * like `WheelConnectionImpl` does.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class HudRetainedSpeedStaleTest {

    private lateinit var context: Context
    private lateinit var settings: SettingsRepository
    private lateinit var store: HudMacStore
    private lateinit var connection: FakeConnection
    private val models = ViewModelStore()

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("hud_target", Context.MODE_PRIVATE).edit().clear().commit()
        store = HudMacStore(context)
        settings = mockk(relaxed = true)
        every { settings.settings } returns MutableStateFlow(
            AppSettings(alertThresholds = AlertThresholds(speedLimitKmh = 20f)),
        )
        connection = FakeConnection()
    }

    @After
    fun tearDown() {
        models.clear()
        Dispatchers.resetMain()
    }

    @Test
    fun `a stopped speed packet cannot keep the HUD fresh`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val model = createModel()
        backgroundScope.launch { model.uiState.collect { } }
        pumpUntil { model.uiState.value.connectionState == ConnectionState.Ready }

        val codec = BegodeWheelCodec(deviceAddress = ADDRESS, profile = { BegodeProtocolProfile.A2_CAPTURED })
        val codecState = codec.newState()

        // The wheel reports 36 km/h on packet 0x00.
        connection.telemetry.value = replay(connection.telemetry.value, codec, codecState, LIVE_VECTOR)
        pumpUntil { model.uiState.value.speedKmh != null }
        assertEquals(36f, model.uiState.value.speedKmh!!, 0.001f)
        assertFalse("a live speed packet is not stale", model.uiState.value.isStale)

        // Only packets 0x07 arrive from now on, one a second.
        repeat(4) { second ->
            ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
            advanceTimeBy(1_000L)
            runCurrent()
            connection.telemetry.value = replay(
                connection.telemetry.value,
                codec,
                codecState,
                extended(pwm = 30 + second),
            )
            runCurrent()
        }

        assertTrue(
            "the HUD must show STALE once only speed-less packets refresh the snapshot",
            model.uiState.value.isStale,
        )
        assertEquals(
            "the retained speed may still be displayed, but as stale data",
            36f,
            model.uiState.value.speedKmh!!,
            0.001f,
        )
    }

    @Test
    fun `a stopped speed packet cannot keep the speed threshold border lit`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val model = createModel()
        backgroundScope.launch { model.uiState.collect { } }
        pumpUntil { model.uiState.value.connectionState == ConnectionState.Ready }

        val codec = BegodeWheelCodec(deviceAddress = ADDRESS, profile = { BegodeProtocolProfile.A2_CAPTURED })
        val codecState = codec.newState()

        connection.telemetry.value = replay(connection.telemetry.value, codec, codecState, LIVE_VECTOR)
        pumpUntil { model.uiState.value.speedKmh != null }
        assertFalse("one sample is not enough for the three-sample debounce", model.uiState.value.thresholdAlertActive)

        repeat(4) { second ->
            ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
            advanceTimeBy(1_000L)
            runCurrent()
            connection.telemetry.value = replay(
                connection.telemetry.value,
                codec,
                codecState,
                extended(pwm = 30 + second),
            )
            runCurrent()
        }

        assertFalse(
            "a speed that only got re-sent must not keep the overspeed border lit",
            model.uiState.value.thresholdAlertActive,
        )
    }

    // ---- fixtures ------------------------------------------------------

    private fun createModel(): HudViewModel {
        val repository = mockk<WheelRepository>()
        coEvery { repository.connect(any(), any()) } returns connection
        val model = HudViewModel(
            context,
            repository,
            store,
            settings,
            SavedStateHandle(
                mapOf(
                    HudViewModel.KEY_SOURCE to HudViewModel.SOURCE_DIRECT,
                    HudViewModel.KEY_MAC to ADDRESS,
                    HudViewModel.KEY_FAMILY to WheelFamily.G.name,
                ),
            ),
        )
        models.put("model-${System.identityHashCode(model)}", model)
        return model
    }

    /**
     * The direct source connects through `Dispatchers.IO`, which the virtual scheduler does not
     * drive, so pump the scheduler and yield real time in small steps until [condition] holds.
     */
    private fun TestScope.pumpUntil(condition: () -> Boolean) {
        repeat(1_000) {
            runCurrent()
            if (condition()) return
            Thread.sleep(5L)
        }
        throw AssertionError("condition was not reached")
    }

    /** Replays one decoded packet through the same merge `WheelConnectionImpl` uses. */
    private fun replay(
        base: WheelTelemetry,
        codec: BegodeWheelCodec,
        state: WheelCodec.State,
        bytes: ByteArray,
    ): WheelTelemetry = codec.decode(state, bytes)
        .filterIsInstance<DecodeEvent.TelemetryUpdate>()
        .fold(base) { acc, update ->
            WheelTelemetryMerge.merge(acc, update.snapshot, update.invalidated)
        }

    private class FakeConnection : WheelConnection {
        override val state = MutableStateFlow<ConnectionState>(ConnectionState.Ready)
        override val telemetry = MutableStateFlow(WheelTelemetry.EMPTY)
        override val identity = MutableStateFlow<WheelIdentity?>(null)
        override val capabilities = MutableStateFlow<WheelCapabilities?>(null)
        override val alerts = MutableSharedFlow<WheelAlert>()
        override val speedKmh = MutableStateFlow<Float?>(null)
        override val voltageV = MutableStateFlow<Float?>(null)
        override val batteryPercent = MutableStateFlow<Float?>(null)
        override val currentA = MutableStateFlow<Float?>(null)
        override val mosTemperatureC = MutableStateFlow<Float?>(null)
        override val totalDistanceMetres = MutableStateFlow<Long?>(null)
        override suspend fun dispatch(command: WheelCommand) = CommandOutcome.Success
        override suspend fun close() = Unit
    }

    private companion object {
        const val ADDRESS = "AA:BB:CC:DD:EE:FF"

        /** Documented 0x00 live frame with a 36 km/h speed word. */
        val LIVE_VECTOR = byteArrayOf(
            0x55, 0xAA.toByte(), 0x19, 0xF0.toByte(), 0x03, 0xE8.toByte(), 0x00, 0x00,
            0x00, 0x00, 0x01, 0x2C, 0xFD.toByte(), 0xCA.toByte(), 0x00, 0x01,
            0xFF.toByte(), 0xF8.toByte(), 0x00, 0x18, 0x5A, 0x5A, 0x5A, 0x5A,
        )

        /** Packet 0x07: PWM / motor temperature, no speed word. */
        fun extended(pwm: Int): ByteArray = ByteArray(24).also { frame ->
            frame[0] = 0x55
            frame[1] = 0xAA.toByte()
            frame[6] = 0x00
            frame[7] = 55
            frame[8] = (pwm ushr 8).toByte()
            frame[9] = pwm.toByte()
            frame[18] = 0x07
            for (i in 20..23) frame[i] = 0x5A
        }
    }
}
