/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.protocol.familyv

import com.rideflux.domain.codec.DecodeEvent
import com.rideflux.domain.codec.WheelRejectReason
import com.rideflux.domain.wheel.WheelControlContract
import com.rideflux.domain.wheel.WheelIdentityEvidence
import com.rideflux.domain.wheel.WheelTelemetryCoverage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The receive-path evidence Family V publishes so a "no data" report can be answered.
 *
 * Issue #48 reported a Lynx with every tab empty and every control inert. Neither symptom can be
 * diagnosed from a description, and none of it survives in logcat after the fact, so the codec now
 * counts what it received, what it accepted, why it rejected the rest and what it last identified —
 * and states how much of the device it actually knows.
 *
 * The frames here are synthetic but structurally exact: the same 4-byte header, voltage/speed at
 * offsets 4..7 and the six-digit version at offsets 28..29 that the vendor's own receive chain
 * reads. No claim is made that 79 bytes with a 4-byte trailer is the wire shape — see
 * LIMITATIONS in the handoff; the point of the test is what the *product* does with such a
 * notification, not what the wire is.
 */
class VeteranDiagnosticsTest {

    // ---------------------------------------------------------------- fixtures

    /**
     * A frame whose offsets match the vendor's layout.
     *
     * [lengthByte] is written at offset 3 (the product's declared frame length), [firmwareRaw] at
     * offsets 28/29 (the six-digit version the hardware code is derived from), and the frame is
     * padded to [totalBytes] with zeros — a real Lynx notification is longer than the 36 bytes the
     * product's length byte describes.
     */
    private fun frame(
        lengthByte: Int = 0x20,
        totalBytes: Int = 36,
        firmwareRaw: Int = 5060,
        voltageHundredthsV: Int = 14850,
        speedTenthsKmh: Int = 300,
    ): ByteArray {
        val bytes = ByteArray(totalBytes)
        bytes[0] = 0xDC.toByte()
        bytes[1] = 0x5A.toByte()
        bytes[2] = 0x5C.toByte()
        bytes[3] = lengthByte.toByte()
        bytes[4] = (voltageHundredthsV ushr 8).toByte()
        bytes[5] = voltageHundredthsV.toByte()
        bytes[6] = (speedTenthsKmh ushr 8).toByte()
        bytes[7] = speedTenthsKmh.toByte()
        bytes[28] = (firmwareRaw ushr 8).toByte()
        bytes[29] = firmwareRaw.toByte()
        return bytes
    }

    private fun decode(
        bytes: ByteArray,
        codec: VeteranWheelCodec = VeteranWheelCodec("AA:BB:CC:DD:EE:FF"),
        state: VeteranWheelCodec.VeteranState = codec.newState() as VeteranWheelCodec.VeteranState,
    ): List<DecodeEvent> = codec.decode(state, bytes)

    private fun List<DecodeEvent>.support() =
        filterIsInstance<DecodeEvent.Identified>().first().support

    private fun diagnosticsOf(
        state: VeteranWheelCodec.VeteranState,
        codec: VeteranWheelCodec,
    ) = requireNotNull(codec.diagnostics(state)) { "Family V must publish receive counters" }

    // ------------------------------------------------------------ counters

    @Test
    fun `a fresh session reports zero traffic rather than missing counters`() {
        val codec = VeteranWheelCodec("AA:BB:CC:DD:EE:FF")
        val state = codec.newState() as VeteranWheelCodec.VeteranState

        val counters = diagnosticsOf(state, codec)

        assertEquals(0L, counters.notifications)
        assertEquals(0L, counters.decodedFrames)
        assertEquals(0L, counters.rejectedFrames)
        assertEquals(0L, counters.incomplete)
        assertEquals(0L, counters.unknownModelFrames)
        assertNull(counters.lastIdentification)
        assertFalse(counters.receivedButNeverDecoded)
    }

