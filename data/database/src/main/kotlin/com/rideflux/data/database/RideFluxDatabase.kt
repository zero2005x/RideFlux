/*
 * Copyright (C) 2026 RideFlux project contributors.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.data.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [TripEntity::class, TripSampleEntity::class],
    version = 2,
    exportSchema = true,
)
abstract class RideFluxDatabase : RoomDatabase() {
    abstract fun tripDao(): TripDao

    companion object {
        const val NAME = "rideflux.db"

        fun create(context: Context): RideFluxDatabase =
            Room.databaseBuilder(context.applicationContext, RideFluxDatabase::class.java, NAME)
                .addMigrations(MIGRATION_1_2)
                .build()
    }
}

/**
 * Room version 1 → 2: a trip now records the vehicle category and why it ended.
 *
 * ### Legacy category = `WHEEL`, and why that is evidence rather than a guess
 *
 * Version 1 could only create a `trips` row through `RecordingSession.record()`,
 * and the single production caller of `RecordingService.start()` was
 * `DashboardViewModel`'s ride auto-start, which sits *after*
 * `if (conn is PlevConnectionHandle.Scooter) { … return@launch }`. A scooter
 * handle therefore returned before the recorder was ever asked to run, and a
 * BMS had no connection handle at all in version 1. So every row that exists at
 * migration time came from a wheel recording, and `WHEEL` is the value the app
 * itself assigned at the time.
 *
 * What this migration deliberately does **not** claim:
 *  - it does not invent an address or a model (both are copied untouched);
 *  - it does not invent an end reason — version 1 never recorded one, so legacy
 *    rows keep `endReason IS NULL` and the UI shows a placeholder rather than a
 *    reason the rider never saw;
 *  - it does not touch `trip_samples`, which gains no column.
 *
 * A VESC controller is also reached as `WheelFamily.VESC` with
 * `PlevCategory.WHEEL`, i.e. the app classified it as a wheel when the trip was
 * recorded; this migration reproduces the app's own classification instead of
 * re-deriving the hardware.
 */
val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        // `NOT NULL` needs a default for the rows that already exist; the same
        // literal is declared as the entity's @ColumnInfo(defaultValue) so
        // Room's post-migration schema validation compares equal.
        db.execSQL("ALTER TABLE `trips` ADD COLUMN `vehicleCategory` TEXT NOT NULL DEFAULT 'UNKNOWN'")
        // …then attribute the rows that exist now: they are all wheel trips for
        // the reason documented above. New rows always state their own value, so
        // this statement cannot affect anything recorded after the upgrade.
        db.execSQL("UPDATE `trips` SET `vehicleCategory` = 'WHEEL'")
        // Version 1 has no evidence for an end reason, so legacy rows stay NULL.
        db.execSQL("ALTER TABLE `trips` ADD COLUMN `endReason` TEXT")
    }
}
