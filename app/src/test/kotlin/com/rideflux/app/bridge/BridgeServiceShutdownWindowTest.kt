/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.app.bridge

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.Intent
import com.rideflux.data.bridge.BridgeServer
import com.rideflux.domain.repository.ScooterRepository
import com.rideflux.domain.repository.WheelRepository
import com.rideflux.domain.settings.AppSettings
import com.rideflux.domain.settings.SettingsRepository
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.slot
import io.mockk.unmockkAll
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

/**
 * Reproduces the shutdown window `aa06ac1` left open: the open job has already entered
 * `BridgePublisher.open()` (the `Dispatchers.IO` hop is running) but the transport itself has not
 * opened yet; `onDestroy()` claims and stops the transport first, and only then does the transport's
 * `open()` execute.
 *
 * The publisher is the recorded stand-in used by [BridgeServiceActionsTest], but its `open()` and
 * `stop()` delegate to a **real** [BridgeServer] whose Bluetooth manager/adapter are fakes. That
 * keeps the question under test on production code: does a stopped [BridgeServer] still register a
 * GATT server and advertise?
 *
 * The stop-before-open order is forced with latches. The production scheduler interleaving
 * (construction / dispatch) itself cannot be steered from a test, so the repeated test below is a
 * regression stress test, not a proof of the interleaving.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class BridgeServiceShutdownWindowTest {
    private lateinit var app: Application

    /** Fixture the mocked publisher opens/stops; reassigned for every service under test. */
    private lateinit var server: BridgeServer
    private lateinit var entered: CountDownLatch
    private lateinit var release: CountDownLatch
    private lateinit var openReturned: CountDownLatch
    private val order = CopyOnWriteArrayList<String>()
    private val openResults = CopyOnWriteArrayList<Boolean>()
    private val stopCalls = AtomicInteger()
    private val attachCalls = AtomicInteger()

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        BridgeService.setHudVisible(true)
        BridgeService.setLinkMode(app, GlassesLinkMode.ANDROID_BLE)
        mockkConstructor(NativeBleBridgePublisher::class)
        coEvery { anyConstructed<NativeBleBridgePublisher>().open() } coAnswers {
            order += "open-entered"
            entered.countDown()
            release.await()
            val result = server.open()
            openResults += result
            order += "open-returned"
            openReturned.countDown()
            result
        }
        every { anyConstructed<NativeBleBridgePublisher>().attachSource(any(), any()) } answers {
            attachCalls.incrementAndGet()
        }
        every { anyConstructed<NativeBleBridgePublisher>().stop() } answers {
            stopCalls.incrementAndGet()
            order += "stop"
            server.stop()
        }
        every { anyConstructed<NativeBleBridgePublisher>().setLowLatency(any()) } just Runs
        every { anyConstructed<NativeBleBridgePublisher>().approvePeer(any()) } returns true
        every { anyConstructed<NativeBleBridgePublisher>().rejectPeer(any()) } returns true
        every { anyConstructed<NativeBleBridgePublisher>().dropUnapprovedPeers() } just Runs
    }

    @After
    fun tearDown() {
        if (::release.isInitialized) release.countDown()
        unmockkAll()
    }

    @Test
    fun shutdownBeforeTheTransportStartsOpeningLeavesNoGattServer() {
        val fixture = GattFixture()
        prepareIteration(fixture)
        val service = newService()
        try {
            service.onStartCommand(Intent(BridgeService.ACTION_START), 0, 1)
            assertTrue("the in-flight publisher's open() was never entered", entered.await(10, TimeUnit.SECONDS))
            assertEquals(listOf("open-entered"), order.toList())
            assertEquals("the transport must not start opening before shutdown", 0, fixture.openGattServerCalls.get())

            val job = openJob(service)
            service.onDestroy()
            // onDestroy() claimed and stopped the transport whose open() is about to run.
            assertEquals(listOf("open-entered", "stop"), order.toList())
            assertEquals(1, stopCalls.get())
            assertEquals(0, fixture.openGattServerCalls.get())

            release.countDown()
            assertTrue("the late open() never returned", openReturned.await(10, TimeUnit.SECONDS))
            awaitCompletion(job)

            assertFalse(
                "BridgeServer.open() registered a GATT server after stop(): the transport reopened",
                openResults.single(),
            )
            assertEquals("the GATT server was opened after shutdown", 0, fixture.openGattServerCalls.get())
            assertTrue("the Bluetooth stack was touched after shutdown: ${fixture.events}", fixture.events.isEmpty())
            assertEquals("the source was attached after shutdown", 0, attachCalls.get())
            assertEquals(listOf("open-entered", "stop", "open-returned"), order.toList())
        } finally {
            release.countDown()
            service.onDestroy()
        }
    }

    /**
     * Repetition stress test for the same stop-before-transport-open order. Every iteration uses a
     * fresh service and a fresh real [BridgeServer] fake; the order is latched, so this is not a
     * claim about how the production scheduler interleaves the construction and the IO hop.
     */
    @Test
    fun repeatedShutdownBeforeTheTransportStartsOpeningNeverLeavesItOpen() {
        repeat(REPETITIONS) { iteration ->
            val fixture = GattFixture()
            prepareIteration(fixture)
            val service = newService()
            try {
                service.onStartCommand(Intent(BridgeService.ACTION_START), 0, 1)
                assertTrue(
                    "iteration $iteration: the publisher's open() was never entered",
                    entered.await(10, TimeUnit.SECONDS),
                )
                val job = openJob(service)
                service.onDestroy()
                release.countDown()
                assertTrue(
                    "iteration $iteration: the late open() never returned",
                    openReturned.await(10, TimeUnit.SECONDS),
                )
                awaitCompletion(job)

                assertFalse(
                    "iteration $iteration: BridgeServer.open() reopened the transport after stop()",
                    openResults.single(),
                )
                assertEquals(
                    "iteration $iteration: the GATT server was opened after shutdown",
                    0,
                    fixture.openGattServerCalls.get(),
                )
                assertTrue(
                    "iteration $iteration: the Bluetooth stack was touched after shutdown: ${fixture.events}",
                    fixture.events.isEmpty(),
                )
                assertEquals(
                    "iteration $iteration: the source was attached after shutdown",
                    0,
                    attachCalls.get(),
                )
                assertEquals("iteration $iteration: stop count", 1, stopCalls.get())
            } finally {
                release.countDown()
                service.onDestroy()
            }
        }
    }

    private fun prepareIteration(fixture: GattFixture) {
        server = BridgeServer(fixture.context)
        entered = CountDownLatch(1)
        release = CountDownLatch(1)
        openReturned = CountDownLatch(1)
        order.clear()
        openResults.clear()
        stopCalls.set(0)
        attachCalls.set(0)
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

    private fun openJob(service: BridgeService): Job =
        BridgeService::class.java.getDeclaredField("openJob")
            .apply { isAccessible = true }
            .get(service) as Job

    private fun awaitCompletion(job: Job, timeoutMs: Long = 10_000) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!job.isCompleted && System.currentTimeMillis() < end) Thread.sleep(10)
        assertTrue("the open job did not finish", job.isCompleted)
    }

    /** Fake Bluetooth stack behind a real [BridgeServer]. */
    private class GattFixture {
        val context = mockk<Context>()
        val manager = mockk<BluetoothManager>()
        val adapter = mockk<BluetoothAdapter>()
        val advertiser = mockk<BluetoothLeAdvertiser>(relaxed = true)
        val gatt = mockk<BluetoothGattServer>(relaxed = true)
        val events = CopyOnWriteArrayList<String>()
        val openGattServerCalls = AtomicInteger()
        private val callbackSlot = slot<BluetoothGattServerCallback>()
        private val serviceSlot = slot<BluetoothGattService>()

        init {
            every { context.getSystemService(Context.BLUETOOTH_SERVICE) } returns manager
            every { manager.openGattServer(context, capture(callbackSlot)) } answers {
                openGattServerCalls.incrementAndGet()
                gatt
            }
            every { manager.adapter } returns adapter
            every { adapter.isMultipleAdvertisementSupported } returns true
            every { adapter.bluetoothLeAdvertiser } returns advertiser
            every { gatt.addService(capture(serviceSlot)) } answers {
                events += "addService"
                callbackSlot.captured.onServiceAdded(BluetoothGatt.GATT_SUCCESS, serviceSlot.captured)
                true
            }
            every {
                advertiser.startAdvertising(
                    any<AdvertiseSettings>(),
                    any<AdvertiseData>(),
                    any<AdvertiseCallback>(),
                )
            } answers {
                events += "advertise"
            }
        }
    }

    private companion object {
        const val REPETITIONS = 10
    }
}