    @Test
    fun `one notification yields one frame and the tail is resynchronised byte by byte`() {
        // A vendor-shaped notification: the product's length byte says 32, so 4 + 32 = 36 bytes
        // are consumed and the remaining 43 are resynchronised. This records the storm as it is
        // today: 40 rejections plus a 3-byte wait. It is the number that will change if the
        // trailer is ever handled instead of skipped.
        val codec = VeteranWheelCodec("AA:BB:CC:DD:EE:FF")
        val state = codec.newState() as VeteranWheelCodec.VeteranState
        val events = decode(frame(totalBytes = 79), codec, state)

        val counters = diagnosticsOf(state, codec)

        assertEquals(1L, counters.notifications)
        assertEquals(1L, counters.decodedFrames)
        assertTrue(
            "expected the 43-byte tail to be resynchronised, saw magic=${counters.rejectedByMagic}",
            counters.rejectedByMagic >= 40L,
        )
        assertEquals(0L, counters.rejectedByLength)
        assertEquals(0L, counters.rejectedByCrc)
        assertFalse(counters.receivedButNeverDecoded)
        assertEquals(1, events.filterIsInstance<DecodeEvent.TelemetryUpdate>().size)
        assertEquals(148.50f, events.filterIsInstance<DecodeEvent.TelemetryUpdate>().first().snapshot.voltageV)
    }

    @Test
    fun `a length byte below the frame floor rejects the whole notification`() {
        // If the byte at offset 3 is not a length — the vendor never reads it — a value below the
        // product's floor rejects every frame. This is the shape of a total "no data" session and
        // is exactly what the counters must be able to show.
        val codec = VeteranWheelCodec("AA:BB:CC:DD:EE:FF")
        val state = codec.newState() as VeteranWheelCodec.VeteranState
        val events = decode(frame(lengthByte = 0x1F), codec, state)

        val counters = diagnosticsOf(state, codec)

        assertEquals(1L, counters.notifications)
        assertEquals(0L, counters.decodedFrames)
        assertEquals(1L, counters.rejectedByLength)
        assertTrue(counters.rejectedFrames >= 1L)
        assertTrue(counters.receivedButNeverDecoded)
        assertEquals(1L, counters.count(WheelRejectReason.LENGTH))
        assertTrue(events.none { it is DecodeEvent.TelemetryUpdate })
        assertNull(counters.lastIdentification)
    }

    @Test
    fun `a checksum failure is counted as CRC and never as a length problem`() {
        // length 50 > 38 makes the decoder expect a CRC trailer; these bytes carry none, so the
        // frame is rejected. Nothing here tightens or loosens the geometry — it only records which
        // reason fired, which is what a report needs.
        val codec = VeteranWheelCodec("AA:BB:CC:DD:EE:FF")
        val state = codec.newState() as VeteranWheelCodec.VeteranState
        val events = decode(frame(lengthByte = 50, totalBytes = 54), codec, state)

        val counters = diagnosticsOf(state, codec)

        assertEquals(0L, counters.decodedFrames)
        assertEquals(1L, counters.rejectedByCrc)
        assertEquals(0L, counters.rejectedByLength)
        assertEquals(1L, counters.count(WheelRejectReason.CRC))
        assertTrue(events.none { it is DecodeEvent.TelemetryUpdate })
    }

    @Test
    fun `an uncatalogued hardware code keeps its raw code in the diagnostics`() {
        // 999 -> "000999" -> hardware "0009", which is not in the table. The rider's report is
        // only actionable if it carries the code the wheel actually sent.
        val codec = VeteranWheelCodec("AA:BB:CC:DD:EE:FF")
        val state = codec.newState() as VeteranWheelCodec.VeteranState
        decode(frame(firmwareRaw = 999), codec, state)

        val counters = diagnosticsOf(state, codec)
        val lastId = requireNotNull(counters.lastIdentification)

        assertEquals(1L, counters.decodedFrames)
        assertEquals(1L, counters.unknownModelFrames)
        assertTrue("lastId was '$lastId'", lastId.contains("code=0009"))
        assertTrue("lastId was '$lastId'", lastId.contains("model=unknown"))
        assertTrue("lastId was '$lastId'", lastId.contains("profile=UNKNOWN"))
        assertTrue("lastId was '$lastId'", lastId.contains("soc=none"))
    }

