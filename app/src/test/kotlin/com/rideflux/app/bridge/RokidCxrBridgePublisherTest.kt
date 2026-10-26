/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.app.bridge

import android.app.Application
import android.content.Context
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Shutdown contract of [RokidCxrBridgePublisher]: once `stop()` has run, a late `open()` from the
 * service's still-running open job must return false without probing Bluetooth or re-arming the
 * CXR SDK.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class RokidCxrBridgePublisherTest {
    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun openAfterStopIsRefusedWithoutTouchingBluetooth() = runBlocking {
        val context = mockk<Context>()
        every { context.getSystemService(any()) } returns null
        val states = mutableListOf<GlassesLinkState>()
        val parentScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val publisher = RokidCxrBridgePublisher(context, parentScope, states::add)
        try {
            publisher.stop()
            states.clear()

            assertFalse(publisher.open())

            verify(exactly = 0) { context.getSystemService(any()) }
            assertTrue("open() must not report a state after stop()", states.isEmpty())
        } finally {
            parentScope.cancel()
        }
    }
}
