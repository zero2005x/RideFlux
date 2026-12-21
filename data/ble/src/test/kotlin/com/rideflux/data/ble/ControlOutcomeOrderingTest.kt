/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.data.ble

import com.rideflux.domain.codec.DecodeEvent
import com.rideflux.domain.command.BlockedReason
import com.rideflux.domain.command.CommandOutcome
import com.rideflux.domain.command.WheelCommand
import com.rideflux.domain.telemetry.WheelTelemetry
import com.rideflux.domain.wheel.WheelCapabilities
import com.rideflux.domain.wheel.WheelFamily
import com.rideflux.domain.wheel.WheelIdentity
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract tests for `#91`: support is evaluated before safety/session gating,
 * and every refusal carries a typed [BlockedReason] rather than
 * [CommandOutcome.InvalidArgument].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ControlOutcomeOrderingTest {

    @Test
    fun `unsupported capability while moving returns Unsupported without calling encoder`() = runTest {
        var now = 100L
        val transport = FakeBleTransport()
        val codec = FakeWheelCodec().apply {
            onDecode = { bytes ->
                when (bytes[0].toInt()) {
                    0 -> listOf(
                        DecodeEvent.Identified(
                            identity = WheelIdentity("AA:BB:CC:DD:EE:FF", WheelFamily.G, "ReadOnly"),
                            capabilities = capabilities(powerOff = false, calibration = true, beep = true),
                        ),
                    )
                    else -> listOf(
                        DecodeEvent.TelemetryUpdate(
                            WheelTelemetry(timestampMillis = now, speedKmh = 18f),
                            freshSpeed = true,
                        ),
                    )
                }
            }
            onEncode = { listOf(byteArrayOf(0x42)) }
        }
        val conn = WheelConnectionImpl(transport, codec, backgroundScope, clock = { now })
        conn.start()
        runCurrent()
        transport.emit(byteArrayOf(0)) // Identified with powerOff = false, calibration = true
        transport.emit(byteArrayOf(1)) // Moving at 18 km/h
        runCurrent()
        transport.writes.clear()
        codec.encodeCalls.clear()

        // Unsupported critical command while moving -> Unsupported, never Blocked
        assertEquals(CommandOutcome.Unsupported(WheelCommand.PowerOff), conn.powerOff())
        assertTrue("encoder must not run when capability is false", codec.encodeCalls.isEmpty())

        // Supported critical command while moving -> Blocked(Moving)
        assertEquals(
            CommandOutcome.Blocked(WheelCommand.Calibrate, BlockedReason.Moving),
            conn.calibrate(),
        )
        assertTrue("no bytes may reach the wheel when blocked", transport.writes.isEmpty())

        // Supported benign command while moving -> Success
        assertEquals(CommandOutcome.Success, conn.beep())
        assertEquals(1, transport.writes.size)
        conn.close()
    }

    @Test
    fun `empty encoder output while moving returns Unsupported before motion interlock`() = runTest {
        var now = 100L
        val transport = FakeBleTransport()
        val codec = FakeWheelCodec().apply {
            onDecode = {
                listOf(
                    DecodeEvent.TelemetryUpdate(
                        WheelTelemetry(timestampMillis = now, speedKmh = 22f),
                        freshSpeed = true,
                    ),
                )
            }
            onEncode = { emptyList() }
        }
        val conn = WheelConnectionImpl(transport, codec, backgroundScope, clock = { now })
        conn.start()
        runCurrent()
        transport.emit(byteArrayOf(1))
        runCurrent()

        assertEquals(CommandOutcome.Unsupported(WheelCommand.PowerOff), conn.powerOff())
        assertEquals(CommandOutcome.Unsupported(WheelCommand.Calibrate), conn.calibrate())
        assertTrue(transport.writes.isEmpty())
        conn.close()
    }

    @Test
    fun `encoder IllegalArgumentException remains InvalidArgument while safety gates return Blocked`() = runTest {
        var now = 100L
        val transport = FakeBleTransport()
        val codec = FakeWheelCodec().apply {
            onDecode = { bytes ->
                listOf(
                    DecodeEvent.TelemetryUpdate(
                        WheelTelemetry(timestampMillis = now, speedKmh = bytes[0].toInt().toFloat()),
                        freshSpeed = true,
                    ),
                )
            }
            onEncode = { cmd ->
                if (cmd is WheelCommand.SetRideMode && cmd.modeCode == 99) {
                    throw IllegalArgumentException("mode 99 out of range")
                }
                listOf(byteArrayOf(0x11))
            }
        }
        val conn = WheelConnectionImpl(transport, codec, backgroundScope, clock = { now })
        conn.start()
        runCurrent()

        // Encoder parameter validation runs before motion gating too
        val invalid = conn.dispatch(WheelCommand.SetRideMode(99))
        assertTrue("expected InvalidArgument, got $invalid", invalid is CommandOutcome.InvalidArgument)

        // Zero frames < 3 -> Blocked(NotStationaryConfirmed)
        transport.emit(byteArrayOf(0))
        runCurrent()
        assertEquals(
            CommandOutcome.Blocked(WheelCommand.Calibrate, BlockedReason.NotStationaryConfirmed),
            conn.calibrate(),
        )

        // 3 fresh zero frames -> Success
        now = 200L; transport.emit(byteArrayOf(0)); runCurrent()
        now = 300L; transport.emit(byteArrayOf(0)); runCurrent()
        assertEquals(CommandOutcome.Success, conn.calibrate())

        // Stale sample (> 1500 ms) -> Blocked(TelemetryStale)
        now = 2_000L
        assertEquals(
            CommandOutcome.Blocked(WheelCommand.Calibrate, BlockedReason.TelemetryStale),
            conn.calibrate(),
        )

        // Raw command -> Blocked(Forbidden) regardless of state
        val raw = WheelCommand.Raw(byteArrayOf(0x01, 0x02))
        assertEquals(CommandOutcome.Blocked(raw, BlockedReason.Forbidden), conn.dispatch(raw))
        conn.close()
    }

    @Test
    fun `multi-frame critical command re-checks motion interlock before every frame write`() = runTest {
        var now = 100L
        val incoming = MutableSharedFlow<ByteArray>(extraBufferCapacity = 16)
        val writes = mutableListOf<ByteArray>()
        var onFirstWrite: (() -> Unit)? = null
        val transport = object : com.rideflux.domain.transport.BleTransport {
            override val incoming: Flow<ByteArray> = incoming
            override suspend fun connect() = Unit
            override suspend fun disconnect() = Unit
            override suspend fun write(bytes: ByteArray) {
                writes += bytes.copyOf()
                if (writes.size == 1) onFirstWrite?.invoke()
            }
        }
        val codec = FakeWheelCodec().apply {
            onDecode = { bytes ->
                listOf(
                    DecodeEvent.TelemetryUpdate(
                        WheelTelemetry(timestampMillis = now, speedKmh = bytes[0].toInt().toFloat()),
                        freshSpeed = true,
                    ),
                )
            }
            onEncode = { listOf(byteArrayOf(0x01), byteArrayOf(0x02)) }
        }
        val conn = WheelConnectionImpl(transport, codec, backgroundScope, clock = { now })
        conn.start()
        runCurrent()
        repeat(3) { step ->
            now = 100L + step * 50L
            incoming.tryEmit(byteArrayOf(0))
            runCurrent()
        }
        writes.clear()

        onFirstWrite = {
            now = 300L
            incoming.tryEmit(byteArrayOf(5)) // wheel starts moving at 5 km/h after frame 1
            runCurrent()
        }

        val outcome = conn.powerOff()
        assertEquals(CommandOutcome.Blocked(WheelCommand.PowerOff, BlockedReason.Moving), outcome)
        assertEquals("second stage of power-off must be aborted once motion is observed", 1, writes.size)
        conn.close()
    }

    private fun capabilities(
        powerOff: Boolean,
        calibration: Boolean,
        beep: Boolean,
    ) = WheelCapabilities(
        headlight = true,
        horn = false,
        beep = beep,
        ledStrip = false,
        decorativeLights = false,
        rideModes = true,
        maxSpeed = true,
        tiltback = false,
        pedalSensitivity = false,
        pedalHorizontal = false,
        calibration = calibration,
        powerOff = powerOff,
        volume = false,
        playSound = false,
        pinUnlock = false,
        asyncAlerts = true,
    )
}
