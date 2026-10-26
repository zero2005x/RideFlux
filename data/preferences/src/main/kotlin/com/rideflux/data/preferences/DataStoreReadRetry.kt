/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.data.preferences

import android.util.Log
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.retryWhen
import java.io.IOException

private const val DATASTORE_LOG_TAG = "RideFluxDataStore"

/**
 * How long the DataStore-backed stores keep trying after a transient read failure.
 *
 * A single `IOException` from `DataStore.data` used to end the flow for the lifetime of the
 * process ([kotlinx.coroutines.flow.catch] emits once and completes). The rider then saw an
 * empty garage/settings screen until the app was restarted even though the file was intact.
 *
 * Policy:
 *  - the first [MAX_CONSECUTIVE_ATTEMPTS] failed reads of a collector are retried with
 *    exponential backoff ([INITIAL_BACKOFF_MILLIS], doubled, capped at [MAX_BACKOFF_MILLIS]);
 *  - when that burst is exhausted the failure is reported through [DataStoreReadDiagnostics]
 *    and the published flows wait [COOLDOWN_MILLIS] before starting a new burst. They never
 *    give up, so they recover on their own when the disk becomes readable again, and they
 *    never spin: at most six attempts per cooldown (about one every ten seconds) while the
 *    failure is persistent;
 *  - one-shot reads ([DataStoreSettingsRepository.current], [DataStoreVehicleProfileStore.current])
 *    retry the same burst, then report and fall back to the defaults, because their callers
 *    run during app/boot start and must not be turned into a crash.
 *
 * `CorruptionException` is an `IOException` subclass, but retrying cannot repair corrupt bytes:
 * it is reported once and is *not* retried. No `ReplaceFileCorruptionHandler` is installed on
 * the `preferencesDataStore(name = ...)` delegates, so a corrupt file keeps failing until it is
 * reset; the handler is the recommended follow-up (see the module README).
 *
 * These values are `internal` so the unit tests can assert the bound instead of waiting for it.
 */
internal object DataStoreReadPolicy {
    /**
     * Failed reads before one diagnostics report and (for flows) a cooldown. A successful
     * emission does not reset the budget, so a source that emits and then fails again still
     * reaches the cooldown instead of retrying at the base backoff forever.
     */
    const val MAX_CONSECUTIVE_ATTEMPTS: Int = 6

    /** Backoff after the first failed attempt; doubled for each following attempt. */
    const val INITIAL_BACKOFF_MILLIS: Long = 100L

    /** Upper bound of a single backoff step. */
    const val MAX_BACKOFF_MILLIS: Long = 1_600L

    /** Pause after an exhausted burst before a StateFlow-backed read is retried again. */
    const val COOLDOWN_MILLIS: Long = 60_000L

    /** Delay before retrying after [failedAttempts] consecutive failures (1-based). */
    fun backoffMillis(failedAttempts: Int): Long {
        var backoff = INITIAL_BACKOFF_MILLIS
        repeat(failedAttempts.coerceAtLeast(1) - 1) {
            backoff = (backoff * 2).coerceAtMost(MAX_BACKOFF_MILLIS)
        }
        return backoff
    }
}

/**
 * Sink for read failures that outlive [DataStoreReadPolicy.MAX_CONSECUTIVE_ATTEMPTS], or that
 * cannot be retried at all. Production uses [Logcat]; unit tests inject a recorder so the
 * failure path is observable without touching `android.util.Log`.
 */
internal interface DataStoreReadDiagnostics {
    fun onTransientReadFailuresExhausted(store: String, attempts: Int, error: IOException)

    fun onCorruption(store: String, error: CorruptionException)

    companion object {
        val Logcat: DataStoreReadDiagnostics = object : DataStoreReadDiagnostics {
            override fun onTransientReadFailuresExhausted(
                store: String,
                attempts: Int,
                error: IOException,
            ) {
                Log.w(
                    DATASTORE_LOG_TAG,
                    "$store: DataStore read failed $attempts times in a row; keeping the last " +
                        "published value and retrying once a minute until the file is readable",
                    error,
                )
            }

            override fun onCorruption(store: String, error: CorruptionException) {
                Log.e(
                    DATASTORE_LOG_TAG,
                    "$store: DataStore file is corrupt; retrying cannot repair it and no " +
                        "ReplaceFileCorruptionHandler is installed, so reads keep failing until " +
                        "the file is reset",
                    error,
                )
            }
        }
    }
}

