/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.domain.garage

import com.rideflux.domain.bond.BondStore
import com.rideflux.domain.bond.hasCredentialFor
import com.rideflux.domain.device.PlevCategory
import com.rideflux.domain.wheel.WheelBatteryPackStore
import com.rideflux.domain.wheel.WheelFamily
import com.rideflux.domain.wheel.WheelIdentityEvidence
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Outcome of adding or updating a vehicle in [VehicleProfileStore].
 */
sealed interface SaveVehicleOutcome {
    /**
     * [profile] was persisted (with its de-duplicated [VehicleProfile.displayName]).
     * [evicted] is non-null when adding a 33rd device evicted the oldest unpinned entry.
     */
    data class Saved(
        val profile: VehicleProfile,
        val evicted: VehicleProfile? = null,
    ) : SaveVehicleOutcome

    /**
     * Addition was refused because the list is at [limit] and every entry is pinned.
     * No existing entry was dropped or modified.
     */
    data class RefusedAllPinned(
        val limit: Int = VehicleProfileStore.MAX_SAVED_VEHICLES,
    ) : SaveVehicleOutcome
}

/**
 * Result of resolving a live session's verified identity against saved records.
 *
 * [mergedFromAddress] is non-null only when a strong fingerprint
 * (`category + family + model + serial`) matched a different saved address and
 * moved that record onto [profile]'s current address.
 */
data class IdentityResolution(
    val profile: VehicleProfile,
    val mergedFromAddress: String? = null,
)

/**
 * Persistence boundary for the rider's saved vehicles.
 *
 * Implementations must persist [VehicleProfile] records across process death.
 * [familyHints] is a synchronous snapshot used by the BLE repository before it
 * opens a connection: a saved family is only a hint and discovery still
 * decides. [profiles] is the ordered list shown by the scanner/garage UI.
 */
interface VehicleProfileStore {
    val profiles: StateFlow<List<VehicleProfile>>

    /** address (normalized) → explicitly saved family, for pre-connect hints. */
    val familyHints: StateFlow<Map<String, WheelFamily>>

    suspend fun current(): List<VehicleProfile>

    suspend fun profile(address: String): VehicleProfile?

    /**
     * Save [profile], de-duplicating its display name against other entries and
     * enforcing [MAX_SAVED_VEHICLES]. Adding a new device above the cap evicts
     * the oldest unpinned device, or returns [SaveVehicleOutcome.RefusedAllPinned]
     * when all [MAX_SAVED_VEHICLES] entries are pinned.
     */
    suspend fun save(profile: VehicleProfile): SaveVehicleOutcome {
        upsert(profile)
        val persisted = profile(profile.address) ?: profile
        return SaveVehicleOutcome.Saved(persisted)
    }

    suspend fun upsert(profile: VehicleProfile)

    /**
     * Atomically read the latest persisted record, apply [transform], and
     * write the result. Implementations that can serialize this against
     * their storage must do so; a default read-then-[upsert] is only a
     * compatibility fallback for simple in-memory fakes.
     */
    suspend fun update(address: String, transform: (VehicleProfile) -> VehicleProfile): VehicleProfile? {
        val key = normalizeVehicleAddress(address)
        val current = profile(key) ?: return null
        val next = transform(current)
        upsert(next)
        return profile(next.address) ?: next
    }

    suspend fun setPinned(address: String, pinned: Boolean): VehicleProfile? =
        update(address) { it.copy(pinned = pinned) }

    suspend fun recordConnected(
        address: String,
        connectedAtMillis: Long,
        bondMac: String? = null,
    ): VehicleProfile? = update(address) { current ->
        val normalizedBond = bondMac?.trim()?.takeIf { it.isNotEmpty() }?.let(::normalizeVehicleAddress)
        current.copy(
            lastConnectedAtMillis = connectedAtMillis,
            bondMac = normalizedBond ?: current.bondMac,
        )
    }

