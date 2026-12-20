/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.protocol.familyk

import com.rideflux.domain.codec.DecodeEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The snapshot freshness stamp has to describe the *speed* in the snapshot, not
 * the last frame of any kind.
 *
 * [com.rideflux.domain.telemetry.WheelTelemetry.timestampMillis] is what the
 * bridge (v3 frame flags bit0), the HUD's STALE badge and the trip recorder use
 * to answer "is the speed on screen current?". Page B carries no speed field —
 * it re-sends page A's value — so letting page B advance the stamp makes a
 * stopped speed page look live forever.
 *
 * These assertions are on the codec's public [DecodeEvent.TelemetryUpdate]
 * output only; no private call order is asserted.
 */
class KingSongStaleSpeedTimestampTest {

    @Test
    fun `page B does not advance the freshness stamp of the speed it re-sends`() {
        val codec = KingSongWheelCodec(deviceAddress = ADDRESS)
        val state = codec.newState()

        val pageA = codec.decode(state, livePageA(speedHundredths = 2_500)).singleTelemetry()
        val speedStamp = pageA.snapshot.timestampMillis
        assertTrue("a page A frame stamps the snapshot", speedStamp > 0L)
        assertNotNull("fixture sanity: page A decodes speed", pageA.snapshot.speedKmh)

        Thread.sleep(5L)
        val pageB = codec.decode(state, livePageB(tripMeters = 900)).singleTelemetry()

        assertEquals(
            "page B has no speed field, so it must not claim a newer snapshot than the last speed sample",
            speedStamp,
            pageB.snapshot.timestampMillis,
        )
        assertEquals(
            "the page A speed is still carried for display",
            pageA.snapshot.speedKmh!!,
            pageB.snapshot.speedKmh!!,
            0.001f,
        )
        assertEquals("page B's own field is published", 900, pageB.snapshot.tripDistanceMetres)

        Thread.sleep(5L)
        val nextPageA = codec.decode(state, livePageA(speedHundredths = 2_600)).singleTelemetry()
        assertTrue(
            "a real speed frame still advances the stamp",
            nextPageA.snapshot.timestampMillis > speedStamp,
        )
    }

    private fun List<DecodeEvent>.singleTelemetry(): DecodeEvent.TelemetryUpdate =
        filterIsInstance<DecodeEvent.TelemetryUpdate>().single()

    /** Page A (`0xA9`): the only page with a speed field. */
    private fun livePageA(speedHundredths: Int): ByteArray = ByteArray(20).also { bytes ->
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
    private fun livePageB(tripMeters: Long): ByteArray = ByteArray(20).also { bytes ->
        bytes[0] = 0xAA.toByte()
        bytes[1] = 0x55
        bytes[2] = (tripMeters and 0xFF).toByte()
        bytes[3] = ((tripMeters ushr 8) and 0xFF).toByte()
        bytes[12] = 0x01
        bytes[13] = 0x01
        bytes[14] = 0xA0.toByte(); bytes[15] = 0x0F // 40.00 C
        bytes[16] = 0xB9.toByte()
        bytes[18] = 0x5A
        bytes[19] = 0x5A
    }

    private companion object {
        const val ADDRESS = "AA:BB:CC:DD:EE:FF"
    }
}
