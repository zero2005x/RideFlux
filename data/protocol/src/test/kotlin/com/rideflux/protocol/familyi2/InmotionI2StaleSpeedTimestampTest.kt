/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.protocol.familyi2

import com.rideflux.domain.codec.DecodeEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * An I2 real-time record that is too short for the selected layout publishes
 * voltage/current only and re-sends the previous speed. That is a fresh frame
 * but *not* a fresh speed, so it must not advance the snapshot freshness stamp
 * the bridge, HUD and trip recorder use to decide the speed is current.
 *
 * The V11Y record is the mirror case: it really does decode a speed (vendor
 * offsets), so it must keep advancing the display-freshness stamp. Whether that
 * speed also feeds the motion interlock is `freshSpeed`'s separate decision
 * (#104/#105 own it); this test only pins the freshness stamp, so it stays valid
 * if that decision changes.
 */
class InmotionI2StaleSpeedTimestampTest {

    @Test
    fun `core-only record does not advance the freshness stamp of the speed it re-sends`() {
        val (codec, state) = v11AtFirmware("1.3.50")

        val full = codec.decode(state, realtime(fullV11EarlyRecord(speedHundredths = 2_000)))
            .singleTelemetry()
        val speedStamp = full.snapshot.timestampMillis
        assertTrue("a full record stamps the snapshot", speedStamp > 0L)
        assertEquals(20f, full.snapshot.speedKmh!!, 0.001f)
        assertTrue("the V11 early layout really decodes speed", full.freshSpeed)

        Thread.sleep(5L)
        // 8 bytes >= core minimum (4) but < the 16-byte V11 early layout.
        val short = codec.decode(state, realtime(ByteArray(8).also {
            it[0] = 0xD0.toByte(); it[1] = 0x20 // 84.00 V
            it[2] = 0xF4.toByte(); it[3] = 0x01 // 5.00 A
        })).singleTelemetry()

        assertEquals(
            "a record without a speed field must not claim a newer snapshot",
            speedStamp,
            short.snapshot.timestampMillis,
        )
        assertFalse("no speed was decoded from this record", short.freshSpeed)
        assertEquals("the previous speed is still carried for display", 20f, short.snapshot.speedKmh!!, 0.001f)
        assertEquals("the record's own voltage is published", 84f, short.snapshot.voltageV!!, 0.001f)

        Thread.sleep(5L)
        val nextFull = codec.decode(state, realtime(fullV11EarlyRecord(speedHundredths = 2_100)))
            .singleTelemetry()
        assertTrue(
            "a real speed record still advances the stamp",
            nextFull.snapshot.timestampMillis > speedStamp,
        )
    }

    @Test
    fun `a decoded V11Y speed still advances the freshness stamp`() {
        val (codec, state) = v11yAtFirmware("1.3.0")

        val first = codec.decode(state, realtime(v11yRecord(speedHundredths = 2_000))).singleTelemetry()
        assertEquals(20f, first.snapshot.speedKmh!!, 0.001f)

        Thread.sleep(5L)
        val second = codec.decode(state, realtime(v11yRecord(speedHundredths = 2_100))).singleTelemetry()
        assertTrue(
            "a decoded speed is fresh data for the display: a V11Y session must not read as stale",
            second.snapshot.timestampMillis > first.snapshot.timestampMillis,
        )
        assertEquals(21f, second.snapshot.speedKmh!!, 0.001f)
    }

    // ---- fixtures ------------------------------------------------------

    private fun v11AtFirmware(
        version: String,
    ): Pair<InmotionI2WheelCodec, WheelCodecState> {
        val codec = InmotionI2WheelCodec(ADDRESS)
        val state = codec.newState()
        codec.decode(state, mainInfo(carType = "V11"))
        codec.decode(state, mainInfo(version = version))
        return codec to state
    }

    private fun v11yAtFirmware(
        version: String,
    ): Pair<InmotionI2WheelCodec, WheelCodecState> {
        val codec = InmotionI2WheelCodec(ADDRESS)
        val state = codec.newState()
        codec.decode(state, mainInfo(carType = "V11Y"))
        codec.decode(state, mainInfo(version = version))
        return codec to state
    }

    private fun mainInfo(carType: String? = null, version: String? = null): ByteArray {
        val data = if (carType != null) {
            byteArrayOf(InmotionI2CommandBuilder.MAIN_INFO_CAR_TYPE.toByte()) +
                carType.toByteArray(Charsets.US_ASCII)
        } else {
            requireNotNull(version)
            val parts = version.split('.')
            ByteArray(25).also { raw ->
                raw[0] = InmotionI2CommandBuilder.MAIN_INFO_VERSION.toByte()
                raw[11] = (parts.getOrNull(2)?.toInt() ?: 0).toByte()
                raw[12] = 0
                raw[13] = (parts.getOrNull(1)?.toInt() ?: 0).toByte()
                raw[14] = (parts.getOrNull(0)?.toInt() ?: 0).toByte()
            }
        }
        return frame(InmotionI2CommandBuilder.CMD_MAIN_INFO, data)
    }

    private fun realtime(data: ByteArray): ByteArray =
        frame(InmotionI2CommandBuilder.CMD_REALTIME, data)

    private fun fullV11EarlyRecord(speedHundredths: Int): ByteArray = ByteArray(56).also { data ->
        data[0] = 0xD0.toByte(); data[1] = 0x20 // 84.00 V
        data[2] = 0xF4.toByte(); data[3] = 0x01 // 5.00 A
        data[4] = (speedHundredths and 0xFF).toByte()
        data[5] = ((speedHundredths ushr 8) and 0xFF).toByte()
        data[12] = 0x64; data[13] = 0x00 // 1000 m
        data[16] = 85
        data[17] = 0xD3.toByte() // 35 C
    }

    private fun v11yRecord(speedHundredths: Int): ByteArray = ByteArray(74).also { data ->
        data[0] = 0xD0.toByte(); data[1] = 0x20 // 84.00 V
        data[2] = 0xF4.toByte(); data[3] = 0x01 // 5.00 A
        data[8] = (speedHundredths and 0xFF).toByte()
        data[9] = ((speedHundredths ushr 8) and 0xFF).toByte()
        data[0x22] = 0x88.toByte(); data[0x23] = 0x13 // 50 %
    }

    private fun frame(cmd: Int, data: ByteArray): ByteArray {
        val body = byteArrayOf(
            InmotionI2Codec.FLAGS_DEFAULT.toByte(),
            (data.size + 1).toByte(),
            cmd.toByte(),
        ) + data
        val escaped = InmotionI2Codec.escape(body)
        val checksum = InmotionI2Codec.xorChecksum8(body)
        return byteArrayOf(InmotionI2Codec.PREAMBLE_BYTE, InmotionI2Codec.PREAMBLE_BYTE) +
            escaped + byteArrayOf(checksum.toByte())
    }

    private fun List<DecodeEvent>.singleTelemetry(): DecodeEvent.TelemetryUpdate =
        filterIsInstance<DecodeEvent.TelemetryUpdate>().single()

    private companion object {
        const val ADDRESS = "AA:BB:CC:DD:EE:FF"
    }
}

/** Alias so the fixtures can name the codec state type without importing the sealed interface. */
private typealias WheelCodecState = com.rideflux.domain.codec.WheelCodec.State
