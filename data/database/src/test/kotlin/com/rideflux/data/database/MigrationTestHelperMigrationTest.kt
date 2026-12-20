/*
 * Copyright (C) 2026 RideFlux project contributors.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.data.database

import androidx.room.migration.AutoMigrationSpec
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Migration 1 → 2 exercised through Room's own [MigrationTestHelper] on the JVM.
 *
 * Unlike [DatabaseMigrationTest], this test does not execute any DDL itself:
 * `createDatabase(…, 1)` reads the committed
 * `schemas/com.rideflux.data.database.RideFluxDatabase/1.json` (the module puts
 * `schemas/` on the unit-test asset path) and materialises version 1 from the
 * exported `createSql`, indices and `room_master_table` identity hash.
 * `runMigrationsAndValidate(…, 2, …)` then runs [MIGRATION_1_2] and compares the
 * result with `2.json`, failing with `Migration didn't properly handle …` if a
 * column, affinity, nullability, default or index is wrong.
 *
 * The point of the test is the gap between the two: version-1 rows must survive
 * with their values, the new `vehicleCategory` column must adopt the migration's
 * `WHEEL` attribution for legacy rows, `endReason` must stay NULL for them, and
 * a row written after the migration must fall back to the column default
 * `UNKNOWN`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MigrationTestHelperMigrationTest {

    /**
     * Robolectric installs a real [android.app.Instrumentation] (initialised
     * with the test application context and registered in
     * `InstrumentationRegistry`), which is exactly what `MigrationTestHelper`
     * needs to read its assets and to resolve `getDatabasePath(name)`.
     */
    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        RideFluxDatabase::class.java,
        emptyList<AutoMigrationSpec>(),
        windowsSafeOpenHelperFactory(),
    )

    @Test
    fun `the committed version 1 schema migrates to version 2 and keeps its rows`() {
        helper.createDatabase(TEST_DATABASE, 1).use { version1 ->
            assertEquals("1.json must create a version-1 database", 1, version1.version)

            val version1Columns = columnNames(version1, "trips")
            assertTrue("trips must be the version-1 table", "wheelAddress" in version1Columns)
            assertFalse("version 1 has no vehicleCategory", "vehicleCategory" in version1Columns)
            assertFalse("version 1 has no endReason", "endReason" in version1Columns)

            // Only rows are inserted here; every table and index came from 1.json.
            version1.execSQL(
                """
                INSERT INTO trips (id, wheelAddress, wheelModel, startedAtMillis, endedAtMillis,
                    distanceMetres, durationSeconds, maxSpeedKmh, avgSpeedKmh, startBatteryPercent,
                    endBatteryPercent, maxPwmPercent, maxMosTemperatureC)
                VALUES (1, 'AA:BB:CC:DD:EE:01', 'Veteran Patton', 1000, 2000, 1234.5, 600,
                    42.5, 38.25, 91, 77, 66.5, 51.25)
                """.trimIndent(),
            )
            version1.execSQL(
                """
                INSERT INTO trips (id, wheelAddress, wheelModel, startedAtMillis, endedAtMillis,
                    distanceMetres, durationSeconds, maxSpeedKmh, avgSpeedKmh, startBatteryPercent,
                    endBatteryPercent, maxPwmPercent, maxMosTemperatureC)
                VALUES (2, 'AA:BB:CC:DD:EE:02', NULL, 3000, NULL, 0.0, 0,
                    NULL, NULL, NULL, NULL, NULL, NULL)
                """.trimIndent(),
            )
            version1.execSQL(
                "INSERT INTO trip_samples (tripId, timestampMillis, speedKmh, voltageV) " +
                    "VALUES (1, 1100, 12.5, 83.1), (1, 1200, 15.0, 82.9), (2, 3100, NULL, NULL)",
            )
        }

        // Runs MIGRATION_1_2 and validates the result against 2.json.
        helper.runMigrationsAndValidate(TEST_DATABASE, 2, true, MIGRATION_1_2).use { migrated ->
            assertEquals("2.json must describe the migrated database", 2, migrated.version)
            assertTrue("vehicleCategory must be added", "vehicleCategory" in columnNames(migrated, "trips"))
            assertTrue("endReason must be added", "endReason" in columnNames(migrated, "trips"))

            migrated.query(
                "SELECT wheelAddress, wheelModel, startedAtMillis, endedAtMillis, distanceMetres, " +
                    "durationSeconds, maxSpeedKmh, avgSpeedKmh, startBatteryPercent, " +
                    "endBatteryPercent, maxPwmPercent, maxMosTemperatureC, vehicleCategory, endReason " +
                    "FROM trips WHERE id = 1",
            ).use { first ->
                assertTrue("the migrated database must still hold trip 1", first.moveToFirst())
                assertEquals("AA:BB:CC:DD:EE:01", first.getString(0))
                assertEquals("Veteran Patton", first.getString(1))
                assertEquals(1_000L, first.getLong(2))
                assertEquals(2_000L, first.getLong(3))
                assertEquals(1_234.5, first.getDouble(4), 0.0001)
                assertEquals(600L, first.getLong(5))
                assertEquals(42.5, first.getDouble(6), 0.0001)
                assertEquals(38.25, first.getDouble(7), 0.0001)
                assertEquals(91.0, first.getDouble(8), 0.0001)
                assertEquals(77.0, first.getDouble(9), 0.0001)
                assertEquals(66.5, first.getDouble(10), 0.0001)
                assertEquals(51.25, first.getDouble(11), 0.0001)
                // The migration attributes existing rows to the only vehicle
                // version 1 could record: a wheel.
                assertEquals("WHEEL", first.getString(12))
                // Version 1 never recorded a reason, and the migration must not
                // invent one.
                assertTrue("endReason must stay NULL for legacy rows", first.isNull(13))
            }

            migrated.query(
                "SELECT wheelAddress, wheelModel, endedAtMillis, vehicleCategory, endReason " +
                    "FROM trips WHERE id = 2",
            ).use { second ->
                assertTrue("the migrated database must still hold trip 2", second.moveToFirst())
                assertEquals("AA:BB:CC:DD:EE:02", second.getString(0))
                assertTrue("wheelModel must stay NULL", second.isNull(1))
                assertTrue("an open trip must stay open", second.isNull(2))
                assertEquals("WHEEL", second.getString(3))
                assertTrue(second.isNull(4))
            }

            migrated.query("SELECT COUNT(*) FROM trips").use { count ->
                assertTrue(count.moveToFirst())
                assertEquals("no row may be lost or duplicated", 2, count.getInt(0))
            }
            migrated.query("SELECT COUNT(*) FROM trip_samples").use { count ->
                assertTrue(count.moveToFirst())
                assertEquals("samples are untouched by the migration", 3, count.getInt(0))
            }
            migrated.query(
                "SELECT COUNT(*) FROM trip_samples WHERE tripId IN (1, 2)",
            ).use { linked ->
                assertTrue(linked.moveToFirst())
                assertEquals("every sample keeps its trip link", 3, linked.getInt(0))
            }

            // The new column's declared default is behaviour, not just DDL: a
            // post-migration insert that omits it must store 'UNKNOWN'.
            migrated.execSQL(
                "INSERT INTO trips (wheelAddress, startedAtMillis, distanceMetres, durationSeconds) " +
                    "VALUES ('11:22:33:44:55:66', 9000, 0.0, 0)",
            )
            migrated.query(
                "SELECT vehicleCategory, endReason FROM trips " +
                    "WHERE wheelAddress = '11:22:33:44:55:66'",
            ).use { inserted ->
                assertTrue(inserted.moveToFirst())
                assertEquals("UNKNOWN", inserted.getString(0))
                assertTrue("endReason has no default", inserted.isNull(1))
            }
        }
    }

    private fun columnNames(database: SupportSQLiteDatabase, table: String): Set<String> =
        database.query("PRAGMA table_info(`$table`)").use { cursor ->
            val nameIndex = cursor.getColumnIndexOrThrow("name")
            buildSet {
                while (cursor.moveToNext()) add(cursor.getString(nameIndex))
            }
        }

    /**
     * AndroidX's `SupportSQLiteDriver.open(fileName)` compares `openHelper.databaseName`
     * with `fileName` either by full equality or via `substringAfterLast('/')`.
     * On Windows Robolectric, `Context.getDatabasePath(name).path` uses `\` separators,
     * so the `'/'` basename fallback fails unless `databaseName` resolves to the same
     * canonical `getDatabasePath` string while the underlying framework helper still
     * receives the bare file name.
     */
    private fun windowsSafeOpenHelperFactory(): SupportSQLiteOpenHelper.Factory =
        SupportSQLiteOpenHelper.Factory { configuration ->
            val delegate = FrameworkSQLiteOpenHelperFactory().create(configuration)
            object : SupportSQLiteOpenHelper by delegate {
                override val databaseName: String?
                    get() = delegate.databaseName?.let { name ->
                        configuration.context.getDatabasePath(name).path
                    }
            }
        }

    private companion object {
        /** Test-only file name; the helper deletes it before creating version 1. */
        const val TEST_DATABASE = "migration-test.db"
    }
}