    @Test
    fun `a catalogued model records its code, name and firmware`() {
        val codec = VeteranWheelCodec("AA:BB:CC:DD:EE:FF")
        val state = codec.newState() as VeteranWheelCodec.VeteranState
        decode(frame(firmwareRaw = 5060), codec, state)

        val counters = diagnosticsOf(state, codec)
        val lastId = requireNotNull(counters.lastIdentification)

        assertEquals(0L, counters.unknownModelFrames)
        assertTrue("lastId was '$lastId'", lastId.contains("code=0050"))
        assertTrue("lastId was '$lastId'", lastId.contains("model=LYNX"))
        assertTrue("lastId was '$lastId'", lastId.contains("fw=005.0.60"))
        assertTrue("lastId was '$lastId'", lastId.contains("profile=LEGACY"))
        assertTrue("lastId was '$lastId'", lastId.contains("soc=curve"))
    }

    // ------------------------------------------------------------- support

    @Test
    fun `a recognised model publishes model-and-firmware evidence with no control contract`() {
        val events = decode(frame(firmwareRaw = 5060))
        val support = requireNotNull(events.support()) { "Family V must publish a support statement" }

        assertEquals(WheelIdentityEvidence.MODEL_AND_FIRMWARE, support.identityEvidence)
        assertEquals(WheelTelemetryCoverage.MODEL_LAYOUT, support.telemetryCoverage)
        assertEquals(WheelControlContract.NONE, support.controlContract)
        assertEquals("control-contract-not-closed", support.reason)
        assertTrue("a read-only family is always limited", support.isLimited)
        // The identity itself still names the model. The table's own spelling is kept: it is the
        // vendor's key, not a marketing string.
        val identity = events.filterIsInstance<DecodeEvent.Identified>().first().identity
        assertEquals("LYNX", identity.modelName)
        assertEquals("005.0.60", identity.firmwareVersion)
    }

    @Test
    fun `an uncatalogued model publishes family-only evidence naming the raw code`() {
        val events = decode(frame(firmwareRaw = 999))
        val support = requireNotNull(events.support()) { "Family V must publish a support statement" }

        assertEquals(WheelIdentityEvidence.FAMILY_ONLY, support.identityEvidence)
        assertEquals(WheelTelemetryCoverage.CORE_ELECTRICAL, support.telemetryCoverage)
        assertEquals(WheelControlContract.NONE, support.controlContract)
        assertEquals("model-unknown", support.reason)
        assertTrue("a read-only family is always limited", support.isLimited)
        assertFalse(support.telemetryComplete)
        val detail = requireNotNull(support.detail)
        assertTrue("detail was '$detail'", detail.contains("0009"))
        // The rider gets a translated "model not recognised" notice, not a supported-looking page.
        assertEquals("Veteran", events.filterIsInstance<DecodeEvent.Identified>().first().identity.modelName)
    }

    @Test
    fun `the support reason is one the dashboard can translate`() {
        // The dashboard maps a closed set of reasons to translated copy and falls back to a
        // generic sentence otherwise. Both Family V reasons must be in that set, or the rider sees
        // "reason unknown" instead of the actual limitation.
        val known = setOf(
            "model-unknown",
            "firmware-unknown",
            "layout-unestablished",
            "layout-partial",
            "control-contract-not-closed",
            "unidentified",
        )

        val catalogued = requireNotNull(decode(frame(firmwareRaw = 5060)).support())
        val uncatalogued = requireNotNull(decode(frame(firmwareRaw = 999)).support())

        assertTrue("${catalogued.reason} is not translated", catalogued.reason in known)
        assertTrue("${uncatalogued.reason} is not translated", uncatalogued.reason in known)
    }

    // ---------------------------------------------------------- redaction

    @Test
    fun `the diagnostic line carries no device address`() {
        val codec = VeteranWheelCodec("AA:BB:CC:DD:EE:FF")
        val state = codec.newState() as VeteranWheelCodec.VeteranState
        decode(frame(totalBytes = 79), codec, state)

        val line = diagnosticsOf(state, codec).toLogLine()

        assertTrue("line was '$line'", line.startsWith("rx v1 "))
        assertTrue("line was '$line'", line.contains("notifications=1"))
        assertTrue("line was '$line'", line.contains("frames=1"))
        assertFalse("the MAC must never reach the export: '$line'", line.contains("AA:BB"))
        assertFalse("the MAC must never reach the export: '$line'", line.uppercase().contains("AA:BB:CC"))
        assertNotNull(diagnosticsOf(state, codec).toFields()["lastIdentification"])
    }
}
