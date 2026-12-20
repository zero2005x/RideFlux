/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.rideflux.domain.device.PlevCategory
import com.rideflux.domain.garage.IdentityResolution
import com.rideflux.domain.garage.SaveVehicleOutcome
import com.rideflux.domain.garage.VehicleCalibration
import com.rideflux.domain.garage.VehicleProfile
import com.rideflux.domain.garage.VehicleProfileListRules
import com.rideflux.domain.garage.VehicleProfileStore
import com.rideflux.domain.garage.normalizeVehicleAddress
import com.rideflux.domain.settings.AlertThresholds
import com.rideflux.domain.wheel.WheelFamily
import com.rideflux.domain.wheel.WheelIdentityEvidence
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

private val Context.rideFluxVehicles by preferencesDataStore(name = "rideflux_vehicles")

/**
 * [VehicleProfileStore] persisted in its own DataStore file.
 *
 * One string key ([LIST_KEY] = `"saved_vehicles"`) holds the entire ordered
 * list as `\n`-separated `v3` records, so cap enforcement, oldest-unpinned
 * eviction, display-name de-duplication and strong-fingerprint address merges
 * happen atomically on one value. Legacy per-vehicle `vehicle_<ADDRESS>` keys
 * (`v1` and `v2`) are read transparently and migrated into [LIST_KEY] on the
 * next write.
 *
 * Records that fail to parse, carry an unknown category/family, or have
 * inconsistent identifiers are dropped rather than guessed — a scooter profile
 * must never silently become a wheel.
 */
