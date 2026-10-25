/*
 * Copyright (C) 2026 RideFlux project contributors.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.app.recording

import android.app.Application
import android.app.Service
import android.content.Intent
import com.rideflux.core.location.TripLocationSource
import com.rideflux.domain.command.CommandOutcome
import com.rideflux.domain.command.WheelCommand
import com.rideflux.domain.connection.ConnectionState
import com.rideflux.domain.connection.WheelConnection
import com.rideflux.domain.repository.WheelRepository
import com.rideflux.domain.ride.ImportResult
import com.rideflux.domain.ride.Trip
import com.rideflux.domain.ride.TripEndReason
import com.rideflux.domain.ride.TripRepository
import com.rideflux.domain.ride.TripSample
import com.rideflux.domain.telemetry.WheelAlert
import com.rideflux.domain.telemetry.WheelTelemetry
import com.rideflux.domain.wheel.WheelCapabilities
import com.rideflux.domain.wheel.WheelFamily
import com.rideflux.domain.wheel.WheelIdentity
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The `switch` end of a trip is only reachable through this API: the device
 * switch flow itself belongs to a later ticket, but the reason and the ordering
 * guarantee ("the trip row is finalized before the caller continues") have to
 * exist and be tested here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class RecordingSwitchEndTest {
    private lateinit var app: Application
    private lateinit var service: RecordingService
    private lateinit var wheels: WheelRepository
    private lateinit var trips: TripRepository
    private lateinit var locations: TripLocationSource
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val finishedTrips = AtomicReference<Trip?>(null)

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        finishedTrips.set(null)
        trips = object : TripRepository {
            override suspend fun createTrip(trip: Trip): Long = TRIP_ID

            override suspend fun finishTrip(trip: Trip) {
                finishedTrips.set(trip)
            }

            override fun observeTrips(wheelAddress: String?) = flowOf(emptyList<Trip>())
            override fun observeTrip(tripId: Long) = flowOf<Trip?>(null)
            override fun observeSamples(tripId: Long) = flowOf(emptyList<TripSample>())
            override suspend fun getAllTrips(): List<Trip> = emptyList()
            override suspend fun getAllSamples(): List<TripSample> = emptyList()
            override suspend fun getSamples(tripId: Long): List<TripSample> = emptyList()
            override suspend fun appendSample(sample: TripSample) = Unit
            override suspend fun deleteTrip(tripId: Long) = Unit
            override suspend fun clearAll() = Unit
            override suspend fun recoverIncompleteTrips() = Unit
            override suspend fun importTrips(
                tripsWithSamples: List<Pair<Trip, List<TripSample>>>,
                replaceAll: Boolean,
            ): ImportResult = ImportResult(0, 0, 0)
        }
        wheels = mockk()
        locations = mockk { every { hasPermission() } returns true }
        coEvery { wheels.connect(any(), any()) } returns FakeConnection()

        val created = RecordingService()
        // Hilt's generated base class injects on onCreate(); there is no Hilt
        // graph in this test, so mark it done and provide the dependencies.
        created.javaClass.superclass.getDeclaredField("injected")
            .apply { isAccessible = true }
            .setBoolean(created, true)
        created.wheelRepository = wheels
        created.tripRepository = trips
        created.locationSource = locations
        ServiceController.of(created, null).create()
        service = created
    }

    @After
    fun tearDown() {
        service.onDestroy()
        scope.cancel()
        unmockkAll()
    }

    @Test
    fun `ending for a switch records switch after the trip row is written`() {
        awaitTrue("the recorder to settle") { !RecordingService.state.value.isRecording }
        assertEquals(Service.START_NOT_STICKY, startRecording())
        awaitTrue("the recording to start") { RecordingService.state.value.isRecording }

        val returned = AtomicReference(false)
        scope.launch {
            returned.set(RecordingService.stopForSwitch(app, timeoutMillis = 10_000L))
        }

        // The service protocol is still an intent; deliver it the way Android
        // would, then let the API observe the trip being finalized.
        awaitTrue("the switch stop intent") {
            shadowOf(app).peekNextStartedService()?.action == ACTION_STOP
        }
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(stopIntent(), 0, 1))
        awaitTrue("stopForSwitch to return") { returned.get() }

        val finished = finishedTrips.get()
        assertTrue("the recording must wait for the trip row", finished != null)
        assertEquals(TripEndReason.SWITCH, finished!!.endReason)
        assertFalse(RecordingService.state.value.isRecording)
    }

    @Test
    fun `ending for a switch while nothing records changes nothing`() {
        awaitTrue("the recorder to settle") { !RecordingService.state.value.isRecording }

        val returned = runBlocking { RecordingService.stopForSwitch(app, timeoutMillis = 2_000L) }

        assertFalse(returned)
        assertNull(finishedTrips.get())
        assertNull(shadowOf(app).peekNextStartedService())
    }

    @Test
    fun `a switch that outlives the timeout is still labelled switch when it ends`() {
        awaitTrue("the recorder to settle") { !RecordingService.state.value.isRecording }
        startRecording()
        awaitTrue("the recording to start") { RecordingService.state.value.isRecording }

        // Nothing consumes the stop intent, so the request times out…
        val returned = runBlocking { RecordingService.stopForSwitch(app, timeoutMillis = 150L) }

        assertFalse(returned)
        assertTrue(RecordingService.state.value.isRecording)
        // …and the reason is still applied by the stop that finally lands.
        service.onStartCommand(stopIntent(), 0, 1)
        awaitTrue("the trip to be finalized") { finishedTrips.get() != null }
        assertEquals(TripEndReason.SWITCH, finishedTrips.get()!!.endReason)
    }

    @Test
    fun `a plain rider stop still records user`() {
        awaitTrue("the recorder to settle") { !RecordingService.state.value.isRecording }
        startRecording()
        awaitTrue("the recording to start") { RecordingService.state.value.isRecording }

        service.onStartCommand(stopIntent(), 0, 1)

        awaitTrue("the trip to be finalized") { finishedTrips.get() != null }
        assertEquals(TripEndReason.USER, finishedTrips.get()!!.endReason)
    }

    private fun startRecording(): Int = service.onStartCommand(
        Intent(app, RecordingService::class.java)
            .setAction(ACTION_START)
            .putExtra("address", ADDRESS)
            .putExtra("family", WheelFamily.K.name),
        0,
        1,
    )

    private fun stopIntent() =
        Intent(app, RecordingService::class.java).setAction(ACTION_STOP)

    private fun awaitTrue(what: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (condition()) return
            Thread.sleep(20)
        }
        fail("$what not observed within ${timeoutMs}ms")
    }

    /** Ready link with a live telemetry timestamp so the recorder keeps sampling. */
    private class FakeConnection : WheelConnection {
        override val state = MutableStateFlow<ConnectionState>(ConnectionState.Ready)
        override val telemetry = MutableStateFlow(
            WheelTelemetry(timestampMillis = System.currentTimeMillis(), speedKmh = 12f),
        )
        override val identity = MutableStateFlow<WheelIdentity?>(null)
        override val capabilities = MutableStateFlow<WheelCapabilities?>(null)
        override val alerts = MutableSharedFlow<WheelAlert>()
        override val speedKmh = MutableStateFlow<Float?>(12f)
        override val voltageV = MutableStateFlow<Float?>(null)
        override val batteryPercent = MutableStateFlow<Float?>(null)
        override val currentA = MutableStateFlow<Float?>(null)
        override val mosTemperatureC = MutableStateFlow<Float?>(null)
        override val totalDistanceMetres = MutableStateFlow<Long?>(null)
        override suspend fun dispatch(command: WheelCommand) = CommandOutcome.Success
        override suspend fun close() = Unit
    }

    private companion object {
        const val ADDRESS = "AA:BB:CC:DD:EE:92"
        const val TRIP_ID = 7L
        const val ACTION_START = "com.rideflux.app.recording.START"
        const val ACTION_STOP = "com.rideflux.app.recording.STOP"
    }
}
