/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.domain.vehicle

/**
 * How much of a value was actually observed, as opposed to decoded or guessed.
 *
 * The three levels are ordered by trust:
 *
 * 1. [MEASURED] — the value came from a frame whose meaning is established by
 *    a verified protocol description (or from a device-reported field that is
 *    not re-interpreted by the app).
 * 2. [UNVERIFIED_PROTOCOL] — the bytes were observed and decoded with a
 *    family/vendor description that is not L2+ evidence; the interpretation
 *    may be wrong even though the frame is real.
 * 3. [GUESSED] — the app computed the value from a formula it invented.
 *
 * The level belongs to the value, not to the device or the brand: one
 * connection can hold a measured speed and a guessed battery figure at the
 * same time, which is why the wrapper in [Provenanced] sits on each telemetry
 * snapshot instead of on a connection-wide flag.
 */
enum class VehicleProvenance {
    MEASURED,
    UNVERIFIED_PROTOCOL,
    GUESSED,
}

/**
 * A telemetry value plus the trust level it was published with.
 *
 * ## Temporary product policy (#86)
 *
 * The wrapper exists from #86 on, but every value it carries still reports
 * [VehicleProvenance.MEASURED]. That is a **provisional product decision** so
 * the connection surface can be built and consumed before the per-source
 * classification exists; it is **not** a statement that every protocol on the
 * wire is hardware-verified (many are not — see the evidence levels in
 * `docs/agent-tasks/_COMMON.md`). Issue #93 replaces this with a per-source
 * assignment; nothing in this repository may treat the current all-measured
 * policy as evidence that a decoder is L4.
 *
 * [value] is deliberately never null: "no frame yet" has exactly one
 * representation, [VehicleTelemetry.Unavailable], so a wrapper that reaches a
 * consumer always holds a real observation.
 */
data class Provenanced<out T>(
    val value: T,
    val provenance: VehicleProvenance,
) {
    companion object {
        /** Wraps [value] under the provisional all-measured policy described above. */
        fun <T> measured(value: T): Provenanced<T> = Provenanced(value, VehicleProvenance.MEASURED)
    }
}
