/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.app.recording

import com.rideflux.core.location.TripLocation
import com.rideflux.core.location.TripLocationSource
import com.rideflux.domain.command.CommandOutcome
import com.rideflux.domain.command.WheelCommand
import com.rideflux.domain.codec.DecodeEvent
import com.rideflux.domain.codec.WheelCodec
import com.rideflux.domain.connection.ConnectionState
import com.rideflux.domain.connection.WheelConnection
import com.rideflux.domain.repository.DiscoveredWheel
import com.rideflux.domain.repository.WheelRepository
import com.rideflux.domain.ride.ImportResult
import com.rideflux.domain.ride.Trip
import com.rideflux.domain.ride.TripRepository
import com.rideflux.domain.ride.TripSample
import com.rideflux.domain.telemetry.WheelAlert
import com.rideflux.domain.telemetry.WheelTelemetry
import com.rideflux.domain.telemetry.WheelTelemetryMerge
import com.rideflux.domain.wheel.BegodeProtocolProfile
import com.rideflux.domain.wheel.WheelCapabilities
import com.rideflux.domain.wheel.WheelFamily
import com.rideflux.domain.wheel.WheelIdentity
import com.rideflux.protocol.familyg.BegodeWheelCodec
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The recorder pauses while the telemetry it integrates is not fresh
 * (`RecordingSession.TELEMETRY_MAX_AGE_MILLIS`), and the pause becomes
 * `ending_silence_timeout` after the grace period (already pinned by
 * `RecordingSessionTest.silentWheelDoesNotRecordOldSpeedForever`).
 *
 * A packet that re-dates the speed it re-sends keeps the recorder believing the
 * speed is current, so the trip file keeps growing with a measurement nobody is
 * taking. The telemetry stream here is produced by the real Family-G codec and
 * merged exactly like `WheelConnectionImpl` does; the clocks are the real ones,
 * because both the codec and the recorder read `System.currentTimeMillis`.
 */
class RecordingRetainedSpeedStaleTest {

    @Test
    fun `a stopped speed packet cannot keep the trip recording`() = runBlocking {
        val fixture = Fixture()
        val codec = BegodeWheelCodec(deviceAddress = ADDRESS, profile = { BegodeProtocolProfile.A2_CAPTURED })
        val codecState = codec.newState()

        // The wheel reports 36 km/h on packet 0x00 …
        fixture.connection.telemetry.value = replay(fixture.connection.telemetry.value, codec, codecState, LIVE_VECTOR)
        val job = launch { fixture.session().record("wheel", WheelFamily.G) }
        try {
            withTimeout(5_000L) {
                while (fixture.trips.samples.isEmpty()) delay(20L)
            }
            assertEquals(36f, fixture.state.value.statistics.maxSpeedKmh!!, 0.001f)

            // … then only packets 0x07 (PWM / motor temperature) keep arriving, five a second.
            repeat(30) { index ->
                delay(200L)
                fixture.connection.telemetry.value = replay(
                    fixture.connection.telemetry.value,
                    codec,
                    codecState,
                    extended(pwm = 30 + index),
                )
            }

            assertTrue(
                "the recorder must stop integrating once no speed frame refreshes the snapshot, events=${fixture.events}",
                fixture.events.contains("paused_stale_telemetry"),
            )
            val samplesAtPause = fixture.trips.samples.size
            assertTrue("the 36 km/h sample was recorded", samplesAtPause in 1..5)

            // Two more seconds of speed-less packets must not append anything.
            repeat(10) { index ->
                delay(200L)
                fixture.connection.telemetry.value = replay(
                    fixture.connection.telemetry.value,
                    codec,
                    codecState,
                    extended(pwm = 100 + index),
                )
            }
            assertEquals(
                "a stale speed must not keep adding samples",
                samplesAtPause,
                fixture.trips.samples.size,
            )
        } finally {
            withContext(NonCancellable) { job.cancelAndJoin() }
        }
    }

    // ---- fixtures ------------------------------------------------------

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

    private class Fixture {
        val connection = FakeConnection()
        val trips = FakeTrips()
        val locations = FakeLocations()
        val state = MutableStateFlow(RecordingUiState())
        val errors = mutableListOf<Throwable>()
        val events = mutableListOf<String>()
        private val wheels = object : WheelRepository {
            override fun scan() = flowOf(emptyList<DiscoveredWheel>())
            override fun activeConnections() = flowOf(emptyMap<String, WheelConnection>())
            override suspend fun connect(address: String, expectedFamily: WheelFamily?) = connection
        }

        fun session() = RecordingSession(
            wheels,
            trips,
            locations,
            state,
            { errors.add(it) },
            onEvent = { events.add(it) },
        )
    }

    private class FakeLocations : TripLocationSource {
        override fun hasPermission() = true
        override fun locations() = flow<TripLocation> { awaitCancellation() }
    }

    private class FakeTrips : TripRepository {
        var finishCount = 0
        var finished: Trip? = null
        val samples = mutableListOf<TripSample>()
        override suspend fun createTrip(trip: Trip): Long = 1L
        override suspend fun appendSample(sample: TripSample) { samples.add(sample) }
        override suspend fun finishTrip(trip: Trip) { finishCount += 1; finished = trip }
        override fun observeTrips(wheelAddress: String?) = flowOf(emptyList<Trip>())
        override fun observeTrip(tripId: Long) = flowOf<Trip?>(null)
        override fun observeSamples(tripId: Long) = flowOf(samples.toList())
        override suspend fun deleteTrip(tripId: Long) = Unit
        override suspend fun clearAll() = Unit
        override suspend fun recoverIncompleteTrips() = Unit
        override suspend fun getAllTrips() = emptyList<Trip>()
        override suspend fun getAllSamples() = samples.toList()
        override suspend fun getSamples(tripId: Long) = samples.toList()
        override suspend fun importTrips(
            tripsWithSamples: List<Pair<Trip, List<TripSample>>>,
            replaceAll: Boolean,
        ) = ImportResult(tripsImported = 0, tripsSkipped = 0, samplesImported = 0)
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
