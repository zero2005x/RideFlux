/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.domain.vehicle

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow

/**
 * A read-only [StateFlow] derived from hot upstream flows without owning a
 * subscription scope.
 *
 * The typed connections publish [StateFlow]s, and the common surface has to
 * keep that shape (`value` reads are synchronous and consumers do not have to
 * start a collector). `stateIn` would need a scope per adapter whose lifecycle
 * someone has to cancel; this instead derives on demand:
 *
 * - [value] maps the current upstream value, so it is always current,
 * - [collect] subscribes to the upstream changes and emits them,
 * - [replayCache] holds the current value, as a [StateFlow] must.
 *
 * The upstream flows are the typed connections' own hot [StateFlow]s, so a
 * collector here cannot miss or replay a stale value; every collector derives
 * its own conflation, which is exactly what a `stateIn` collector would do.
 */
internal class DerivedStateFlow<T>(
    private val read: () -> T,
    private val changes: () -> Flow<T>,
) : StateFlow<T> {

    override val value: T get() = read()

    override val replayCache: List<T> get() = listOf(read())

    override suspend fun collect(collector: FlowCollector<T>): Nothing {
        changes().collect { collector.emit(it) }
        // A StateFlow never completes; reaching here would mean an upstream
        // violated that contract.
        error("DerivedStateFlow upstream completed")
    }
}
