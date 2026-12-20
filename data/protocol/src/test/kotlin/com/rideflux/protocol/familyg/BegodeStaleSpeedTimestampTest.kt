/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.protocol.familyg

import com.rideflux.domain.codec.DecodeEvent
import com.rideflux.domain.wheel.BegodeProtocolProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Packet 0x00 is the only Family-G packet with a speed word; 0x04 and 0x07
 * re-send the last one.
 *
 * [com.rideflux.domain.telemetry.WheelTelemetry.timestampMillis] is the only
 * freshness evidence the bridge (v3 flags bit0), the HUD STALE badge and the
 * trip recorder have. A frame that cannot produce a new speed must therefore not
 * advance it, or a wheel whose 0x00 stream stopped still looks live.
 */
class BegodeStaleSpeedTimestampTest {

    @Test
    fun `packets without a speed word do not advance the freshness stamp`() {
        val codec = BegodeWheelCodec(deviceAddress = ADDRESS, profile = { BegodeProtocolProfile.A2_CAPTURED })
        val state = codec.newState()

        val live = codec.decode(state, LIVE_VECTOR).singleTelemetry()
        val speedStamp = live.snapshot.timestampMillis
        assertTrue("a 0x00 live frame stamps the snapshot", speedStamp > 0L)
        assertEquals("fixture sanity: 0x00 decodes speed", 36f, live.snapshot.speedKmh!!, 0.001f)

        Thread.sleep(5L)
        val extended = codec.decode(state, extended(pwm = 42, motorC = 55)).singleTelemetry()
        assertEquals(
            "packet 0x07 has no speed word, so it must not claim a newer snapshot",
            speedStamp,
            extended.snapshot.timestampMillis,
        )
        assertEquals("the 0x07 PWM is still published", 42f, extended.snapshot.pwmPercent!!, 0.001f)
        assertEquals(
            "the 0x00 speed is still carried for display",
            live.snapshot.speedKmh!!,
            extended.snapshot.speedKmh!!,
            0.001f,
        )

        Thread.sleep(5L)
        val settings = codec.decode(state, SETTINGS_VECTOR).singleTelemetry()
        assertEquals(
            "packet 0x04 carries odometer and faults, not speed",
            speedStamp,
            settings.snapshot.timestampMillis,
        )
        assertEquals("0x04's own field is published", 674_322L, settings.snapshot.totalDistanceMetres)

        Thread.sleep(5L)
        val nextLive = codec.decode(state, LIVE_VECTOR).singleTelemetry()
        assertTrue(
            "a real 0x00 speed frame still advances the stamp",
            nextLive.snapshot.timestampMillis > speedStamp,
        )
    }

    private fun List<DecodeEvent>.singleTelemetry(): DecodeEvent.TelemetryUpdate =
        filterIsInstance<DecodeEvent.TelemetryUpdate>().single()

    /** Packet 0x07 (A2 captured layout): PWM and motor temperature, no speed. */
    private fun extended(pwm: Int, motorC: Int): ByteArray = ByteArray(24).also { frame ->
        frame[0] = 0x55
        frame[1] = 0xAA.toByte()
        frame[6] = (motorC ushr 8).toByte()
        frame[7] = motorC.toByte()
        frame[8] = (pwm ushr 8).toByte()
        frame[9] = pwm.toByte()
        frame[18] = 0x07
        for (i in 20..23) frame[i] = 0x5A
    }

    private companion object {
        const val ADDRESS = "AA:BB:CC:DD:EE:FF"

        /** Documented 0x00 live frame (same vector as BegodeProfileCodecTest). */
        val LIVE_VECTOR = byteArrayOf(
            0x55, 0xAA.toByte(), 0x19, 0xF0.toByte(), 0x03, 0xE8.toByte(), 0x00, 0x00,
            0x00, 0x00, 0x01, 0x2C, 0xFD.toByte(), 0xCA.toByte(), 0x00, 0x01,
            0xFF.toByte(), 0xF8.toByte(), 0x00, 0x18, 0x5A, 0x5A, 0x5A, 0x5A,
        )

        /** Documented 0x04 settings/odometer frame (BegodeDecoderTest vector B). */
        val SETTINGS_VECTOR = byteArrayOf(
            0x55, 0xAA.toByte(), 0x00, 0x0A, 0x4A, 0x12, 0x48, 0x00,
            0x1C, 0x20, 0x00, 0x2A, 0x00, 0x03, 0x00, 0x07,
            0x00, 0x08, 0x04, 0x18, 0x5A, 0x5A, 0x5A, 0x5A,
        )
    }
}
