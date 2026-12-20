/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.app.ui.dashboard

import com.rideflux.domain.settings.AlertThresholds
import com.rideflux.domain.alert.ThresholdAlert
import com.rideflux.domain.alert.ThresholdMonitor
import com.rideflux.domain.codec.DecodeEvent
import com.rideflux.domain.codec.WheelCodec
import com.rideflux.domain.telemetry.WheelTelemetry
import com.rideflux.domain.telemetry.WheelTelemetryMerge
import com.rideflux.domain.wheel.BegodeProtocolProfile
import com.rideflux.protocol.familyg.BegodeWheelCodec
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Threshold alerts are stamped with the moment they fire, so an alert computed
 * from a speed nobody is measuring any more reports a false "now".
 *
 * The dashboard's [ThresholdMonitor] counts consecutive telemetry emissions, and
 * a snapshot that only changed a non-speed field is one of them. Family-G packet
 * 0x07 re-sends the last 0x00 speed, so a stopped speed stream used to clear the
 * three-sample debounce on its own.
 *
 * Telemetry here is produced by the real codec and merged like `WheelConnectionImpl`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ThresholdRetainedSpeedTest {

    @Test
    fun `retained speed on packets without a speed word cannot raise an overspeed alert`() = runTest {
        val telemetry = MutableStateFlow(WheelTelemetry.EMPTY)
        val thresholds = MutableStateFlow(AlertThresholds(speedLimitKmh = 20f))
        val monitor = ThresholdMonitor(telemetry, thresholds, backgroundScope)
        val alerts = mutableListOf<ThresholdAlert>()
        backgroundScope.launch { monitor.alerts.collect { alerts += it } }
        runCurrent()

        val codec = BegodeWheelCodec(deviceAddress = ADDRESS, profile = { BegodeProtocolProfile.A2_CAPTURED })
        val state = codec.newState()

        // One real speed sample at 36 km/h: not enough for the three-sample debounce.
        telemetry.value = replay(telemetry.value, codec, state, LIVE_VECTOR)
        runCurrent()
        assertTrue("one sample must not alert", alerts.isEmpty())

        // Only packets 0x07 arrive from now on: new snapshot values, no new speed.
        repeat(5) { index ->
            Thread.sleep(5L)
            telemetry.value = replay(telemetry.value, codec, state, extended(pwm = 30 + index))
            runCurrent()
        }
        advanceUntilIdle()

        assertTrue(
            "a speed that only got re-sent must not fire an overspeed alert, got $alerts",
            alerts.isEmpty(),
        )
    }

    @Test
    fun `three real speed samples still raise the overspeed alert`() = runTest {
        val telemetry = MutableStateFlow(WheelTelemetry.EMPTY)
        val thresholds = MutableStateFlow(AlertThresholds(speedLimitKmh = 20f))
        val monitor = ThresholdMonitor(telemetry, thresholds, backgroundScope)
        val alerts = mutableListOf<ThresholdAlert>()
        backgroundScope.launch { monitor.alerts.collect { alerts += it } }
        runCurrent()

        val codec = BegodeWheelCodec(deviceAddress = ADDRESS, profile = { BegodeProtocolProfile.A2_CAPTURED })
        val state = codec.newState()

        repeat(3) {
            Thread.sleep(5L)
            telemetry.value = replay(telemetry.value, codec, state, LIVE_VECTOR)
            runCurrent()
        }
        advanceUntilIdle()

        assertEquals(1, alerts.size)
        assertEquals(ThresholdAlert.Overspeed(36f, 20f), alerts.single())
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
