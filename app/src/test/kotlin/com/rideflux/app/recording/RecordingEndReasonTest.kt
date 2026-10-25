/*
 * Copyright (C) 2026 RideFlux project contributors.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.app.recording

import com.rideflux.core.location.TripLocation
import com.rideflux.core.location.TripLocationSource
import com.rideflux.domain.command.CommandOutcome
import com.rideflux.domain.command.WheelCommand
import com.rideflux.domain.connection.ConnectionState
import com.rideflux.domain.connection.WheelConnection
import com.rideflux.domain.device.PlevCategory
import com.rideflux.domain.repository.DiscoveredWheel
import com.rideflux.domain.repository.WheelRepository
import com.rideflux.domain.ride.ImportResult
import com.rideflux.domain.ride.Trip
import com.rideflux.domain.ride.TripEndReason
import com.rideflux.domain.ride.TripRepository
import com.rideflux.domain.ride.TripSample
import com.rideflux.domain.ride.TripVehicleCategory
import com.rideflux.domain.telemetry.WheelAlert
import com.rideflux.domain.telemetry.WheelTelemetry
import com.rideflux.domain.wheel.WheelCapabilities
import com.rideflux.domain.wheel.WheelFamily
import com.rideflux.domain.wheel.WheelIdentity
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Every way a recording can end, checked through the public recording
 * behaviour: which [TripEndReason] the finished trip carries, and which
 * [TripVehicleCategory] it was created with.
 *
 * The reason is mapped once, in `RecordingSession`, from the recorder's internal
 * stop states, so these cases are the contract that mapping has to satisfy.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RecordingEndReasonTest {

    @Test
    fun `the rider stopping the recording records user`() = runTest {
        val fixture = Fixture()
        val job = launch { fixture.session { 1_000L }.record("wheel", WheelFamily.G) }
        runCurrent()
        assertTrue(fixture.state.value.isRecording)

        job.cancelAndJoin()

        assertEquals(TripEndReason.USER, fixture.trips.finished?.endReason)
    }

    @Test
    fun `a switch request records switch instead of user`() = runTest {
        val fixture = Fixture()
        var requested: TripEndReason? = null
        val job = launch {
            fixture.session(requestedEndReason = { requested }) { 1_000L }
                .record("wheel", WheelFamily.G)
        }
        runCurrent()

        requested = TripEndReason.SWITCH
        job.cancelAndJoin()

        assertEquals(TripEndReason.SWITCH, fixture.trips.finished?.endReason)
    }

    @Test
    fun `a link that fails records disconnect`() = runTest {
        val fixture = Fixture()
        fixture.connection.state.value = ConnectionState.Failed(ConnectionState.Failed.Reason.BLE_LINK_LOST)

        fixture.session { 1_000L }.record("wheel", WheelFamily.G)

        assertEquals(TripEndReason.DISCONNECT, fixture.trips.finished?.endReason)
    }

    @Test
    fun `telemetry that stops arriving on a live link records stale`() = runTest {
        val fixture = Fixture()

        fixture.session { 1_000L + testScheduler.currentTime }.record("wheel", WheelFamily.G)

        assertEquals("ending_silence_timeout", fixture.events.last())
        assertEquals(TripEndReason.STALE, fixture.trips.finished?.endReason)
    }

    @Test
    fun `a link that never becomes ready records disconnect`() = runTest {
        val fixture = Fixture()
        fixture.connection.state.value = ConnectionState.Disconnected

        fixture.session { 1_000L + testScheduler.currentTime }.record("wheel", WheelFamily.G)

        assertEquals(TripEndReason.DISCONNECT, fixture.trips.finished?.endReason)
    }

    @Test
    fun `a vehicle that stays stationary records idle`() = runTest {
        val fixture = Fixture()
        fixture.connection.telemetry.value = WheelTelemetry(timestampMillis = 1_000L, speedKmh = 0f)
        backgroundScope.launch {
            while (true) {
                fixture.connection.telemetry.value = WheelTelemetry(
                    timestampMillis = 1_000L + testScheduler.currentTime, speedKmh = 0f,
                )
                delay(1_000L)
            }
        }

        fixture.session { 1_000L + testScheduler.currentTime }.record("wheel", WheelFamily.G)

        assertEquals("ending_idle_timeout", fixture.events.last())
        assertEquals(TripEndReason.IDLE, fixture.trips.finished?.endReason)
    }

    @Test
    fun `an unexpected internal failure records no reason at all`() = runTest {
        val fixture = Fixture()
        fixture.trips.appendError = IOException("sample write failed")

        fixture.session { 1_000L }.record("wheel", WheelFamily.G)

        assertEquals("ending_session_error", fixture.events.last())
        // A database failure is not one of the six rider-facing reasons; the
        // history shows a placeholder instead of a reason that would be a lie.
        assertNull(fixture.trips.finished?.endReason)
        assertEquals(TripVehicleCategory.WHEEL, fixture.trips.finished?.vehicleCategory)
    }

    @Test
    fun `a BMS never starts a trip`() = runTest {
        val fixture = Fixture()

        fixture.session { 1_000L }.record("bms", WheelFamily.G, PlevCategory.BMS)

        assertEquals(0, fixture.connects)
        assertNull(fixture.trips.created)
        assertEquals(0, fixture.trips.createCount)
        assertFalse(fixture.state.value.isRecording)
        assertEquals(listOf("blocked_bms"), fixture.events)
    }

    @Test
    fun `a scooter trip is stamped with the scooter category`() = runTest {
        val fixture = Fixture()
        val job = launch {
            fixture.session { 1_000L }.record("scooter", WheelFamily.G, PlevCategory.SCOOTER)
        }
        runCurrent()

        assertEquals(TripVehicleCategory.SCOOTER, fixture.trips.created?.vehicleCategory)

        job.cancelAndJoin()
        assertEquals(TripVehicleCategory.SCOOTER, fixture.trips.finished?.vehicleCategory)
    }

    @Test
    fun `a wheel trip is stamped with the wheel category by default`() = runTest {
        val fixture = Fixture()
        val job = launch { fixture.session { 1_000L }.record("wheel", WheelFamily.G) }
        runCurrent()

        assertEquals(TripVehicleCategory.WHEEL, fixture.trips.created?.vehicleCategory)

        job.cancelAndJoin()
        assertEquals(TripVehicleCategory.WHEEL, fixture.trips.finished?.vehicleCategory)
    }

    @Test
    fun `a trip keeps the model that identifies after it started`() = runTest {
        val fixture = Fixture()
        val job = launch { fixture.session { 1_000L }.record("wheel", WheelFamily.G) }
        runCurrent()
        // The row exists before the handshake has resolved an identity.
        assertNull(fixture.trips.created?.wheelModel)

        fixture.connection.identity.value = WheelIdentity(
            address = "wheel",
            family = WheelFamily.G,
            modelName = "Veteran Patton",
        )
        job.cancelAndJoin()

        assertEquals("Veteran Patton", fixture.trips.finished?.wheelModel)
    }

    @Test
    fun `a dropout that recovers keeps the trip open and is not an end reason`() = runTest {
        val fixture = Fixture()
        val job = launch {
            fixture.session { 1_000L + testScheduler.currentTime }.record("wheel", WheelFamily.G)
        }
        runCurrent()
        // 5 s without telemetry is inside the #98 grace window: same trip, no split.
        advanceTimeBy(5_000L)
        runCurrent()
        assertTrue(fixture.state.value.isRecording)
        fixture.connection.telemetry.value =
            fixture.connection.telemetry.value.copy(timestampMillis = 6_000L)
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1, fixture.trips.createCount)

        // The trip ends for the reason the rider actually chose, not for having
        // recovered: #98's resumption is not an ending.
        job.cancelAndJoin()
        assertEquals(TripEndReason.USER, fixture.trips.finished?.endReason)
        assertTrue(fixture.events.contains("resumed"))
    }

    private class Fixture {
        val connection = FakeConnection()
        val trips = FakeTrips()
        val locations = FakeLocations()
        val state = MutableStateFlow(RecordingUiState())
        val errors = mutableListOf<Throwable>()
        val events = mutableListOf<String>()
        var connects = 0
        private val wheels = object : WheelRepository {
            override fun scan() = flowOf(emptyList<DiscoveredWheel>())
            override fun activeConnections() = flowOf(emptyMap<String, WheelConnection>())
            override suspend fun connect(address: String, expectedFamily: WheelFamily?): WheelConnection {
                connects++
                return connection
            }
        }

        fun session(
            requestedEndReason: () -> TripEndReason? = { null },
            clock: () -> Long,
        ) = RecordingSession(
            wheels, trips, locations, state, { errors.add(it) }, clock, elapsedClock = clock,
            onEvent = { events.add(it) },
            requestedEndReason = requestedEndReason,
        )
    }

    private class FakeLocations : TripLocationSource {
        var active = false
        override fun hasPermission() = true
        override fun locations() = flow<TripLocation> {
            active = true
            try {
                awaitCancellation()
            } finally {
                active = false
            }
        }
    }

    private class FakeTrips : TripRepository {
        var createCount = 0
        var created: Trip? = null
        var finished: Trip? = null
        var appendError: Exception? = null
        val samples = mutableListOf<TripSample>()

        override suspend fun createTrip(trip: Trip): Long {
            createCount++
            created = trip
            return 1L
        }

        override suspend fun appendSample(sample: TripSample) {
            appendError?.let { throw it }
            samples.add(sample)
        }

        override suspend fun finishTrip(trip: Trip) {
            finished = trip
        }

        override fun observeTrips(wheelAddress: String?) = flowOf(emptyList<Trip>())
        override fun observeTrip(tripId: Long) = flowOf<Trip?>(null)
        override fun observeSamples(tripId: Long) = flowOf(samples.toList())
        override suspend fun deleteTrip(tripId: Long) = Unit
        override suspend fun clearAll() = Unit
        override suspend fun recoverIncompleteTrips() = Unit
        override suspend fun getAllTrips(): List<Trip> = emptyList()
        override suspend fun getAllSamples(): List<TripSample> = samples.toList()
        override suspend fun getSamples(tripId: Long): List<TripSample> = samples.toList()
        override suspend fun importTrips(
            tripsWithSamples: List<Pair<Trip, List<TripSample>>>,
            replaceAll: Boolean,
        ) = ImportResult(tripsImported = 0, tripsSkipped = 0, samplesImported = 0)
    }

    private class FakeConnection : WheelConnection {
        var closeCount = 0
        override val state = MutableStateFlow<ConnectionState>(ConnectionState.Ready)
        override val telemetry = MutableStateFlow(WheelTelemetry(timestampMillis = 1_000L, speedKmh = 36f))
        override val identity = MutableStateFlow<WheelIdentity?>(null)
        override val capabilities = MutableStateFlow<WheelCapabilities?>(null)
        override val alerts = MutableSharedFlow<WheelAlert>()
        override val speedKmh = MutableStateFlow<Float?>(36f)
        override val voltageV = MutableStateFlow<Float?>(null)
        override val batteryPercent = MutableStateFlow<Float?>(null)
        override val currentA = MutableStateFlow<Float?>(null)
        override val mosTemperatureC = MutableStateFlow<Float?>(null)
        override val totalDistanceMetres = MutableStateFlow<Long?>(null)
        override suspend fun dispatch(command: WheelCommand) = CommandOutcome.Success
        override suspend fun close() {
            closeCount++
        }
    }
}
