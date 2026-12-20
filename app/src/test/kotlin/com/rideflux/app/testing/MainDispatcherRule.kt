/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.app.testing

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/**
 * Installs a [TestDispatcher] as `Dispatchers.Main` for exactly one test and
 * restores the platform dispatcher afterwards.
 *
 * ### Why a rule instead of `@Before`/`@After`
 *
 * `Dispatchers.setMain`/`resetMain` write `Dispatchers.Main` through
 * kotlinx-coroutines-test's non-concurrent guard
 * (`TestMainDispatcher$NonConcurrentlyModifiable`). Any *other* thread that
 * reads `Dispatchers.Main` at that moment makes the write throw
 * `IllegalStateException("Dispatchers.Main is used concurrently with setting
 * it")` (or `"… is modified concurrently"`). A `viewModelScope` coroutine
 * resuming on `Main.immediate` from `Dispatchers.IO` does exactly that, and
 * the exception surfaces in whichever test happens to be starting — which is
 * why the failure used to look random and always passed on a re-run.
 *
 * The window therefore has to be as small and as predictable as possible:
 *
 *  * install and restore live in one `try`/`finally`, so restoration also
 *    happens when an `@Before`/`@After` method throws. A bare
 *    `@After { Dispatchers.resetMain() }` is skipped as soon as an earlier
 *    statement of that method throws;
 *  * restoration runs after *every* `@After`, so a test's own cleanup
 *    (cancelling collectors, clearing `ViewModelStore`s) completes while its
 *    dispatcher is still installed instead of racing the next test;
 *  * work the test left queued on its scheduler is drained before the
 *    dispatcher is restored, so no continuation resumes inside the next
 *    test's window.
 *
 * Each instance owns a fresh [UnconfinedTestDispatcher], hence a fresh
 * [TestCoroutineScheduler]: virtual time never leaks from one test into the
 * next. Pass [testDispatcher] to `runTest(...)` when the body needs the same
 * scheduler, and use [scheduler] to advance virtual time.
 *
 * This rule cannot stop a coroutine that the *production* code leaves running
 * on `Dispatchers.IO` (`DashboardViewModel.connectionAsync` is deliberately
 * `NonCancellable`) from resuming onto `Main.immediate` after the test ended;
 * it only guarantees that this side of the hand-over is short, ordered and
 * always restored.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MainDispatcherRule(
    val testDispatcher: TestDispatcher = UnconfinedTestDispatcher(),
) : TestRule {

    /** Scheduler behind [testDispatcher]. Advance this instead of sleeping. */
    val scheduler: TestCoroutineScheduler get() = testDispatcher.scheduler

    override fun apply(base: Statement, description: Description): Statement =
        object : Statement() {
            override fun evaluate() {
                Dispatchers.setMain(testDispatcher)
                try {
                    base.evaluate()
                } finally {
                    restore()
                }
            }
        }

    private fun restore() {
        // Anything the test already queued runs against *this* test's
        // dispatcher. Draining work that throws is ignored: it belongs to no
        // assertion, and the test's own failure is already propagating.
        runCatching { scheduler.runCurrent() }
        Dispatchers.resetMain()
    }
}