/** The error if it is an [IOException] that retrying may actually fix, else `null`. */
private fun Throwable.transientReadFailureOrNull(): IOException? =
    (this as? IOException)?.takeUnless { it is CorruptionException }

/**
 * Keeps a DataStore `data` flow alive across transient [IOException]s.
 *
 * Transient failures are retried per [DataStoreReadPolicy]; an exhausted burst is reported and
 * followed by [DataStoreReadPolicy.COOLDOWN_MILLIS] instead of completing the flow. A
 * [CorruptionException] is reported once and then completes the flow, which leaves the owning
 * `StateFlow` on its last published value (the defaults before the first successful read).
 * Any other exception keeps propagating to the collecting scope, as before.
 */
internal fun <T> Flow<T>.retryTransientDataStoreReads(
    store: String,
    diagnostics: DataStoreReadDiagnostics,
): Flow<T> = flow {
    // Deliberately not reset by an emission: an emit-then-fail source must still reach the
    // cooldown instead of spinning at the initial backoff.
    var failedReads = 0
    emitAll(
        this@retryTransientDataStoreReads
            .retryWhen { error, _ ->
                val transient = error.transientReadFailureOrNull()
                if (transient == null) {
                    false
                } else {
                    failedReads += 1
                    if (failedReads < DataStoreReadPolicy.MAX_CONSECUTIVE_ATTEMPTS) {
                        delay(DataStoreReadPolicy.backoffMillis(failedReads))
                    } else {
                        diagnostics.onTransientReadFailuresExhausted(
                            store,
                            failedReads,
                            transient,
                        )
                        failedReads = 0
                        delay(DataStoreReadPolicy.COOLDOWN_MILLIS)
                    }
                    true
                }
            }
            .catch { error ->
                if (error is CorruptionException) {
                    diagnostics.onCorruption(store, error)
                } else {
                    throw error
                }
            },
    )
}

/**
 * One-shot `DataStore.data.first()` read with the same transient-failure policy as
 * [retryTransientDataStoreReads].
 *
 * After the bounded burst the failure is reported and [fallback] is returned, matching the
 * previous "unreadable store means defaults" contract without swallowing the error silently.
 * Corruption is reported and falls back immediately. Non-[IOException] failures propagate.
 */
internal suspend fun <T> DataStore<Preferences>.readPreferencesWithRetry(
    store: String,
    diagnostics: DataStoreReadDiagnostics,
    fallback: () -> T,
    decode: (Preferences) -> T,
): T {
    var failedReads = 0
    while (true) {
        try {
            return decode(data.first())
        } catch (error: Throwable) {
            val transient = error.transientReadFailureOrNull()
            when {
                error is CorruptionException -> {
                    diagnostics.onCorruption(store, error)
                    return fallback()
                }

                transient == null -> throw error

                else -> {
                    failedReads += 1
                    if (failedReads >= DataStoreReadPolicy.MAX_CONSECUTIVE_ATTEMPTS) {
                        diagnostics.onTransientReadFailuresExhausted(
                            store,
                            failedReads,
                            transient,
                        )
                        return fallback()
                    }
                    delay(DataStoreReadPolicy.backoffMillis(failedReads))
                }
            }
        }
    }
}

/**
 * Runs [transform] only after one successful read of the same file.
 *
 * DataStore 1.1.1 reads the version counter before the data on its first unlocked read. If the
 * first write lands between the two, the reader captures the *new* version with the *old* empty
 * snapshot and the flow then drops the write's cache update (`version <= startState.version`).
 * The published `StateFlow` keeps the empty snapshot until the next write, which is the freeze
 * observed when a store is created and immediately upserted. Reading once before mutating
 * initialises the cache/version pair first — the same ordering the removed test-only pre-warm
 * injected, moved into the product so every caller gets it. The read is discarded; a read
 * failure surfaces exactly as the mutation's own read failure would.
 */
internal suspend fun DataStore<Preferences>.editWithWarmRead(
    transform: suspend (MutablePreferences) -> Unit,
) {
    data.first()
    edit(transform)
}
