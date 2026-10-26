/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.data.preferences

/**
 * Upper bound for "wait until this store publishes the expected value", in milliseconds.
 *
 * This is a hang guard for a wedged test, not a product deadline: nothing in the app waits this
 * long for a preference read. It has to be larger than the store's own recovery budget, otherwise a
 * healthy but slow recovery looks like a freeze:
 *
 * * [DataStoreReadRetry] retries a failing read [DataStoreReadRetry.MAX_CONSECUTIVE_ATTEMPTS]
 *   times with exponential backoff capped at [DataStoreReadRetry.MAX_BACKOFF_MILLIS], which is
 *   about 3.1 s of waiting before the first successful read can even happen;
 * * a full `--rerun-tasks` build runs several module test JVMs at once, so the coroutine that
 *   publishes the new value can also be scheduled late.
 *
 * Measured on the merged tree at four Gradle workers: with a 5 s guard the vehicle-profile test
 * failed 1 in 6 runs and the store had recovered by the time the guard fired; with a 15 s guard it
 * passed 10 of 10. Raising this number cannot mask a frozen store — a store that never publishes
 * still fails, it only fails later.
 */
internal const val STORE_AWAIT_HANG_GUARD_MS: Long = 15_000L
