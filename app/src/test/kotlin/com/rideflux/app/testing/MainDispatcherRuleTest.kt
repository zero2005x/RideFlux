/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.app.testing

import com.rideflux.app.ui.bond.BondBackupViewModelTest
import com.rideflux.app.ui.dashboard.DashboardViewModelBatteryPackTest
import com.rideflux.app.ui.dashboard.DashboardViewModelBehaviourTest
import com.rideflux.app.ui.dashboard.DashboardViewModelMiTest
import com.rideflux.app.ui.settings.SettingsViewModelActionsTest
import com.rideflux.app.ui.settings.SettingsViewModelBackupTest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Contract tests for [MainDispatcherRule].
 *
 * The regression these pin down is the intermittent `IllegalStateException`
 * ("Dispatchers.Main is used concurrently with setting it") that used to hit
 * whichever `ViewModel` test happened to be starting: `Dispatchers.Main` was
 * written by a per-class `@Before`/`@After` pair whose restoration could be
 * skipped, and read concurrently by coroutines the previous test left running.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@OptIn(ExperimentalCoroutinesApi::class)
class MainDispatcherRuleTest {

    private val rule = MainDispatcherRule()

    @Test
    fun aFailingTestBodyStillRestoresThePlatformMainDispatcher() {
        val rule = MainDispatcherRule()
        val failure = IllegalStateException("boom")
        val statement = rule.apply(body { throw failure }, description())

        val thrown = runCatching { statement.evaluate() }.exceptionOrNull()

        assertSame("the fixture must not swallow the test's failure", failure, thrown)
        assertMainIsThePlatformDispatcher()
    }

    @Test
    fun aFailingCleanupStillRestoresThePlatformMainDispatcher() {
        // Models the real defect: an @After whose *own* body throws before it
        // reaches Dispatchers.resetMain(). JUnit still runs that @After, but
        // the reset never happens — unless the rule owns the restoration.
        val rule = MainDispatcherRule()
        val statement = rule.apply(
            body {
                try {
                    throw IllegalStateException("cleanup exploded")
                } finally {
                    // nothing here resets Main on purpose
                }
            },
            description(),
        )

        runCatching { statement.evaluate() }

        assertMainIsThePlatformDispatcher()
    }

    @Test
    fun eachRuleInstanceOwnsAFreshScheduler() {
        val first = MainDispatcherRule()
        val second = MainDispatcherRule()

        assertNotSame(first.scheduler, second.scheduler)
        first.scheduler.advanceTimeBy(1_000L)
        assertEquals("virtual time must not leak between tests", 0L, second.scheduler.currentTime)
    }

    @Test
    fun workQueuedOnTheTestDispatcherIsDrainedBeforeRestoration() {
        val rule = MainDispatcherRule(StandardTestDispatcher())
        var ran = false
        val statement = rule.apply(
            body { CoroutineScope(Dispatchers.Main).launch { ran = true } },
            description(),
        )

        statement.evaluate()

        assertTrue("queued Main work must run while the dispatcher is installed", ran)
    }

    @Test
    fun theRuleDispatcherSharesItsVirtualClockWithRunTest() = runTest(rule.testDispatcher) {
        assertEquals(rule.scheduler.currentTime, testScheduler.currentTime)

        advanceTimeBy(500L)

        assertEquals("runTest and the rule must share one virtual clock", 500L, rule.scheduler.currentTime)
    }

    /**
     * The AC of this ticket: the six `ViewModel` test classes install the
     * shared rule instead of each carrying its own `@Before`/`@After`
     * `setMain`/`resetMain` pair.
     */
    @Test
    fun everyViewModelTestClassInstallsTheSharedMainDispatcherRule() {
        val classes = listOf(
            SettingsViewModelBackupTest::class.java,
            SettingsViewModelActionsTest::class.java,
            DashboardViewModelMiTest::class.java,
            DashboardViewModelBatteryPackTest::class.java,
            DashboardViewModelBehaviourTest::class.java,
            BondBackupViewModelTest::class.java,
        )

        val missing = classes
            .filter { type ->
                type.declaredFields.none { MainDispatcherRule::class.java.isAssignableFrom(it.type) }
            }
            .map { it.simpleName }

        assertEquals("these classes must install MainDispatcherRule", emptyList<String>(), missing)
    }

    private fun body(block: () -> Unit) = object : Statement() {
        override fun evaluate() = block()
    }

    private fun description(): Description =
        Description.createTestDescription(MainDispatcherRuleTest::class.java, "fixture")

    /**
     * A dispatcher that is still ours runs `launch` eagerly (unconfined) or
     * keeps the task on our scheduler; the platform dispatcher does neither.
     */
    private fun assertMainIsThePlatformDispatcher() {
        var ranOnTestDispatcher = false
        val job = CoroutineScope(Dispatchers.Main).launch { ranOnTestDispatcher = true }
        assertFalse(
            "Dispatchers.Main still points at a test dispatcher after the rule restored it",
            ranOnTestDispatcher,
        )
        job.cancel()
    }
}
