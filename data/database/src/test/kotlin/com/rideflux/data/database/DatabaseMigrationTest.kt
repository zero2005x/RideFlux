/*
 * Copyright (C) 2026 RideFlux project contributors.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.data.database

import android.content.Context
import androidx.room.Room
import com.rideflux.domain.ride.Trip
import com.rideflux.domain.ride.TripEndReason
import com.rideflux.domain.ride.TripVehicleCategory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * Guards the first Room migration in this repo (version 1 → 2).
 *
 * The version-1 database is not hand-written: its `CREATE` statements and its
 * `room_master_table` identity hash are read from the committed
 * `schemas/…/1.json`, so this test also proves the exported schema still
 * describes the database real version-1 installs carry. The version-2 side is
 * opened through the production [RideFluxDatabase.create], which lets Room's own
 * post-migration validation compare the migrated table with the entities and
 * fail (`Migration didn't properly handle …`) if a column, affinity, nullability
 * or default is wrong.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DatabaseMigrationTest {

    private val context: Context = RuntimeEnvironment.getApplication()
    private var database: RideFluxDatabase? = null

    @After
    fun tearDown() {
        database?.close()
    }

    @Test
    fun `version 1 trips survive the migration with their values intact`() = runBlocking {
        createVersion1Database()

        database = RideFluxDatabase.create(context)
        val trips = withContext(Dispatchers.IO) { database!!.tripDao().getAllTrips() }

        assertEquals(2, trips.size)
        val first = trips.single { it.wheelAddress == "AA:BB:CC:DD:EE:01" }
        assertEquals("Veteran Patton", first.wheelModel)
        assertEquals(1_000L, first.startedAtMillis)
        assertEquals(2_000L, first.endedAtMillis)
        assertEquals(1_234.5, first.distanceMetres, 0.0001)
        assertEquals(600L, first.durationSeconds)
        assertEquals(42.5f, first.maxSpeedKmh!!, 0.0001f)
        assertEquals(38.25f, first.avgSpeedKmh!!, 0.0001f)
        assertEquals(91f, first.startBatteryPercent!!, 0.0001f)
        assertEquals(77f, first.endBatteryPercent!!, 0.0001f)
        assertEquals(66.5f, first.maxPwmPercent!!, 0.0001f)
        assertEquals(51.25f, first.maxMosTemperatureC!!, 0.0001f)
        // The legacy trip keeps its NULL end timestamp: only one row was open.
        val stillOpen = trips.single { it.wheelAddress == "AA:BB:CC:DD:EE:02" }
        assertNull(stillOpen.endedAtMillis)
        assertNull(stillOpen.wheelModel)
    }

    @Test
    fun `samples and their trip links survive the migration`() = runBlocking {
        createVersion1Database()

        database = RideFluxDatabase.create(context)
        val samples = withContext(Dispatchers.IO) { database!!.tripDao().getAllSamples() }

        assertEquals(3, samples.size)
        val tripIds = withContext(Dispatchers.IO) { database!!.tripDao().getAllTrips().map { it.id } }
        assertEquals(2, tripIds.size)
        // Both samples of the first trip still point at it, ordered by time.
        val firstTripSamples = samples.filter { it.speedKmh != null || it.voltageV != null }
        assertEquals(2, firstTripSamples.size)
        assertEquals(listOf(1_100L, 1_200L), firstTripSamples.map { it.timestampMillis }.sorted())
        assertTrue(samples.all { it.tripId in tripIds })
    }

    @Test
    fun `legacy rows are attributed to the only vehicle that could record them`() = runBlocking {
        createVersion1Database()

        database = RideFluxDatabase.create(context)
        val trips = withContext(Dispatchers.IO) { RoomTripRepository(database!!).getAllTrips() }

        assertEquals(
            "Version 1 could only start a wheel recording",
            setOf(TripVehicleCategory.WHEEL),
            trips.map { it.vehicleCategory }.toSet(),
        )
        // Version 1 never recorded a reason; the UI must show a placeholder
        // instead of an invented one.
        assertEquals(setOf<TripEndReason?>(null), trips.map { it.endReason }.toSet())
    }

    @Test
    fun `a trip recorded after the migration carries its own category and reason`() = runBlocking {
        createVersion1Database()

        database = RideFluxDatabase.create(context)
        val repository = RoomTripRepository(database!!)
        val newId = withContext(Dispatchers.IO) {
            repository.createTrip(
                Trip(
                    wheelAddress = "11:22:33:44:55:66",
                    vehicleCategory = TripVehicleCategory.SCOOTER,
                    startedAtMillis = 9_000L,
                ),
            )
        }
        withContext(Dispatchers.IO) {
            repository.finishTrip(
                Trip(
                    id = newId,
                    wheelAddress = "11:22:33:44:55:66",
                    vehicleCategory = TripVehicleCategory.SCOOTER,
                    startedAtMillis = 9_000L,
                    endedAtMillis = 9_600L,
                    endReason = TripEndReason.IDLE,
                ),
            )
        }

        val persisted = withContext(Dispatchers.IO) { repository.getAllTrips() }
            .single { it.id == newId }
        assertEquals(TripVehicleCategory.SCOOTER, persisted.vehicleCategory)
        assertEquals(TripEndReason.IDLE, persisted.endReason)
        // …and the migrated legacy rows are untouched by the new write.
        assertEquals(
            2,
            withContext(Dispatchers.IO) { repository.getAllTrips() }
                .count { it.vehicleCategory == TripVehicleCategory.WHEEL },
        )
    }

    @Test
    fun `the exported version 2 schema matches the entities and the migration`() {
        val schema = readSchema(2)

        assertEquals(2, schema.getJSONObject("database").optInt("version"))
        val trips = schema.getJSONObject("database").getJSONArray("entities")
            .let { entities ->
                (0 until entities.length())
                    .map { entities.getJSONObject(it) }
                    .single { it.getString("tableName") == "trips" }
            }
        val createSql = trips.getString("createSql")
        assertTrue(
            "vehicleCategory must be NOT NULL with the migration's default: $createSql",
            createSql.contains("`vehicleCategory` TEXT NOT NULL DEFAULT 'UNKNOWN'"),
        )
        assertTrue("endReason must be nullable: $createSql", createSql.contains("`endReason` TEXT"))

        val fields = trips.getJSONArray("fields").let { array ->
            (0 until array.length()).associate { array.getJSONObject(it).getString("columnName") to array.getJSONObject(it) }
        }
        val category = fields.getValue("vehicleCategory")
        assertEquals("TEXT", category.getString("affinity"))
        assertTrue(category.optBoolean("notNull", false))
        assertEquals("'UNKNOWN'", category.getString("defaultValue"))
        val endReason = fields.getValue("endReason")
        assertEquals("TEXT", endReason.getString("affinity"))
        assertFalse(endReason.optBoolean("notNull", false))

        // The pre-migration schema is still the committed one this test builds
        // its fixture from; deleting it would silently disable the fixture.
        assertEquals(1, readSchema(1).getJSONObject("database").optInt("version"))
    }

    /**
     * Materialise a version-1 `rideflux.db` in the app's database directory.
     *
     * `1.json` is the source of truth for the version-1 DDL and for the identity
     * hash Room writes into `room_master_table`; using it here means the fixture
     * cannot silently describe a database no install ever had.
     */
    private fun createVersion1Database() = runBlocking {
        val schema = readSchema(1).getJSONObject("database")
        val entities = schema.getJSONArray("entities")
        // Both the tables and their indices: Room's post-migration validation
        // compares the index list too, and 1.json keeps them out of createSql.
        val createStatements = (0 until entities.length()).flatMap { index ->
            val entity = entities.getJSONObject(index)
            val tableName = entity.getString("tableName")
            fun ddl(sql: String) = sql.replace("\${TABLE_NAME}", tableName)
            val indices = entity.optJSONArray("indices")
            val indexStatements = if (indices == null) {
                emptyList()
            } else {
                (0 until indices.length()).map { ddl(indices.getJSONObject(it).getString("createSql")) }
            }
            listOf(ddl(entity.getString("createSql"))) + indexStatements
        }
        val identityHash = schema.getString("identityHash")

        withContext(Dispatchers.IO) {
            val file = context.getDatabasePath(RideFluxDatabase.NAME)
            file.parentFile?.mkdirs()
            file.delete()
            val db = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null)
            try {
                createStatements.forEach(db::execSQL)
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS room_master_table " +
                        "(id INTEGER PRIMARY KEY, identity_hash TEXT)",
                )
                db.execSQL(
                    "INSERT OR REPLACE INTO room_master_table (id, identity_hash) VALUES(42, ?)",
                    arrayOf(identityHash),
                )
                db.execSQL(
                    """
                    INSERT INTO trips (id, wheelAddress, wheelModel, startedAtMillis, endedAtMillis,
                        distanceMetres, durationSeconds, maxSpeedKmh, avgSpeedKmh, startBatteryPercent,
                        endBatteryPercent, maxPwmPercent, maxMosTemperatureC)
                    VALUES (1, 'AA:BB:CC:DD:EE:01', 'Veteran Patton', 1000, 2000, 1234.5, 600,
                        42.5, 38.25, 91, 77, 66.5, 51.25)
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    INSERT INTO trips (id, wheelAddress, wheelModel, startedAtMillis, endedAtMillis,
                        distanceMetres, durationSeconds, maxSpeedKmh, avgSpeedKmh, startBatteryPercent,
                        endBatteryPercent, maxPwmPercent, maxMosTemperatureC)
                    VALUES (2, 'AA:BB:CC:DD:EE:02', NULL, 3000, NULL, 0.0, 0,
                        NULL, NULL, NULL, NULL, NULL, NULL)
                    """.trimIndent(),
                )
                db.execSQL(
                    "INSERT INTO trip_samples (tripId, timestampMillis, speedKmh, voltageV) " +
                        "VALUES (1, 1100, 12.5, 83.1), (1, 1200, 15.0, 82.9)",
                )
                db.execSQL(
                    "INSERT INTO trip_samples (tripId, timestampMillis, speedKmh, voltageV) " +
                        "VALUES (2, 3100, NULL, NULL)",
                )
                db.version = 1
            } finally {
                db.close()
            }
        }
    }

    private fun readSchema(version: Int): org.json.JSONObject {
        val file = locateSchemaFile(version)
        return org.json.JSONObject(file.readText())
    }

    /**
     * Gradle runs unit tests with the module directory as the working directory,
     * but that is a default rather than a guarantee, so probe upwards the same
     * way the localization tests locate `res/`.
     */
    private fun locateSchemaFile(version: Int): File {
        val relative = "schemas/${RideFluxDatabase::class.java.name}/$version.json"
        var dir: File? = File(".").absoluteFile.normalize()
        while (dir != null) {
            File(dir, relative).takeIf(File::isFile)?.let { return it }
            File(dir, "data/database/$relative").takeIf(File::isFile)?.let { return it }
            dir = dir.parentFile
        }
        error("Could not locate $relative from ${File(".").absolutePath}")
    }
}