    /**
     * Resolve a session-verified identity (`MODEL_AND_FIRMWARE`) against the
     * saved list. When [serialNumber] and [family] form a [StrongVehicleFingerprint]
     * matching a record at an older Bluetooth address, that record moves to
     * [address] preserving its alias, pin, alert overrides, calibration, notes
     * and [VehicleProfile.bondMac]. Weak identities (`serialNumber == null`)
     * update [address] in place and never merge another record.
     */
    suspend fun resolveVerifiedIdentity(
        address: String,
        category: PlevCategory,
        family: WheelFamily?,
        modelName: String,
        serialNumber: String?,
        firmwareVersion: String,
        evidence: WheelIdentityEvidence,
        connectedAtMillis: Long? = null,
        donorHadBond: Boolean = false,
        currentHasBond: Boolean = false,
    ): IdentityResolution? {
        val updated = update(address) { current ->
            val cleanModel = modelName.trim()
            current.copy(
                modelName = cleanModel,
                serialNumber = serialNumber?.trim()?.takeIf { it.isNotEmpty() } ?: current.serialNumber,
                firmwareVersion = firmwareVersion.trim(),
                identityEvidence = evidence,
                family = current.family ?: family,
                displayName = if (current.displayName == current.address) cleanModel else current.displayName,
                lastConnectedAtMillis = connectedAtMillis ?: current.lastConnectedAtMillis,
                bondMac = current.bondMac ?: current.address.takeIf { currentHasBond },
            )
        } ?: return null
        return IdentityResolution(updated)
    }

    /**
     * Candidate suggestions matching a weak fingerprint (`category + model`).
     * Read-only by contract: a weak match must never merge records silently.
     */
    suspend fun findWeakFingerprintMatches(
        category: PlevCategory,
        modelName: String,
        excludeAddress: String? = null,
    ): List<VehicleProfile> {
        val cleanModel = modelName.trim()
        if (cleanModel.isEmpty()) return emptyList()
        val excluded = excludeAddress?.let(::normalizeVehicleAddress)
        return current().filter { candidate ->
            candidate.address != excluded &&
                candidate.category == category &&
                candidate.modelName?.trim()?.equals(cleanModel, ignoreCase = true) == true
        }
    }

    suspend fun remove(address: String)

    companion object {
        const val MAX_SAVED_VEHICLES: Int = 32

        /** A no-op store for tests and for call sites that predate the garage. */
        fun empty(): VehicleProfileStore = InMemoryVehicleProfileStore()
    }
}

/**
 * Persist identity that a live session actually decoded. The rider's alias,
 * alert override, calibration, pin and notes are preserved; [family] only fills
 * a missing value and never replaces an explicit rider choice. A null model or
 * firmware is ignored so a weak discovery hint cannot upgrade a profile.
 *
 * When [serialNumber] is also present, a strong-fingerprint match at an older
 * Bluetooth address merges onto [address], moves any configured battery
 * cell-count in [batteryPacks], and leaves pairing credentials in [bondStore]
 * untouched (surfacing [VehicleProfile.needsRePairing] when a credential stays
 * bound to the old address).
 */
suspend fun VehicleProfileStore.updateIdentifiedIdentity(
    address: String,
    modelName: String?,
    firmwareVersion: String?,
    family: WheelFamily?,
    evidence: WheelIdentityEvidence?,
    serialNumber: String? = null,
    category: PlevCategory = PlevCategory.WHEEL,
    batteryPacks: WheelBatteryPackStore? = null,
    bondStore: BondStore? = null,
    connectedAtMillis: Long? = null,
): VehicleProfile? {
    // Only model+firmware evidence may occupy the verified identity fields.
    // A FAMILY_ONLY or MODEL_ONLY event is a routing hint, not a saved model.
    if (evidence != WheelIdentityEvidence.MODEL_AND_FIRMWARE) return null
    if (modelName.isNullOrBlank() || firmwareVersion.isNullOrBlank()) return null

    val normalizedAddress = normalizeVehicleAddress(address)
    val strong = StrongVehicleFingerprint.of(category, family, modelName, serialNumber)
    val donorAddress = if (strong != null) {
        current().firstOrNull { it.address != normalizedAddress && it.strongFingerprint() == strong }?.address
    } else {
        null
    }
    val donorHadBond = if (donorAddress != null && bondStore != null) {
        bondStore.hasCredentialFor(donorAddress)
    } else {
        false
    }
    val currentHasBond = bondStore?.hasCredentialFor(normalizedAddress) == true

    val resolution = resolveVerifiedIdentity(
        address = normalizedAddress,
        category = category,
        family = family,
        modelName = modelName,
        serialNumber = serialNumber,
        firmwareVersion = firmwareVersion,
        evidence = evidence,
        connectedAtMillis = connectedAtMillis,
        donorHadBond = donorHadBond,
        currentHasBond = currentHasBond,
    ) ?: return null

    val mergedFrom = resolution.mergedFromAddress
    if (mergedFrom != null && batteryPacks != null) {
        batteryPacks.moveSeriesCells(fromAddress = mergedFrom, toAddress = normalizedAddress)
    }
    return resolution.profile
}

/**
 * Pure list-transition rules shared by [InMemoryVehicleProfileStore] and the
 * DataStore implementation so eviction, pinning, display-name de-duplication
 * and strong-fingerprint merging behave identically across both stores.
 */
