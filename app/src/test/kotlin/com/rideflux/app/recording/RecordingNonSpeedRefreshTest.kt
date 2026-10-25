/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.app.recording

import com.rideflux.core.location.TripLocation
import com.rideflux.core.location.TripLocationSource
import com.rideflux.domain.codec.DecodeEvent
import com.rideflux.domain.codec.WheelCodec
import com.rideflux.domain.command.CommandOutcome
import com.rideflux.domain.command.WheelCommand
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
import com.rideflux.protocol.familyi2.InmotionI2CommandBuilder
import com.rideflux.protocol.familyi2.InmotionI2WheelCodec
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
 * X3 turns [WheelTelemetry.timestampMillis] into "the time of the last frame that really
 * decoded a speed". A record that only carries voltage / current / temperature must still
 * reach the trip recorder: the voltage and current it measures are new data even though the
 * speed word (and therefore the stamp) is retained.
 *
 * The telemetry here is produced by the **real** Family-I2 / Family-G codecs and merged
 * exactly like `WheelConnectionImpl` (`WheelTelemetryMerge.merge`, `fallbackTimestampMillis
 * = clock()`). The assertions read what the recorder persists through the public
 * [TripRepository.appendSample] and what it shows through [RecordingUiState.samples].
 *
 * `RecordingRetainedSpeedStaleTest` owns the opposite direction (a speed-less frame that
 * keeps arriving must make the recorder pause); this file only pins that the non-speed
 * payload is not dropped while the snapshot is still within `TELEMETRY_MAX_AGE_MILLIS`.
 */
class RecordingNonSpeedRefreshTest {

    @Test
    fun anInmotionCoreOnlyRecordPersistsTheNewVoltageWhileTheSpeedIsRetained() = runBlocking {
        val fixture = Fixture()
        val codec = InmotionI2WheelCodec(ADDRESS)
        val state = codec.newState()
        decode(codec, state, carType("V11"))
        decode(codec, state, firmware(major = 1, minor = 3, patch = 50))

        // 84.00 V / 5.00 A / 20.00 km/h from the 56-byte V11-early record.
        val liveSnapshot = feed(
            fixture.connection.telemetry.value,
            codec,
            state,
            realtime(fullV11EarlyRecord(2_000)),
        )
        fixture.telemetry(liveSnapshot)
        assertEquals(84f, fixture.connection.telemetry.value.voltageV!!, 0.001f)

        val job = launch { fixture.session().record("wheel", WheelFamily.I2) }
        try {
            val live = await("the recorded speed sample") {
                fixture.trips.samples.firstOrNull { it.speedKmh == 20f }
            }
            assertEquals("the speed frame is recorded", 20f, live.speedKmh!!, 0.001f)
            assertEquals(84f, live.voltageV!!, 0.001f)

            // 8 bytes: the shared core only. No speed word, so the new voltage keeps the
            // timestamp of the last speed frame — it must still be recorded.
            val coreOnly = feed(
                fixture.connection.telemetry.value,
                codec,
                state,
                realtime(coreOnlyRecord(voltageHundredths = 8_200, currentHundredths = 300)),
            )
            assertEquals(
                "the core-only record keeps the freshness stamp of the last speed frame",
                liveSnapshot.timestampMillis,
                coreOnly.timestampMillis,
            )
            fixture.telemetry(coreOnly)

            val refreshed = await("the recorded 82 V sample") {
                fixture.trips.samples.firstOrNull { it.voltageV == 82f }
            }
            assertEquals("the new voltage is what the recorder persisted", 82f, refreshed.voltageV!!, 0.001f)
            assertEquals("and the current from the same record", 3f, refreshed.currentA!!, 0.001f)
            assertEquals("the retained speed is still attached", 20f, refreshed.speedKmh!!, 0.001f)
            assertEquals(
                "the live recording UI shows the same sample",
                82f,
                fixture.state.value.samples.last().voltageV!!,
                0.001f,
            )
            assertTrue(
                "the recorder never paused: the snapshot was still within the max age, events=${fixture.events}",
                fixture.events.none { it == "paused_stale_telemetry" },
            )
        } finally {
            withContext(NonCancellable) { job.cancelAndJoin() }
        }
    }

