/*
 * Copyright (C) 2026 RideFlux project contributors.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.data.database

import androidx.room.Room
import com.rideflux.domain.ride.Trip
import com.rideflux.domain.ride.TripEndReason
import com.rideflux.domain.ride.TripSample
import com.rideflux.domain.ride.TripVehicleCategory
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Public behaviour of the two columns added in Room version 2: what a trip
 * stores, what reads back, and which of the existing end paths writes which
 * reason.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TripVehicleAndEndReasonTest {
    private lateinit var database: RideFluxDatabase
    private lateinit var repository: RoomTripRepository
    private lateinit var dao: TripDao

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(), RideFluxDatabase::class.java,
        ).build()
        repository = RoomTripRepository(database)
        dao = database.tripDao()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun `a stored trip round-trips its vehicle category and end reason`() = runBlocking {
        val id = repository.createTrip(
            Trip(
                wheelAddress = "AA:BB:CC:DD:EE:FF",
                wheelModel = "Ninebot Max",
                startedAtMillis = 100L,
                vehicleCategory = TripVehicleCategory.SCOOTER,
            ),
        )
        // A running trip has no end reason yet.
        assertNull(repository.observeTrip(id).first()!!.endReason)

        repository.finishTrip(
            repository.observeTrip(id).first()!!.copy(
                endedAtMillis = 200L,
                endReason = TripEndReason.SWITCH,
            ),
        )

        val persisted = repository.observeTrip(id).first()!!
        assertEquals(TripVehicleCategory.SCOOTER, persisted.vehicleCategory)
        assertEquals(TripEndReason.SWITCH, persisted.endReason)
        assertEquals("Ninebot Max", persisted.wheelModel)
        assertEquals("AA:BB:CC:DD:EE:FF", persisted.wheelAddress)
    }

    @Test
    fun `a trip that never states its category is stored as unknown`() = runBlocking {
        val id = repository.createTrip(Trip(wheelAddress = "AA:BB:CC:DD:EE:10", startedAtMillis = 1L))

        val row = dao.observeTrip(id).first()!!
        assertEquals("UNKNOWN", row.vehicleCategory)
        assertNull(row.endReason)
        assertEquals(TripVehicleCategory.UNKNOWN, repository.observeTrip(id).first()!!.vehicleCategory)
    }

    @Test
    fun `an unrecognised persisted category reads back as unknown instead of failing`() = runBlocking {
        val id = dao.insertTrip(
            TripEntity(
                id = 0L,
                wheelAddress = "AA:BB:CC:DD:EE:11",
                wheelModel = null,
                startedAtMillis = 5L,
                endedAtMillis = 6L,
                distanceMetres = 0.0,
                durationSeconds = 0L,
                maxSpeedKmh = null,
                avgSpeedKmh = null,
                startBatteryPercent = null,
                endBatteryPercent = null,
                maxPwmPercent = null,
                maxMosTemperatureC = null,
                vehicleCategory = "GOKART",
                endReason = "TELEPORT",
            ),
        )

        val trip = repository.observeTrip(id).first()!!
        assertEquals(TripVehicleCategory.UNKNOWN, trip.vehicleCategory)
        assertNull(trip.endReason)
    }

    @Test
    fun `startup recovery records recovered as the reason it ended the trip`() = runBlocking {
        val open = dao.insertTrip(tripEntity(startedAtMillis = 1_000L))
        val alreadyFinished = dao.insertTrip(
            tripEntity(startedAtMillis = 2_000L, endedAtMillis = 2_500L, endReason = "USER"),
        )
        dao.insertSamples(
            listOf(
                TripSampleEntity(open, 1_500L, 10f, 80f, null, null, null, null, null, null, null),
            ),
        )

        repository.recoverIncompleteTrips()

        val recoveredTrip = repository.observeTrip(open).first()!!
        assertEquals(1_500L, recoveredTrip.endedAtMillis)
        assertEquals(TripEndReason.RECOVERED, recoveredTrip.endReason)
        // A trip the recorder already closed keeps the rider-facing reason.
        val untouched = repository.observeTrip(alreadyFinished).first()!!
        assertEquals(TripEndReason.USER, untouched.endReason)
        assertEquals(2_500L, untouched.endedAtMillis)
    }

    @Test
    fun `importing a backup keeps the vehicle category and end reason it carries`() = runBlocking {
        val result = repository.importTrips(
            listOf(
                Trip(
                    wheelAddress = "AA:BB:CC:DD:EE:20",
                    wheelModel = "Patton",
                    startedAtMillis = 10L,
                    endedAtMillis = 20L,
                    vehicleCategory = TripVehicleCategory.WHEEL,
                    endReason = TripEndReason.STALE,
                ) to emptyList<TripSample>(),
                Trip(
                    wheelAddress = "AA:BB:CC:DD:EE:21",
                    startedAtMillis = 30L,
                ) to emptyList<TripSample>(),
            ),
            replaceAll = false,
        )

        assertEquals(2, result.tripsImported)
        val trips = repository.getAllTrips().associateBy { it.wheelAddress }
        assertEquals(TripVehicleCategory.WHEEL, trips.getValue("AA:BB:CC:DD:EE:20").vehicleCategory)
        assertEquals(TripEndReason.STALE, trips.getValue("AA:BB:CC:DD:EE:20").endReason)
        // A trip with no category in the backup is not promoted to a wheel.
        assertEquals(TripVehicleCategory.UNKNOWN, trips.getValue("AA:BB:CC:DD:EE:21").vehicleCategory)
        assertNull(trips.getValue("AA:BB:CC:DD:EE:21").endReason)
    }

    private fun tripEntity(
        startedAtMillis: Long,
        endedAtMillis: Long? = null,
        endReason: String? = null,
    ) = TripEntity(
        id = 0L,
        wheelAddress = "AA:BB:CC:DD:EE:30",
        wheelModel = null,
        startedAtMillis = startedAtMillis,
        endedAtMillis = endedAtMillis,
        distanceMetres = 0.0,
        durationSeconds = 0L,
        maxSpeedKmh = null,
        avgSpeedKmh = null,
        startBatteryPercent = null,
        endBatteryPercent = null,
        maxPwmPercent = null,
        maxMosTemperatureC = null,
        vehicleCategory = "WHEEL",
        endReason = endReason,
    )
}
