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
import android.os.Looper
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

/**
 * Reproduces the generation window `250e6bf` still had: a transport has been constructed and its
 * `open()` is in flight when a second generation starts (a mode switch, a radio off/on cycle, or a
 * switch that lands before the transport has taken any BLE resource). The new generation replaces
 * `openingPublisher`; the old job's `finally { stopIfStillOwned(candidate) }` then fails the
 * identity check, so the old transport is never stopped and a late `open()` succeeds into a live
 * GATT server nobody owns.
 *
 * The publisher class itself is the recorded stand-in used by [BridgeServiceActionsTest], but its
 * second generation `open()`/`stop()` delegate to a **real** [BridgeServer] whose Bluetooth
 * manager/adapter are fakes. That keeps the decisive question on production code: can a transport
 * be opened after the generation that owned it was replaced?
 *
 * Determinism: each generation's `open()` is parked on a one-shot latch. The test blocks the first
 * generation, performs the replacement, waits until the replacement transport has been constructed
 * (its `open()` entry is latched too, and it cannot run any further), and only then releases the
 * old `open()`. Every ordering the assertions depend on is therefore latched, not sampled; the only
 * production scheduling detail not reproduced is the exact instruction at which the replacement
 * job would have been between construction and the IO hop.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class BridgeServiceInFlightPublisherTest {
    private lateinit var app: Application

    /** Fixture the second generation delegates `open()`/`stop()` to; fresh for every test. */
    private lateinit var server: BridgeServer
    private lateinit var fixture: GattFixture

    private lateinit var firstOpenEntered: CountDownLatch
    private lateinit var firstOpenRelease: CountDownLatch
    private lateinit var laterOpenEntered: CountDownLatch
    private lateinit var laterOpenRelease: CountDownLatch

    private val openCalls = AtomicInteger()
    private val openResults = CopyOnWriteArrayList<Boolean>()
    private val order = CopyOnWriteArrayList<String>()
    private val stopCalls = AtomicInteger()
    private val bleAttachCalls = AtomicInteger()
    private val cxrAttachCalls = AtomicInteger()

    /**
     * When true the first generation's `open()` delegates to the real [BridgeServer] after the
     * latch; otherwise it reports a late success like a CXR link that connects after the switch.
     */
    private var firstOpenReachesTheServer = false

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        BridgeService.setHudVisible(true)
        BridgeService.setLinkMode(app, GlassesLinkMode.ANDROID_BLE)

        fixture = GattFixture()
        server = BridgeServer(fixture.context)

        firstOpenEntered = CountDownLatch(1)
        firstOpenRelease = CountDownLatch(1)
        laterOpenEntered = CountDownLatch(1)
        laterOpenRelease = CountDownLatch(1)

        mockkConstructor(NativeBleBridgePublisher::class, RokidCxrBridgePublisher::class)
        coEvery { anyConstructed<NativeBleBridgePublisher>().open() } coAnswers {
            val call = openCalls.incrementAndGet()
            order += "open:$call:entered"
            if (call == 1) {
                firstOpenEntered.countDown()
                firstOpenRelease.await()
                val result = if (firstOpenReachesTheServer) server.open() else true
                openResults += result
                order += "open:$call:returned:$result"
                result
            } else {
                // The replacement transport must be fully constructed before the old generation
                // is released; parking its open() here also keeps it from publishing or stopping
                // inside an assertion window.
                laterOpenEntered.countDown()
                laterOpenRelease.await()
                order += "open:$call:returned:false"
                false
            }
        }
        every { anyConstructed<NativeBleBridgePublisher>().attachSource(any(), any()) } answers {
            bleAttachCalls.incrementAndGet()
            order += "attach"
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

        coEvery { anyConstructed<RokidCxrBridgePublisher>().open() } coAnswers {
            laterOpenEntered.countDown()
            laterOpenRelease.await()
            false
        }
        every { anyConstructed<RokidCxrBridgePublisher>().attachSource(any(), any()) } answers {
            cxrAttachCalls.incrementAndGet()
            order += "attach-cxr"
        }
        every { anyConstructed<RokidCxrBridgePublisher>().stop() } answers {
            stopCalls.incrementAndGet()
            order += "stop-cxr"
        }
        every { anyConstructed<RokidCxrBridgePublisher>().setLowLatency(any()) } just Runs
    }

    @After
    fun tearDown() {
        firstOpenRelease.countDown()
        laterOpenRelease.countDown()
        unmockkAll()
    }

    /**
     * (a) A mode switch while the old `open()` is blocked. The old `open()` reports success after
     * the switch, like CXR connecting after the phone went back to BLE: the replacement generation
     * must have stopped exactly that transport once, and it must never have been published.
     */
    @Test
    fun aLateSuccessfulOpenAfterAModeSwitchIsStoppedOnceAndNeverPublished() {
        val service = newService()
        var oldJob: Job? = null
        var newJob: Job? = null
        try {
            service.onStartCommand(Intent(BridgeService.ACTION_START), 0, 1)
            assertTrue("the first transport never entered open()", firstOpenEntered.await(10, TimeUnit.SECONDS))
            oldJob = openJob(service)
            assertEquals(1, openCalls.get())

            switchToCxr(service)
            newJob = openJob(service)
            assertTrue(
                "the replacement transport was never built",
                laterOpenEntered.await(10, TimeUnit.SECONDS),
            )

            assertEquals(
                "the in-flight transport was not stopped when the generation was replaced",
                1,
                stopCalls.get(),
            )
            assertEquals(0, bleAttachCalls.get())
            assertNull("the in-flight transport became the publisher", publisher(service))

            firstOpenRelease.countDown()
            awaitCompletion(oldJob)

            assertEquals("the old open() did not report its late success", listOf(true), openResults.toList())
            assertEquals("the stale transport was stopped more than once", 1, stopCalls.get())
            assertEquals("the stale transport was published", 0, bleAttachCalls.get())
            assertNull("the stale transport became the publisher", publisher(service))
            assertEquals(
                "the stale transport was stopped after the replacement was built: $order",
                1,
                stopCalls.get(),
            )
        } finally {
            cleanup(service, oldJob, newJob)
        }
    }

    /**
     * (b) The radio goes down and comes back while the old `open()` is blocked. RELEASE_PUBLISHER
     * must stop the in-flight transport; REOPEN_PUBLISHER then builds the replacement, and the old
     * late `open()` must not reopen anything or take the ownership slot back.
     */
    @Test
    fun aLateSuccessfulOpenAcrossABluetoothRestartIsStoppedOnceAndNeverPublished() {
        val service = newService()
        var oldJob: Job? = null
        var newJob: Job? = null
        try {
            service.onStartCommand(Intent(BridgeService.ACTION_START), 0, 1)
            assertTrue("the first transport never entered open()", firstOpenEntered.await(10, TimeUnit.SECONDS))
            oldJob = openJob(service)

            broadcastBluetoothState(BluetoothAdapter.STATE_TURNING_OFF)
            assertEquals("the radio going down did not stop the in-flight transport", 1, stopCalls.get())
            assertEquals(BridgeState.DEGRADED, BridgeService.state.value)

            broadcastBluetoothState(BluetoothAdapter.STATE_ON)
            newJob = openJob(service)
            assertTrue(
                "the replacement transport was never built",
                laterOpenEntered.await(10, TimeUnit.SECONDS),
            )

            firstOpenRelease.countDown()
            awaitCompletion(oldJob)

            assertEquals("the old open() did not report its late success", listOf(true), openResults.toList())
            assertEquals("the stale transport was stopped more than once", 1, stopCalls.get())
            assertEquals("the stale transport was published", 0, bleAttachCalls.get())
            assertNull("the stale transport became the publisher", publisher(service))
        } finally {
            cleanup(service, oldJob, newJob)
        }
    }

    /**
     * (c) The generation is replaced while the old job's `open()` has not taken any BLE resource
     * yet. The stop must land first, so the late `open()` is refused by the terminal stop and the
     * real [BridgeServer] never registers a GATT server or starts advertising.
     */
    @Test
    fun aSwitchBeforeTheInFlightTransportStartsOpeningLeavesNoGattServer() {
        firstOpenReachesTheServer = true
        val service = newService()
        var oldJob: Job? = null
        var newJob: Job? = null
        try {
            service.onStartCommand(Intent(BridgeService.ACTION_START), 0, 1)
            assertTrue("the first transport never entered open()", firstOpenEntered.await(10, TimeUnit.SECONDS))
            oldJob = openJob(service)
            assertEquals(0, fixture.openGattServerCalls.get())

            switchToCxr(service)
            newJob = openJob(service)
            assertTrue(
                "the replacement transport was never built",
                laterOpenEntered.await(10, TimeUnit.SECONDS),
            )
            assertEquals(
                "the switch did not stop the transport before it started opening",
                1,
                stopCalls.get(),
            )

            firstOpenRelease.countDown()
            awaitCompletion(oldJob)

            assertEquals("the stopped transport still opened", listOf(false), openResults.toList())
            assertEquals("the GATT server was opened after the switch", 0, fixture.openGattServerCalls.get())
            assertTrue("the Bluetooth stack was touched: ${fixture.events}", fixture.events.isEmpty())
            assertEquals("the stale transport was published", 0, bleAttachCalls.get())
            assertEquals("the stale transport was stopped more than once", 1, stopCalls.get())
            assertNull("the stale transport became the publisher", publisher(service))
        } finally {
            cleanup(service, oldJob, newJob)
        }
    }

    private fun switchToCxr(service: BridgeService) {
        service.onStartCommand(
            Intent(BridgeService.ACTION_SET_LINK_MODE)
                .putExtra(BridgeService.EXTRA_LINK_MODE, GlassesLinkMode.ROKID_CXR.name),
            0,
            1,
        )
        assertEquals(GlassesLinkMode.ROKID_CXR, BridgeService.linkMode.value)
    }

    private fun broadcastBluetoothState(state: Int) {
        app.sendBroadcast(
            Intent(BluetoothAdapter.ACTION_STATE_CHANGED).putExtra(BluetoothAdapter.EXTRA_STATE, state),
        )
        shadowOf(Looper.getMainLooper()).idle()
    }

    /**
     * Releases every gate, destroys the service and waits for all jobs to finish **before** the
     * constructor mocks are torn down: a job touching a publisher after `unmockkAll()` is exactly
     * the `MockKException: Bad constructor mock handler` victim r3 fixed.
     */
    private fun cleanup(service: BridgeService, vararg jobs: Job?) {
        firstOpenRelease.countDown()
        laterOpenRelease.countDown()
        val live = jobs.filterNotNull() + listOfNotNull(openJobOrNull(service))
        service.onDestroy()
        live.distinct().forEach { awaitCompletion(it) }
        unmockkAll()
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

    private fun openJob(service: BridgeService): Job = openJobOrNull(service)!!

    private fun openJobOrNull(service: BridgeService): Job? =
        BridgeService::class.java.getDeclaredField("openJob")
            .apply { isAccessible = true }
            .get(service) as Job?

    private fun publisher(service: BridgeService): BridgePublisher? =
        BridgeService::class.java.getDeclaredField("publisher")
            .apply { isAccessible = true }
            .get(service) as BridgePublisher?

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
                events += "openGattServer"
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
}