    @Test
    fun aBegodePacketWithoutASpeedWordPersistsTheNewPwmAndKeepsTheVoltage() = runBlocking {
        val fixture = Fixture()
        val codec = BegodeWheelCodec(deviceAddress = ADDRESS, profile = { BegodeProtocolProfile.A2_CAPTURED })
        val state = codec.newState()

        val liveSnapshot = feed(fixture.connection.telemetry.value, codec, state, BEGODE_LIVE_VECTOR)
        fixture.telemetry(liveSnapshot)
        val liveVoltage = requireNotNull(fixture.connection.telemetry.value.voltageV) {
            "fixture: the 0x00 live frame carries voltage"
        }

        val job = launch { fixture.session().record("wheel", WheelFamily.G) }
        try {
            val live = await("the recorded speed sample") {
                fixture.trips.samples.firstOrNull { it.speedKmh == 36f }
            }
            assertEquals(36f, live.speedKmh!!, 0.001f)
            assertEquals(liveVoltage, live.voltageV)
            assertEquals("0x07 has not been seen yet", null, live.pwmPercent)

            // Packet 0x07: PWM + motor temperature, no speed word and no voltage word.
            val extended = feed(
                fixture.connection.telemetry.value,
                codec,
                state,
                begodeExtended(pwm = 30, motorCelsius = 55),
            )
            assertEquals(
                "0x07 keeps the freshness stamp of the last 0x00 speed frame",
                liveSnapshot.timestampMillis,
                extended.timestampMillis,
            )
            fixture.telemetry(extended)

            val refreshed = await("the recorded 30 % PWM sample") {
                fixture.trips.samples.firstOrNull { it.pwmPercent == 30f }
            }
            assertEquals("the PWM from the speed-less packet is recorded", 30f, refreshed.pwmPercent!!, 0.001f)
            assertEquals("the retained speed is still attached", 36f, refreshed.speedKmh!!, 0.001f)
            assertEquals("voltage from the last 0x00 frame survives", liveVoltage, refreshed.voltageV)
        } finally {
            withContext(NonCancellable) { job.cancelAndJoin() }
        }
    }

    // ---- fixtures ------------------------------------------------------

    /**
     * Polls the recorder's persisted samples until [probe] matches. The loop is the real
     * one: `RecordingSession` samples on a 1 s wall clock and pauses after
     * `TELEMETRY_MAX_AGE_MILLIS`, so the caller must observe within that window.
     */
    private suspend fun <T : Any> await(what: String, timeoutMillis: Long = 5_000L, probe: () -> T?): T {
        var found: T? = null
        withTimeout(timeoutMillis) {
            while (found == null) {
                found = probe()
                if (found == null) delay(20L)
            }
        }
        return found ?: error("timed out waiting for $what")
    }

    /** Decodes one frame and merges it exactly like `WheelConnectionImpl` does. */
    private fun feed(
        base: WheelTelemetry,
        codec: WheelCodec,
        state: WheelCodec.State,
        frame: ByteArray,
    ): WheelTelemetry {
        val updates = decode(codec, state, frame)
        assertTrue("fixture: the codec must publish telemetry for this frame", updates.isNotEmpty())
        return updates.fold(base) { acc, update ->
            WheelTelemetryMerge.merge(
                base = acc,
                delta = update.snapshot,
                invalidated = update.invalidated,
                fallbackTimestampMillis = System.currentTimeMillis(),
            )
        }
    }

    private fun decode(
        codec: WheelCodec,
        state: WheelCodec.State,
        frame: ByteArray,
    ): List<DecodeEvent.TelemetryUpdate> =
        codec.decodeSafely(state, frame).filterIsInstance<DecodeEvent.TelemetryUpdate>()