object VehicleProfileListRules {

    fun normalizeInitial(initial: List<VehicleProfile>): List<VehicleProfile> {
        var acc = emptyList<VehicleProfile>()
        for (profile in initial) {
            val (next, outcome) = save(acc, profile)
            if (outcome is SaveVehicleOutcome.Saved) {
                acc = next
            }
        }
        return acc
    }

    fun sortForDisplay(ordered: List<VehicleProfile>): List<VehicleProfile> =
        ordered.sortedWith(
            compareByDescending<VehicleProfile> { it.pinned }
                .thenBy { it.displayName },
        )

    fun familyHintsOf(profiles: List<VehicleProfile>): Map<String, WheelFamily> =
        profiles.mapNotNull { profile -> profile.family?.let { profile.address to it } }.toMap()

    fun save(
        ordered: List<VehicleProfile>,
        incoming: VehicleProfile,
    ): Pair<List<VehicleProfile>, SaveVehicleOutcome> {
        val existingIndex = ordered.indexOfFirst { it.id == incoming.id }
        if (existingIndex >= 0) {
            val taken = ordered
                .filterNot { it.id == incoming.id }
                .mapTo(linkedSetOf()) { it.displayName }
            val fallback = incoming.modelName ?: incoming.address
            val deduped = incoming.copy(
                displayName = deduplicateVehicleDisplayName(incoming.displayName, taken, fallback),
            )
            val next = ordered.toMutableList().apply { this[existingIndex] = deduped }
            return next to SaveVehicleOutcome.Saved(deduped)
        }

        var working = ordered
        var evicted: VehicleProfile? = null
        if (working.size >= VehicleProfileStore.MAX_SAVED_VEHICLES) {
            val victim = working
                .filterNot { it.pinned }
                .minByOrNull { it.lastConnectedAtMillis ?: Long.MIN_VALUE }
                ?: return ordered to SaveVehicleOutcome.RefusedAllPinned(
                    VehicleProfileStore.MAX_SAVED_VEHICLES,
                )
            evicted = victim
            working = working.filterNot { it.id == victim.id }
        }

        val taken = working.mapTo(linkedSetOf()) { it.displayName }
        val fallback = incoming.modelName ?: incoming.address
        val deduped = incoming.copy(
            displayName = deduplicateVehicleDisplayName(incoming.displayName, taken, fallback),
        )
        return (working + deduped) to SaveVehicleOutcome.Saved(deduped, evicted = evicted)
    }

    fun update(
        ordered: List<VehicleProfile>,
        address: String,
        transform: (VehicleProfile) -> VehicleProfile,
    ): Pair<List<VehicleProfile>, VehicleProfile?> {
        val key = normalizeVehicleAddress(address)
        val index = ordered.indexOfFirst { it.address == key }
        if (index < 0) return ordered to null
        val current = ordered[index]
        val rawNext = transform(current)
        val taken = ordered
            .filterIndexed { idx, item -> idx != index && item.id != rawNext.id }
            .mapTo(linkedSetOf()) { it.displayName }
        val fallback = rawNext.modelName ?: rawNext.address
        val deduped = rawNext.copy(
            displayName = deduplicateVehicleDisplayName(rawNext.displayName, taken, fallback),
        )
        val next = ordered.toMutableList().apply {
            this[index] = deduped
        }.distinctBy { it.id }
        return next to deduped
    }

    fun remove(ordered: List<VehicleProfile>, address: String): List<VehicleProfile> {
        val key = normalizeVehicleAddress(address)
        return ordered.filterNot { it.address == key }
    }

    fun resolveVerifiedIdentity(
        ordered: List<VehicleProfile>,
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
    ): Pair<List<VehicleProfile>, IdentityResolution?> {
        val newKey = normalizeVehicleAddress(address)
        val cleanModel = modelName.trim()
        val cleanFirmware = firmwareVersion.trim()
        val cleanSerial = serialNumber?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanModel.isEmpty() || cleanFirmware.isEmpty()) return ordered to null

        val strong = StrongVehicleFingerprint.of(category, family, cleanModel, cleanSerial)
        val donorIndex = if (strong != null) {
            ordered.indexOfFirst { it.address != newKey && it.strongFingerprint() == strong }
        } else {
            -1
        }

