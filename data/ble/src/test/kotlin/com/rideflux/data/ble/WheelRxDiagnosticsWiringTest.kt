/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.data.ble

import com.rideflux.domain.connection.ConnectionState
import com.rideflux.domain.transport.BleTransport
import com.rideflux.protocol.familyv.VeteranWheelCodec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The connection must hand the codec's receive-path counters to the diagnostic sink at the two
 * moments that make a "no data" report answerable:
 *
 *  * identification — the wheel works, and the line says what it was;
 *  * handshake timeout — the wheel connected but nothing usable arrived, and the line says whether
 *    bytes arrived at all and why they were rejected.
 *
 * Without this the rider's export contains no wheel-side evidence, which is why #48 could not be
 * diagnosed from the report as filed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WheelRxDiagnosticsWiringTest {

    private class FakeTransport : BleTransport {
        private val flow = MutableSharedFlow<ByteArray>(extraBufferCapacity = 64)
        override val incoming: Flow<ByteArray> = flow
        var connectCount = 0
        var disconnectCount = 0

        override suspend fun connect() {
            connectCount++
        }

        override suspend fun disconnect() {
            disconnectCount++
        }

        override suspend fun write(bytes: ByteArray) = Unit

        fun emit(bytes: ByteArray) {
            flow.tryEmit(bytes)
        }
    }

    /** A 36-byte Family V frame whose six-digit version makes hardware code `0050`. */
    private fun lynxFrame(): ByteArray {
        val bytes = ByteArray(36)
        bytes[0] = 0xDC.toByte()
        bytes[1] = 0x5A.toByte()
        bytes[2] = 0x5C.toByte()
        bytes[3] = 0x20
        bytes[4] = 0x3A
        bytes[5] = 0x02
        bytes[6] = 0x01
        bytes[7] = 0x2C
        bytes[28] = 0x13
        bytes[29] = 0xC4.toByte()
        return bytes
    }

    private fun connection(
        transport: FakeTransport,
        scope: CoroutineScope,
        lines: MutableList<String>,
    ): WheelConnectionImpl = WheelConnectionImpl(
        transport = transport,
        codec = VeteranWheelCodec("AA:BB:CC:DD:EE:FF"),
        scope = scope,
        clock = { 1_000L },
        onRxDiagnostics = { lines += it },
    )

    @Test
    fun `a decoded frame reports its identification and counters`() = runTest {
        val transport = FakeTransport()
        val lines = mutableListOf<String>()
        val conn = connection(transport, backgroundScope, lines)
        conn.start()
        runCurrent()

        transport.emit(lynxFrame())
        runCurrent()

        assertEquals(ConnectionState.Ready, conn.state.value)
        val line = requireNotNull(lines.firstOrNull()) { "identification must report diagnostics" }
        assertTrue("line was '$line'", line.startsWith("identified rx v1 "))
        assertTrue("line was '$line'", line.contains("notifications=1"))
        assertTrue("line was '$line'", line.contains("frames=1"))
        assertTrue("line was '$line'", line.contains("lastId=code=0050"))
        // Safe to hand to a third party.
        assertFalse("line was '$line'", line.contains("AA:BB"))
    }

    @Test
    fun `a silent wheel reports zero notifications on timeout`() = runTest {
        val transport = FakeTransport()
        val lines = mutableListOf<String>()
        val conn = connection(transport, backgroundScope, lines)
        conn.start()
        runCurrent()

        advanceTimeBy(15_001L)
        runCurrent()

        assertEquals(
            ConnectionState.Failed.Reason.HANDSHAKE_TIMEOUT,
            (conn.state.value as ConnectionState.Failed).reason,
        )
        val line = requireNotNull(lines.firstOrNull()) { "timeout must report diagnostics" }
        assertTrue("line was '$line'", line.startsWith("handshake-timeout rx v1 "))
        // The distinction that matters: did the link carry anything at all?
        assertTrue("line was '$line'", line.contains("notifications=0"))
        assertTrue("line was '$line'", line.contains("frames=0"))
        assertTrue("line was '$line'", line.contains("lastId=none"))
    }

    @Test
    fun `a wheel that only sends rejected bytes reports the reason`() = runTest {
        val transport = FakeTransport()
        val lines = mutableListOf<String>()
        val conn = connection(transport, backgroundScope, lines)
        conn.start()
        runCurrent()

        // Byte 3 = 0x1F is below the product's frame floor, so nothing decodes.
        val rejected = lynxFrame().also { it[3] = 0x1F }
        transport.emit(rejected)
        runCurrent()
        advanceTimeBy(15_001L)
        runCurrent()

        val line = requireNotNull(lines.firstOrNull()) { "timeout must report diagnostics" }
        assertTrue("line was '$line'", line.contains("notifications=1"))
        assertTrue("line was '$line'", line.contains("frames=0"))
        assertTrue("line was '$line'", line.contains("rejected="))
    }

    @Test
    fun `a codec that keeps no counters writes nothing`() = runTest {
        val transport = FakeTransport()
        val lines = mutableListOf<String>()
        // Family G does not implement diagnostics(): the default returns null, and the
        // connection must treat that as "nothing to report" rather than as zero traffic.
        val conn = WheelConnectionImpl(
            transport = transport,
            codec = com.rideflux.protocol.familyg.BegodeWheelCodec(deviceAddress = "AA:BB:CC:DD:EE:FF"),
            scope = backgroundScope,
            clock = { 1_000L },
            onRxDiagnostics = { lines += it },
        )
        conn.start()
        runCurrent()
        advanceTimeBy(15_001L)
        runCurrent()

        assertTrue("expected no diagnostic lines, got $lines", lines.isEmpty())
    }
}