    // Family I2 frames go through the production wire builder, so the fixture cannot drift
    // from the §2.7.3 escape / §6.4.2 checksum contract.
    private fun realtime(data: ByteArray): ByteArray =
        InmotionI2CommandBuilder.build(FLAGS_DEFAULT, InmotionI2CommandBuilder.CMD_REALTIME, data)

    private fun carType(name: String): ByteArray = InmotionI2CommandBuilder.build(
        FLAGS_INIT,
        InmotionI2CommandBuilder.CMD_MAIN_INFO,
        byteArrayOf(InmotionI2CommandBuilder.MAIN_INFO_CAR_TYPE.toByte()) + name.toByteArray(Charsets.US_ASCII),
    )

    private fun firmware(major: Int, minor: Int, patch: Int): ByteArray = InmotionI2CommandBuilder.build(
        FLAGS_INIT,
        InmotionI2CommandBuilder.CMD_MAIN_INFO,
        ByteArray(25).also { raw ->
            raw[0] = InmotionI2CommandBuilder.MAIN_INFO_VERSION.toByte()
            raw[11] = patch.toByte()
            raw[12] = 0
            raw[13] = minor.toByte()
            raw[14] = major.toByte()
        },
    )

    /** V11 early layout (>= 16 bytes): voltage, current and a speed word at offset 4. */
    private fun fullV11EarlyRecord(speedHundredths: Int): ByteArray = ByteArray(56).also { data ->
        data[0] = 0xD0.toByte(); data[1] = 0x20 // 84.00 V
        data[2] = 0xF4.toByte(); data[3] = 0x01 // 5.00 A
        data[4] = (speedHundredths and 0xFF).toByte()
        data[5] = ((speedHundredths ushr 8) and 0xFF).toByte()
        data[12] = 0x64; data[13] = 0x00 // 1000 m
        data[16] = 85
        data[17] = 0xD3.toByte() // 35 C
    }

    /** Core-only record: 4 <= size < 16, so only voltage and current are decoded. */
    private fun coreOnlyRecord(voltageHundredths: Int, currentHundredths: Int): ByteArray =
        ByteArray(8).also { data ->
            data[0] = (voltageHundredths and 0xFF).toByte()
            data[1] = ((voltageHundredths ushr 8) and 0xFF).toByte()
            data[2] = (currentHundredths and 0xFF).toByte()
            data[3] = ((currentHundredths ushr 8) and 0xFF).toByte()
        }

    /** Packet 0x07: PWM and motor temperature, no speed word. */
    private fun begodeExtended(pwm: Int, motorCelsius: Int): ByteArray = ByteArray(24).also { frame ->
        frame[0] = 0x55
        frame[1] = 0xAA.toByte()
        frame[6] = 0x00
        frame[7] = motorCelsius.toByte()
        frame[8] = (pwm ushr 8).toByte()
        frame[9] = pwm.toByte()
        frame[18] = 0x07
        for (i in 20..23) frame[i] = 0x5A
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

        fun telemetry(value: WheelTelemetry) {
            connection.telemetry.value = value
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

        /** `PROTOCOL_SPEC.md` §2.7.2 FLAGS values; the builder takes them raw. */
        const val FLAGS_INIT = 0x11
        const val FLAGS_DEFAULT = 0x14

        /** Documented 0x00 live frame with a 36 km/h speed word. */
        val BEGODE_LIVE_VECTOR = byteArrayOf(
            0x55, 0xAA.toByte(), 0x19, 0xF0.toByte(), 0x03, 0xE8.toByte(), 0x00, 0x00,
            0x00, 0x00, 0x01, 0x2C, 0xFD.toByte(), 0xCA.toByte(), 0x00, 0x01,
            0xFF.toByte(), 0xF8.toByte(), 0x00, 0x18, 0x5A, 0x5A, 0x5A, 0x5A,
        )
    }
}