        if (donorIndex >= 0) {
            val donor = ordered[donorIndex]
            val placeholder = ordered.firstOrNull { it.address == newKey }
            val remaining = ordered.filterNot { it.id == donor.id || it.id == newKey }
            val taken = remaining.mapTo(linkedSetOf()) { it.displayName }
            val desiredName = if (donor.displayName == donor.address) cleanModel else donor.displayName
            val effectiveBondMac = donor.bondMac
                ?: donor.address.takeIf { donorHadBond }
                ?: placeholder?.bondMac
                ?: newKey.takeIf { currentHasBond }
            val merged = VehicleProfile(
                id = newKey,
                address = newKey,
                category = category,
                family = donor.family ?: family,
                displayName = deduplicateVehicleDisplayName(desiredName, taken, cleanModel),
                modelName = cleanModel,
                serialNumber = cleanSerial,
                firmwareVersion = cleanFirmware,
                identityEvidence = evidence,
                transportHint = donor.transportHint ?: placeholder?.transportHint,
                alertThresholds = donor.alertThresholds ?: placeholder?.alertThresholds,
                calibration = if (donor.calibration != VehicleCalibration()) {
                    donor.calibration
                } else {
                    placeholder?.calibration ?: VehicleCalibration()
                },
                notes = donor.notes ?: placeholder?.notes,
                lastConnectedAtMillis = connectedAtMillis ?: donor.lastConnectedAtMillis,
                bondMac = effectiveBondMac,
                pinned = donor.pinned || (placeholder?.pinned == true),
            )
            val insertAt = donorIndex.coerceAtMost(remaining.size)
            val next = remaining.toMutableList().apply { add(insertAt, merged) }
            return next to IdentityResolution(profile = merged, mergedFromAddress = donor.address)
        }

        val (next, updated) = update(ordered, newKey) { current ->
            val desiredName = if (current.displayName == current.address) cleanModel else current.displayName
            current.copy(
                modelName = cleanModel,
                serialNumber = cleanSerial ?: current.serialNumber,
                firmwareVersion = cleanFirmware,
                identityEvidence = evidence,
                family = current.family ?: family,
                displayName = desiredName,
                lastConnectedAtMillis = connectedAtMillis ?: current.lastConnectedAtMillis,
                bondMac = current.bondMac ?: newKey.takeIf { currentHasBond },
            )
        }
        return next to updated?.let { IdentityResolution(profile = it, mergedFromAddress = null) }
    }
}

/**
 * Process-local implementation used by tests and as the default for call
 * sites that do not inject a persistent store. Production wiring uses the
 * DataStore-backed implementation in `:data:preferences`.
 */
class InMemoryVehicleProfileStore(
    initial: List<VehicleProfile> = emptyList(),
) : VehicleProfileStore {
    private val editMutex = Mutex()
    private var insertionOrdered: List<VehicleProfile> = VehicleProfileListRules.normalizeInitial(initial)
    private val _profiles = MutableStateFlow(VehicleProfileListRules.sortForDisplay(insertionOrdered))
    override val profiles: StateFlow<List<VehicleProfile>> = _profiles.asStateFlow()

    private val _familyHints = MutableStateFlow(VehicleProfileListRules.familyHintsOf(_profiles.value))
    override val familyHints: StateFlow<Map<String, WheelFamily>> = _familyHints.asStateFlow()

    override suspend fun current(): List<VehicleProfile> = _profiles.value

    override suspend fun profile(address: String): VehicleProfile? {
        val key = normalizeVehicleAddress(address)
        return _profiles.value.firstOrNull { it.address == key }
    }

    override suspend fun save(profile: VehicleProfile): SaveVehicleOutcome = editMutex.withLock {
        val (next, outcome) = VehicleProfileListRules.save(insertionOrdered, profile)
        if (outcome is SaveVehicleOutcome.Saved) {
            publish(next)
        }
        outcome
    }

    override suspend fun upsert(profile: VehicleProfile) {
        save(profile)
    }

    override suspend fun update(
        address: String,
        transform: (VehicleProfile) -> VehicleProfile,
    ): VehicleProfile? = editMutex.withLock {
        val (next, updated) = VehicleProfileListRules.update(insertionOrdered, address, transform)
        if (updated != null) {
            publish(next)
        }
        updated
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
    ): IdentityResolution? = editMutex.withLock {
        val (next, resolution) = VehicleProfileListRules.resolveVerifiedIdentity(
            ordered = insertionOrdered,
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
        if (resolution != null) {
            publish(next)
        }
        resolution
    }

    override suspend fun remove(address: String) = editMutex.withLock {
        publish(VehicleProfileListRules.remove(insertionOrdered, address))
    }

    private fun publish(nextOrdered: List<VehicleProfile>) {
        insertionOrdered = nextOrdered
        val sorted = VehicleProfileListRules.sortForDisplay(nextOrdered)
        _profiles.value = sorted
        _familyHints.value = VehicleProfileListRules.familyHintsOf(sorted)
    }
}