class DataStoreVehicleProfileStore internal constructor(
    private val dataStore: DataStore<Preferences>,
    scope: CoroutineScope,
) : VehicleProfileStore {
    constructor(
        context: Context,
        scope: CoroutineScope,
    ) : this(context.applicationContext.rideFluxVehicles, scope)

    override val profiles: StateFlow<List<VehicleProfile>> = dataStore.data
        .catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        }
        .map { preferences -> VehicleProfileListRules.sortForDisplay(decodeOrdered(preferences)) }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    override val familyHints: StateFlow<Map<String, WheelFamily>> = profiles
        .map(VehicleProfileListRules::familyHintsOf)
        .stateIn(scope, SharingStarted.Eagerly, emptyMap())

    override suspend fun current(): List<VehicleProfile> =
        dataStore.data
            .catch { error ->
                if (error is IOException) emit(emptyPreferences()) else throw error
            }
            .map { preferences -> VehicleProfileListRules.sortForDisplay(decodeOrdered(preferences)) }
            .first()

    override suspend fun profile(address: String): VehicleProfile? {
        val key = normalizeVehicleAddress(address)
        return current().firstOrNull { it.address == key }
    }

    override suspend fun save(profile: VehicleProfile): SaveVehicleOutcome {
        warmStore()
        lateinit var outcome: SaveVehicleOutcome
        dataStore.edit { preferences ->
            val current = decodeOrdered(preferences)
            val (next, result) = VehicleProfileListRules.save(current, profile)
            outcome = result
            if (result is SaveVehicleOutcome.Saved) {
                writeOrdered(preferences, next)
            }
        }
        return outcome
    }

    override suspend fun upsert(profile: VehicleProfile) {
        save(profile)
    }

    override suspend fun update(
        address: String,
        transform: (VehicleProfile) -> VehicleProfile,
    ): VehicleProfile? {
        warmStore()
        var updated: VehicleProfile? = null
        dataStore.edit { preferences ->
            val current = decodeOrdered(preferences)
            val (next, result) = VehicleProfileListRules.update(current, address, transform)
            updated = result
            if (result != null) {
                writeOrdered(preferences, next)
            }
        }
        return updated
    }

    override suspend fun resolveVerifiedIdentity(
        address: String,
        category: PlevCategory,
        family: WheelFamily?,
        modelName: String,
        serialNumber: String?,
        firmwareVersion: String,
        evidence: WheelIdentityEvidence,
        connectedAtMillis: Long?,
        donorHadBond: Boolean,
        currentHasBond: Boolean,
    ): IdentityResolution? {
        warmStore()
        var resolution: IdentityResolution? = null
        dataStore.edit { preferences ->
            val current = decodeOrdered(preferences)
            val (next, result) = VehicleProfileListRules.resolveVerifiedIdentity(
                ordered = current,
                address = address,
                category = category,
                family = family,
                modelName = modelName,
                serialNumber = serialNumber,
                firmwareVersion = firmwareVersion,
                evidence = evidence,
                connectedAtMillis = connectedAtMillis,
                donorHadBond = donorHadBond,
                currentHasBond = currentHasBond,
            )
            resolution = result
            if (result != null) {
                writeOrdered(preferences, next)
            }
        }
        return resolution
    }

    override suspend fun remove(address: String) {
        warmStore()
        dataStore.edit { preferences ->
            val current = decodeOrdered(preferences)
            val next = VehicleProfileListRules.remove(current, address)
            writeOrdered(preferences, next)
        }
    }

    /**
     * Complete one read before mutating so DataStore 1.1.1's initial unlocked
     * read cannot pair a stale snapshot with the post-write version counter.
     */
    private suspend fun warmStore() {
        dataStore.data
            .catch { error ->
                if (error is IOException) emit(emptyPreferences()) else throw error
            }
            .first()
    }

    private fun writeOrdered(preferences: MutablePreferences, ordered: List<VehicleProfile>) {
        // Retire any legacy per-vehicle keys now that the single list key owns storage.
        val legacyKeys = preferences.asMap().keys.filter { it.name.startsWith(LEGACY_PREFIX) }
        legacyKeys.forEach { preferences.remove(it) }

        if (ordered.isEmpty()) {
            preferences.remove(LIST_PREF_KEY)
        } else {
            preferences[LIST_PREF_KEY] = ordered.joinToString(RECORD_SEPARATOR.toString(), transform = ::encode)
        }
    }

    private fun decodeOrdered(preferences: Preferences): List<VehicleProfile> {
        val byId = LinkedHashMap<String, VehicleProfile>()
        val rawList = preferences[LIST_PREF_KEY]
        if (!rawList.isNullOrEmpty()) {
            for (line in rawList.split(RECORD_SEPARATOR)) {
                if (line.isEmpty()) continue
                val decoded = decode(line) ?: continue
                if (decoded.id !in byId) {
                    byId[decoded.id] = decoded
                }
            }
        }

        // Read any unmigrated v1/v2 per-vehicle entries seamlessly.
        val legacy = preferences.asMap().mapNotNull { (key, value) ->
            if (!key.name.startsWith(LEGACY_PREFIX)) return@mapNotNull null
            val stored = value as? String ?: return@mapNotNull null
            val expectedAddress = key.name.removePrefix(LEGACY_PREFIX)
            decode(stored)
                ?.takeIf { it.address == expectedAddress && it.id == normalizeVehicleAddress(expectedAddress) }
        }.sortedBy { it.displayName }

        for (profile in legacy) {
            if (profile.id !in byId && byId.size < VehicleProfileStore.MAX_SAVED_VEHICLES) {
                byId[profile.id] = profile
            }
        }
        return byId.values.take(VehicleProfileStore.MAX_SAVED_VEHICLES)
    }

    private fun encode(profile: VehicleProfile): String = listOf(
        VERSION_V3,
        profile.id,
        profile.address,
        profile.category.name,
        profile.family?.name.orEmpty(),
        escape(profile.displayName),
        escape(profile.modelName.orEmpty()),
        escape(profile.firmwareVersion.orEmpty()),
        profile.alertThresholds?.speedLimitKmh?.toString().orEmpty(),
        profile.alertThresholds?.temperatureLimitC?.toString().orEmpty(),
        profile.alertThresholds?.lowBatteryPercent?.toString().orEmpty(),
        profile.alertThresholds?.pwmAlertPercent?.toString().orEmpty(),
        profile.alertThresholds?.enabled?.toString().orEmpty(),
        profile.calibration.pitchOffsetDegrees.toString(),
        profile.calibration.rollOffsetDegrees.toString(),
        escape(profile.notes.orEmpty()),
        profile.identityEvidence?.name.orEmpty(),
        escape(profile.transportHint.orEmpty()),
        escape(profile.serialNumber.orEmpty()),
        profile.lastConnectedAtMillis?.toString().orEmpty(),
        profile.bondMac.orEmpty(),
        profile.pinned.toString(),
    ).joinToString(FIELD_SEPARATOR.toString())

    private fun decode(raw: String): VehicleProfile? {
        val fields = split(raw)
        val version = fields.firstOrNull()
        val expectedCount = when (version) {
            VERSION_V1 -> FIELD_COUNT_V1
            VERSION_V2 -> FIELD_COUNT_V2
            VERSION_V3 -> FIELD_COUNT_V3
            else -> return null
        }
        if (fields.size != expectedCount) return null
        val id = fields[1].trim()
        val address = normalizeVehicleAddress(fields[2])
        if (id.isBlank() || address.isBlank() || id != address) return null
        val category = runCatching { PlevCategory.valueOf(fields[3]) }.getOrNull() ?: return null
        val family = fields[4].takeIf { it.isNotBlank() }?.let { name ->
            runCatching { WheelFamily.valueOf(name) }.getOrNull() ?: return null
        }
        val modelName = unescape(fields[6]).takeIf { it.isNotBlank() }
        val displayName = unescape(fields[5]).trim()
            .ifBlank { modelName.orEmpty() }
            .ifBlank { address }
        val identityEvidence = if (version == VERSION_V2 || version == VERSION_V3) {
            fields[16].takeIf { it.isNotBlank() }?.let { name ->
                runCatching { WheelIdentityEvidence.valueOf(name) }.getOrNull() ?: return null
            }
        } else null
        val transportHint = if (version == VERSION_V2 || version == VERSION_V3) {
            unescape(fields[17]).takeIf { it.isNotBlank() }
        } else null
        val serialNumber = if (version == VERSION_V3) {
            unescape(fields[18]).takeIf { it.isNotBlank() }
        } else null
        val lastConnectedAtMillis = if (version == VERSION_V3 && fields[19].isNotBlank()) {
            fields[19].toLongOrNull() ?: return null
        } else null
        val bondMac = if (version == VERSION_V3 && fields[20].isNotBlank()) {
            normalizeVehicleAddress(fields[20]).takeIf { it.isNotBlank() }
        } else null
        val pinned = if (version == VERSION_V3) {
            fields[21].toBooleanStrictOrNull() ?: return null
        } else false
        val thresholds = decodeThresholds(fields)
        val calibration = runCatching {
            VehicleCalibration(
                pitchOffsetDegrees = fields[13].toFloat(),
                rollOffsetDegrees = fields[14].toFloat(),
            )
        }.getOrDefault(VehicleCalibration())
        return runCatching {
            VehicleProfile(
                id = id,
                address = address,
                category = category,
                family = family,
                displayName = displayName,
                modelName = modelName,
                serialNumber = serialNumber,
                firmwareVersion = unescape(fields[7]).takeIf { it.isNotBlank() },
                identityEvidence = identityEvidence,
                transportHint = transportHint,
                alertThresholds = thresholds,
                calibration = calibration,
                notes = unescape(fields[15]).takeIf { it.isNotBlank() },
                lastConnectedAtMillis = lastConnectedAtMillis,
                bondMac = bondMac,
                pinned = pinned,
            )
        }.getOrNull()
    }

    private fun decodeThresholds(fields: List<String>): AlertThresholds? {
        if (fields[8].isBlank() && fields[9].isBlank() && fields[10].isBlank() &&
            fields[11].isBlank() && fields[12].isBlank()
        ) {
            return null
        }
        val speed = fields[8].toFloatOrNull() ?: return null
        val temperature = fields[9].toFloatOrNull() ?: return null
        val lowBattery = fields[10].toFloatOrNull() ?: return null
        val pwm = fields[11].toFloatOrNull() ?: return null
        val enabled = fields[12].toBooleanStrictOrNull() ?: return null
        if (speed !in 1f..150f || temperature !in 20f..150f ||
            lowBattery !in 1f..99f || pwm !in 1f..100f
        ) {
            return null
        }
        return AlertThresholds(
            speedLimitKmh = speed,
            temperatureLimitC = temperature,
            lowBatteryPercent = lowBattery,
            pwmAlertPercent = pwm,
            enabled = enabled,
        )
    }

    private fun escape(value: String): String =
        value
            .replace("\\", "\\\\")
            .replace("$FIELD_SEPARATOR", "\\$FIELD_SEPARATOR")
            .replace("\n", "\\n")
            .replace("\r", "\\r")

    private fun unescape(value: String): String {
        val out = StringBuilder(value.length)
        var escaped = false
        for (c in value) {
            if (escaped) {
                when (c) {
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    else -> out.append(c)
                }
                escaped = false
            } else if (c == '\\') {
                escaped = true
            } else {
                out.append(c)
            }
        }
        return out.toString()
    }

    private fun split(raw: String): List<String> {
        val fields = mutableListOf<String>()
        val current = StringBuilder()
        var escaped = false
        for (c in raw) {
            when {
                escaped -> {
                    current.append('\\').append(c)
                    escaped = false
                }
                c == '\\' -> escaped = true
                c == FIELD_SEPARATOR -> {
                    fields += current.toString()
                    current.clear()
                }
                else -> current.append(c)
            }
        }
        if (escaped) current.append('\\')
        fields += current.toString()
        return fields
    }

    internal companion object {
        const val LIST_KEY_NAME = "saved_vehicles"
        val LIST_PREF_KEY = stringPreferencesKey(LIST_KEY_NAME)
        const val VERSION_V1 = "v1"
        const val VERSION_V2 = "v2"
        const val VERSION_V3 = "v3"
        const val LEGACY_PREFIX = "vehicle_"
        const val FIELD_SEPARATOR = '|'
        const val RECORD_SEPARATOR = '\n'
        const val FIELD_COUNT_V1 = 16
        const val FIELD_COUNT_V2 = 18
        const val FIELD_COUNT_V3 = 22
    }
}
