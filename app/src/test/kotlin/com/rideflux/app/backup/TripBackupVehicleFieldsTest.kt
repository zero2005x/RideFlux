/*
 * Copyright (C) 2026 RideFlux project contributors.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.app.backup

import com.rideflux.domain.ride.ImportResult
import com.rideflux.domain.ride.Trip
import com.rideflux.domain.ride.TripEndReason
import com.rideflux.domain.ride.TripRepository
import com.rideflux.domain.ride.TripSample
import com.rideflux.domain.ride.TripVehicleCategory
import com.rideflux.domain.settings.AppSettings
import com.rideflux.domain.settings.SettingsRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * A backup is the only way a rider moves history between installs, so the two
 * fields added in schema version 2 have to survive the round trip — and an
 * older backup that has neither must not be upgraded into a wheel trip.
 *
 * The two fields are additive and optional: [TripBackupManager.CURRENT_SCHEMA_VERSION]
 * is unchanged, so a backup written by this build still imports in an older one
 * (which ignores the keys) and an older backup imports here with `UNKNOWN`/null.
 */
class TripBackupVehicleFieldsTest {

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `export writes the vehicle category and the end reason`() = runBlocking {
        val repository = InMemoryTripRepository()
        repository.createTrip(
            Trip(
                wheelAddress = "AA:BB:CC:DD:EE:01",
                wheelModel = "Ninebot Max G2",
                startedAtMillis = 1_000L,
                endedAtMillis = 2_000L,
                vehicleCategory = TripVehicleCategory.SCOOTER,
                endReason = TripEndReason.IDLE,
            ),
        )

        val json = exportJson(repository)

        assertTrue("missing category: $json", json.contains("\"vehicleCategory\": \"SCOOTER\""))
        assertTrue("missing end reason: $json", json.contains("\"endReason\": \"IDLE\""))
        assertTrue(
            "an additive field must not change the backup format version: $json",
            json.contains("\"version\": ${TripBackupManager.CURRENT_SCHEMA_VERSION}"),
        )
    }

    @Test
    fun `a trip with no category still exports a value the importer can read`() = runBlocking {
        val repository = InMemoryTripRepository()
        repository.createTrip(Trip(wheelAddress = "AA:BB:CC:DD:EE:02", startedAtMillis = 1_000L))

        val json = exportJson(repository)

        assertTrue("missing category: $json", json.contains("\"vehicleCategory\": \"UNKNOWN\""))
        assertTrue("an unrecorded reason must not be written: $json", !json.contains("endReason"))
    }

    @Test
    fun `import restores the category and reason when they are present`() = runBlocking {
        val restored = InMemoryTripRepository()

        TripBackupManager(restored, stubSettings()).importData(
            ByteArrayInputStream(
                zip(
                    """
                    {"version": 1, "trips": [
                      {"wheelAddress": "AA:BB:CC:DD:EE:03", "startedAtMillis": 10,
                       "vehicleCategory": "SCOOTER", "endReason": "SWITCH", "samples": []}
                    ]}
                    """.trimIndent(),
                ),
            ),
            replaceAll = false,
        )

        val trip = restored.trips.single()
        assertEquals(TripVehicleCategory.SCOOTER, trip.vehicleCategory)
        assertEquals(TripEndReason.SWITCH, trip.endReason)
    }

    @Test
    fun `a backup without the fields keeps its trips unknown rather than guessing a wheel`() = runBlocking {
        val restored = InMemoryTripRepository()

        TripBackupManager(restored, stubSettings()).importData(
            ByteArrayInputStream(
                zip(
                    """
                    {"version": 1, "trips": [
                      {"wheelAddress": "AA:BB:CC:DD:EE:04", "wheelModel": "Patton",
                       "startedAtMillis": 20, "endedAtMillis": 30, "samples": []}
                    ]}
                    """.trimIndent(),
                ),
            ),
            replaceAll = false,
        )

        val trip = restored.trips.single()
        assertEquals("Patton", trip.wheelModel)
        assertEquals(TripVehicleCategory.UNKNOWN, trip.vehicleCategory)
        assertNull(trip.endReason)
    }

