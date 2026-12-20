/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.app.bridge

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import com.rideflux.data.bridge.BridgeCodec
import com.rideflux.data.bridge.BridgeFrame
import com.rideflux.data.bridge.DiagnosticLog
import com.rideflux.data.bridge.DiagnosticLogs
import com.rideflux.domain.connection.ConnectionState
import com.rideflux.domain.connection.WheelConnection
import com.rideflux.domain.repository.ScooterRepository
import com.rideflux.domain.repository.WheelRepository
import com.rideflux.domain.settings.AppSettings
import com.rideflux.domain.settings.SettingsRepository
import com.rideflux.domain.telemetry.WheelTelemetry
import com.rideflux.domain.telemetry.WheelTelemetryMerge
import com.rideflux.domain.wheel.BegodeProtocolProfile
import com.rideflux.protocol.familyg.BegodeWheelCodec
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/**
 * A wheel whose live (speed) packet stopped while other packets keep arriving.
 *
 * The bridge's `stale` bit is what the glasses render as STALE and what moves the phone out of
 * RELAYING, and it is computed from new `telemetry.timestampMillis` values. A non-speed packet
 * that re-dates the speed it re-sends therefore hides the stop completely.
 *
 * The telemetry stream here is produced by the real Family-G codec and merged exactly like
 * `WheelConnectionImpl` does, so this asserts the product's own wire behaviour: the v3 flags byte
 * (bit0 = stale, bit1 = ready) and the public [BridgeState].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class BridgeRetainedSpeedStaleTest {
    @get:Rule
    val diagnosticFolder = TemporaryFolder()

    private lateinit var service: BridgeService
    private lateinit var wheelRepository: WheelRepository

    @Before
    fun setUp() {
        DiagnosticLogs.install(DiagnosticLog(diagnosticFolder.newFolder("diagnostics")))
        service = BridgeService()
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
            .apply { isAccessible = true }
            .invoke(service, RuntimeEnvironment.getApplication())
        wheelRepository = mockk()
        service.wheelRepository = wheelRepository
        service.scooterRepository = mockk<ScooterRepository>().also {
            every { it.isDiscovered(any()) } returns false
        }
        service.settingsRepository = mockk<SettingsRepository>(relaxed = true).also {
            every { it.settings } returns MutableStateFlow(AppSettings())
        }
        BridgeService.setHudVisible(true)
    }

    @After
    fun tearDown() {
        BridgeService.setHudVisible(true)
        service.onDestroy()
        DiagnosticLogs.install(null)
    }

    @Test
    fun `packets without a speed word cannot keep the relayed frame fresh`() = runTest {
        val state = MutableStateFlow<ConnectionState>(ConnectionState.Ready)
        val telemetry = MutableStateFlow(WheelTelemetry.EMPTY)
        connectWheel(state, telemetry)

        val seen = mutableListOf<BridgeFrame>()
        val collector = launch { frames().collect { seen += it } }
        try {
            val codec = BegodeWheelCodec(
                deviceAddress = ADDRESS,
                profile = { BegodeProtocolProfile.A2_CAPTURED },
            )
            val codecState = codec.newState()

            // 1. The wheel reports 36 km/h on packet 0x00.
            telemetry.value = merged(telemetry.value, codec, codecState, LIVE_VECTOR)
            runCurrent()
            val live = seen.last { it.speedKmh != null }
            org.junit.Assert.assertEquals(36f, live.speedKmh!!, 0.001f)
            assertTrue("a live speed packet must be relayed as fresh", live.ready)
            assertFalse(live.stale)

            // 2. Only packets 0x07 (PWM / motor temperature, no speed word) arrive from now on.
            //    Each one is a real decoded frame with a new value, so it does reach the bridge —
            //    it just must not re-date the speed it carries along.
            repeat(4) { second ->
                ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
                advanceTimeBy(1_000L)
                runCurrent()
                telemetry.value = merged(
                    telemetry.value,
                    codec,
                    codecState,
                    extended(pwm = 30 + second),
                )
                runCurrent()
            }

            val latest = seen.last()
            assertTrue(
                "the relayed frame must go stale once only speed-less packets refresh the snapshot",
                latest.stale,
            )
            assertFalse("and it must stop claiming to be ready", latest.ready)
            assertTrue(
                "v3 flags bit0 is the stale bit the glasses render",
                BridgeCodec.encode(latest)[2].toInt() and 0x01 != 0,
            )
            assertTrue(BridgeCodec.decode(BridgeCodec.encode(latest))!!.stale)
            assertTrue(
                "leaving RELAYING is what the stale bit is for",
                BridgeService.state.value == BridgeState.DEGRADED,
            )
        } finally {
            collector.cancel()
        }
    }

    // ---- fixtures ------------------------------------------------------

    /** Replays one decoded packet through the same merge `WheelConnectionImpl` uses. */
    private fun merged(
        base: WheelTelemetry,
        codec: BegodeWheelCodec,
        state: com.rideflux.domain.codec.WheelCodec.State,
        bytes: ByteArray,
    ): WheelTelemetry = codec.decode(state, bytes)
        .filterIsInstance<com.rideflux.domain.codec.DecodeEvent.TelemetryUpdate>()
        .fold(base) { acc, update ->
            WheelTelemetryMerge.merge(acc, update.snapshot, update.invalidated)
        }

    private fun connectWheel(
        state: MutableStateFlow<ConnectionState>,
        telemetry: MutableStateFlow<WheelTelemetry>,
    ) {
        val connection = mockk<WheelConnection>()
        every { connection.state } returns state
        every { connection.telemetry } returns telemetry
        coEvery { connection.close() } returns Unit
        coEvery { wheelRepository.connect(ADDRESS, null) } returns connection
        setTarget(readTarget(Intent().putExtra(BridgeService.EXTRA_MAC, ADDRESS))!!)
    }

    @Suppress("UNCHECKED_CAST")
    private fun frames(): Flow<BridgeFrame> =
        BridgeService::class.java.getDeclaredMethod("frames").apply { isAccessible = true }
            .invoke(service) as Flow<BridgeFrame>

    private fun readTarget(intent: Intent): Any? =
        BridgeService::class.java.getDeclaredMethod("readTarget", Intent::class.java)
            .apply { isAccessible = true }
            .invoke(service, intent)

    @Suppress("UNCHECKED_CAST")
    private fun setTarget(value: Any) {
        val target = BridgeService::class.java.getDeclaredField("target").apply { isAccessible = true }
            .get(service) as MutableStateFlow<Any?>
        target.value = value
    }

    private companion object {
        const val ADDRESS = "AA:BB:CC:DD:EE:FF"

        /** Documented 0x00 live frame with a 36 km/h speed word (1000 hundredths-m/s). */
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
