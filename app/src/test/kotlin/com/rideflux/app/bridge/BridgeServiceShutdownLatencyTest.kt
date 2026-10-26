/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.app.bridge

import android.app.Application
import android.content.Intent
import com.rideflux.data.bridge.BridgeServer
import com.rideflux.domain.repository.ScooterRepository
import com.rideflux.domain.repository.WheelRepository
import com.rideflux.domain.settings.AppSettings
import com.rideflux.domain.settings.SettingsRepository
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.unmockkAll
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

/**
 * Measures what `onDestroy()` costs on the calling (main) thread while the open job holds
 * `openLifecycleLock` inside publisher construction and then the service stops the claimed
 * transport:
 *
 *  * the publisher constructor is slowed to 500 ms via `BridgePairingStore.readOrCreate` (the one
 *    external call inside `NativeBleBridgePublisher`'s constructor), which makes `onDestroy()`
 *    block on the lifecycle lock for that long;
 *  * `BridgeServer.stop()` is slowed to 500 ms, which adds its cost after the lock is released.
 *
 * This is a timing measurement, not a deterministic test; the bound is deliberately loose.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class BridgeServiceShutdownLatencyTest {
    private lateinit var app: Application
    private lateinit var service: BridgeService
    private val constructionStarted = CountDownLatch(1)
    private val constructionFinishedNanos = AtomicLong()
    private val serverStopCalls = AtomicInteger()

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        mockkConstructor(BridgeServer::class)
        every { anyConstructed<BridgeServer>().open() } returns true
        every { anyConstructed<BridgeServer>().attachSource(any(), any()) } just Runs
        every { anyConstructed<BridgeServer>().stop() } answers {
            serverStopCalls.incrementAndGet()
            Thread.sleep(FAKE_STOP_MILLIS)
        }
        every { anyConstructed<BridgeServer>().setAdvertiseMode(any()) } returns true
        every { anyConstructed<BridgeServer>().approvePeer(any<String>()) } returns true
        every { anyConstructed<BridgeServer>().rejectPeer(any<String>()) } returns true
        every { anyConstructed<BridgeServer>().dropUnapprovedSubscribers() } returns 0

        // The real NativeBleBridgePublisher constructor runs (no constructor mock); only the
        // BridgeServer it builds and the pairing-store read are faked.
        mockkObject(BridgePairingStore)
        every { BridgePairingStore.readOrCreate(any()) } answers {
            constructionStarted.countDown()
            Thread.sleep(FAKE_CONSTRUCTION_MILLIS)
            constructionFinishedNanos.set(System.nanoTime())
            TOKEN
        }
        BridgeService.setHudVisible(true)
        BridgeService.setLinkMode(app, GlassesLinkMode.ANDROID_BLE)
        service = newService()
    }

    @After
    fun tearDown() {
        if (::service.isInitialized) runCatching { service.onDestroy() }
        unmockkAll()
    }

    @Test
    fun onDestroyWaitsForConstructionAndStopWithoutExceedingTheirCost() {
        service.onStartCommand(Intent(BridgeService.ACTION_START), 0, 1)
        assertTrue("publisher construction never began", constructionStarted.await(10, TimeUnit.SECONDS))

        val startedAt = System.nanoTime()
        service.onDestroy()
        val totalMillis = (System.nanoTime() - startedAt) / 1_000_000

        val lockWaitMillis = (constructionFinishedNanos.get() - startedAt) / 1_000_000
        val stopMillis = totalMillis - lockWaitMillis
        println(
            "onDestroy latency with fake 500 ms construction + 500 ms stop: " +
                "total=${totalMillis}ms lockWait=${lockWaitMillis}ms stop=${stopMillis}ms",
        )

        assertTrue(
            "onDestroy did not wait for the in-flight constructor (lockWait=${lockWaitMillis}ms)",
            lockWaitMillis in 300..3_000,
        )
        assertTrue("BridgeServer.stop() was not part of onDestroy (stop=${stopMillis}ms)", stopMillis >= 300)
        assertTrue("onDestroy exceeded both 500 ms fakes by a wide margin: total=${totalMillis}ms", totalMillis < 5_000)
        assertEquals("the claimed publisher must be stopped exactly once", 1, serverStopCalls.get())
    }

    private fun newService(): BridgeService {
        val created = BridgeService()
        // Hilt's generated base class injects on onCreate(); there is no Hilt graph in this
        // test, so mark it done and provide the dependencies by hand.
        created.javaClass.superclass.getDeclaredField("injected")
            .apply { isAccessible = true }
            .setBoolean(created, true)
        created.wheelRepository = mockk<WheelRepository>()
        created.scooterRepository = mockk<ScooterRepository>()
        created.settingsRepository = mockk<SettingsRepository>().also {
            every { it.settings } returns MutableStateFlow(AppSettings())
        }
        ServiceController.of(created, null).create()
        return created
    }

    private companion object {
        const val FAKE_CONSTRUCTION_MILLIS = 500L
        const val FAKE_STOP_MILLIS = 500L
        val TOKEN = ByteArray(8) { (it + 1).toByte() }
    }
}