    @Test
    fun `an unrecognised stored category or reason is not promoted`() = runBlocking {
        val restored = InMemoryTripRepository()

        TripBackupManager(restored, stubSettings()).importData(
            ByteArrayInputStream(
                zip(
                    """
                    {"version": 1, "trips": [
                      {"wheelAddress": "AA:BB:CC:DD:EE:05", "startedAtMillis": 40,
                       "vehicleCategory": "GOKART", "endReason": "TELEPORT", "samples": []}
                    ]}
                    """.trimIndent(),
                ),
            ),
            replaceAll = false,
        )

        val trip = restored.trips.single()
        assertEquals(TripVehicleCategory.UNKNOWN, trip.vehicleCategory)
        assertNull(trip.endReason)
    }

    private suspend fun exportJson(repository: TripRepository): String {
        val out = ByteArrayOutputStream()
        TripBackupManager(repository, stubSettings()).exportData(out)
        ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name.endsWith(".json")) {
                    return zip.readBytes().toString(StandardCharsets.UTF_8)
                }
            }
        }
        error("no JSON written to the backup")
    }

    private fun stubSettings(): SettingsRepository = mockk {
        every { settings } returns MutableStateFlow(AppSettings())
        coEvery { current() } returns AppSettings()
        coEvery { updateSettings(any()) } returns Unit
    }

    private fun zip(json: String): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zipOut ->
            zipOut.putNextEntry(ZipEntry(TripBackupManager.BACKUP_FILE_NAME))
            zipOut.write(json.toByteArray(StandardCharsets.UTF_8))
            zipOut.closeEntry()
            zipOut.finish()
        }
        return out.toByteArray()
    }

    private class InMemoryTripRepository : TripRepository {
        val trips = mutableListOf<Trip>()
        private val samples = mutableMapOf<Long, MutableList<TripSample>>()
        private var nextId = 1L

        override fun observeTrips(wheelAddress: String?): Flow<List<Trip>> = flowOf(trips.toList())
        override fun observeTrip(tripId: Long): Flow<Trip?> = flowOf(trips.firstOrNull { it.id == tripId })
        override fun observeSamples(tripId: Long): Flow<List<TripSample>> =
            flowOf(samples[tripId]?.toList() ?: emptyList())

        override suspend fun getAllTrips(): List<Trip> = trips.toList()
        override suspend fun getAllSamples(): List<TripSample> = samples.values.flatten()
        override suspend fun getSamples(tripId: Long): List<TripSample> =
            samples[tripId]?.toList() ?: emptyList()

        override suspend fun createTrip(trip: Trip): Long {
            val id = nextId++
            trips.add(trip.copy(id = id))
            samples[id] = mutableListOf()
            return id
        }

        override suspend fun appendSample(sample: TripSample) {
            samples.getOrPut(sample.tripId) { mutableListOf() }.add(sample)
        }

        override suspend fun finishTrip(trip: Trip) {
            val index = trips.indexOfFirst { it.id == trip.id }
            if (index >= 0) trips[index] = trip
        }

        override suspend fun deleteTrip(tripId: Long) {
            trips.removeAll { it.id == tripId }
            samples.remove(tripId)
        }

        override suspend fun clearAll() {
            trips.clear()
            samples.clear()
        }

        override suspend fun recoverIncompleteTrips() = Unit

        override suspend fun importTrips(
            tripsWithSamples: List<Pair<Trip, List<TripSample>>>,
            replaceAll: Boolean,
        ): ImportResult {
            if (replaceAll) clearAll()
            var importedTrips = 0
            var importedSamples = 0
            for ((trip, tripSamples) in tripsWithSamples) {
                val id = createTrip(trip)
                tripSamples.forEach { appendSample(it.copy(tripId = id)) }
                importedTrips++
                importedSamples += tripSamples.size
            }
            return ImportResult(importedTrips, 0, importedSamples)
        }
    }
}
