/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.data.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.util.Log
import com.rideflux.domain.connection.ConnectionState
import com.rideflux.domain.connection.WheelConnection
import com.rideflux.domain.repository.DiscoveredWheel
import com.rideflux.domain.repository.WheelRepository
import com.rideflux.domain.wheel.WheelFamily
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Production [WheelRepository] backed by the Android platform BLE APIs.
 *
 * * [scan] — runs an unfiltered BLE scan and emits a deduplicated list
 *   of the advertisers that resolve to a known [WheelFamily], by
 *   advertised name first and service UUIDs second (see
 *   [WheelCodecFactoryImpl.inferFromAdvertisement]). Devices that
 *   resolve to no family are dropped in-process. Controller-side
 *   ScanFilters are deliberately not used: they can only match the
 *   advertising PDU, which several wheel families (notably Inmotion
 *   legacy) populate with a name and no service UUID at all.
 *
 * * [connect] — returns a shared [WheelConnection] per MAC address.
 *   A reference count tracks live users; the connection is closed
 *   and evicted from [activeConnections] once the last user calls
 *   [WheelConnection.close]. Callers get the same object back on
 *   every call for the same address, so multiple feature modules can
 *   safely observe the same telemetry stream.
 *
 * ### Permissions
 * The caller (typically `:app`) is responsible for granting
 * `BLUETOOTH_SCAN`, `BLUETOOTH_CONNECT` and, on API 30 and earlier,
 * `ACCESS_FINE_LOCATION` before invoking either [scan] or [connect].
 */
@SuppressLint("MissingPermission")
class WheelRepositoryImpl private constructor(
    private val context: Context?,
    private val rootScope: CoroutineScope,
    private val codecFactory: BleWheelCodecFactory,
    private val connectionFactory: ((String, WheelFamily?, CoroutineScope) -> WheelConnectionImpl)?,
    /**
     * Persisted per-vehicle family hint, read synchronously before a connect.
     * This is a hint only: the discovered GATT table still decides. It exists
     * so a process restart does not forget the rider's explicit brand choice
     * (the old in-memory `manualFamilies` map could not survive one).
     */
    private val savedFamilyHints: (String) -> WheelFamily?,
    /**
     * Receive-path diagnostic sink handed to every connection this repository
     * opens. `:app` wires it to the on-device diagnostic ring log, so the report
     * a rider exports from Settings says whether a silent wheel sent bytes at
     * all. Default is a no-op so tests and other callers need no sink.
     */
    private val onRxDiagnostics: (String) -> Unit = {},
) : WheelRepository {
    /** Production constructor: optional persisted hint, no test connection factory. */
    constructor(
        context: Context,
        rootScope: CoroutineScope,
        codecFactory: BleWheelCodecFactory = WheelCodecFactoryImpl(),
        savedFamilyHints: (String) -> WheelFamily? = { null },
        onRxDiagnostics: (String) -> Unit = {},
    ) : this(context, rootScope, codecFactory, null, savedFamilyHints, onRxDiagnostics)

    /**
     * Test seam. Kept as a separate overload with the factory last so
     * `WheelRepositoryImpl(context, scope, factory) { ... }` continues to bind
     * its trailing lambda to the connection factory.
     */
    constructor(
        context: Context,
        rootScope: CoroutineScope,
        codecFactory: BleWheelCodecFactory = WheelCodecFactoryImpl(),
        connectionFactory: (String, WheelFamily?, CoroutineScope) -> WheelConnectionImpl,
    ) : this(context, rootScope, codecFactory, connectionFactory, { null })

    internal constructor(
        rootScope: CoroutineScope,
        connectionFactory: (String, WheelFamily?, CoroutineScope) -> WheelConnectionImpl,
    ) : this(null, rootScope, WheelCodecFactoryImpl(), connectionFactory, { null })

    internal constructor(
        rootScope: CoroutineScope,
        savedFamilyHints: (String) -> WheelFamily?,
        connectionFactory: (String, WheelFamily?, CoroutineScope) -> WheelConnectionImpl,
    ) : this(null, rootScope, WheelCodecFactoryImpl(), connectionFactory, savedFamilyHints)

    internal constructor(
        context: Context,
        rootScope: CoroutineScope,
        savedFamilyHints: (String) -> WheelFamily?,
        connectionFactory: (String, WheelFamily?, CoroutineScope) -> WheelConnectionImpl,
    ) : this(context, rootScope, WheelCodecFactoryImpl(), connectionFactory, savedFamilyHints)

    // Deferred until first use (scan/connect run off the main thread) so
    // the binder call to BluetoothManagerService never stalls composition.
    private val adapter: BluetoothAdapter? by lazy {
        (context?.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    }

    // ---- Active connection book-keeping --------------------------------

    private data class Entry(
        val connection: WheelConnectionImpl,
        val scopeJob: Job,
        var refCount: Int,
        /**
         * Manual family requested when this entry was built, or `null` for a
         * discovery-only session.
         *
         * [WheelConnectionImpl.resolvedFamily] stays `null` until the final
         * codec is bound, so it cannot distinguish "not bound yet" from
         * "bound to another family". The request is what a second connect()
         * must compare against: an in-flight binding for the same family is
         * one session, not a contradiction to tear down.
         */
        val requestedFamily: WheelFamily?,
        /**
         * Non-null once teardown has begun, completing when the GATT
         * link is actually gone.
         *
         * The entry stays in [entries] for the whole of teardown so a
         * concurrent connect() for the same MAC cannot slip past and
         * call connectGatt() while the previous session is still
         * disconnecting — Android allows only one active GATT client
         * connection per app per remote device, and the stale one can
         * tear down the new link.
         */
        var closing: CompletableDeferred<Unit>? = null,
    )

    private val entries = ConcurrentHashMap<String, Entry>()
    private val connectMutex = Mutex()
    private val lastSeenNames = ConcurrentHashMap<String, String>()
    private val lastSeenServiceUuids = ConcurrentHashMap<String, Set<String>>()

    /**
     * Brand the rider picked by hand for a device whose advertisement does not
     * identify it. Advertisement inference never guesses between G, K, V and N1
     * for an unrecognised FFE0 name, so without this the rider would be asked
     * again on every scan.
     */

    /** Single decision point shared by scanning, transport binding and codec choice. */
    private val sessionResolver = WheelSessionResolver(codecFactory)

    private val _active = MutableStateFlow<Map<String, WheelConnection>>(emptyMap())

    override fun activeConnections(): Flow<Map<String, WheelConnection>> =
        _active.asStateFlow()

    // ---- Scan ----------------------------------------------------------

    override fun scan(): Flow<List<DiscoveredWheel>> = callbackFlow<List<DiscoveredWheel>> {
        val scanner = adapter?.bluetoothLeScanner
            ?: run {
                Log.e(TAG, "no BluetoothLeScanner — adapter null or Bluetooth off")
                close(IOException("Bluetooth LE scanner unavailable (adapter off?)"))
                return@callbackFlow
            }

        val seen = linkedMapOf<String, DiscoveredWheel>()
        // Advertisement facts accumulated per address across packets.
        // A BLE device splits its payload between the advertisement and
        // the scan response, and Android surfaces whichever arrived —
        // so the name and the service UUIDs routinely reach us in
        // *different* callbacks, each with the other field null. Keeping
        // only the latest packet's view would flip a wheel in and out of
        // the list as the two packet types alternate.
        val names = mutableMapOf<String, String>()
        val serviceUuids = mutableMapOf<String, MutableSet<String>>()
        /** Addresses already reported as unrecognised, so the log stays readable. */
        val seenUnmatched = mutableSetOf<String>()

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                handle(result)
            }
            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach(::handle)
            }
            override fun onScanFailed(errorCode: Int) {
                // errorCode 1 = ALREADY_STARTED, 2 = APPLICATION_REGISTRATION_FAILED,
                // 3 = INTERNAL_ERROR, 4 = FEATURE_UNSUPPORTED, 5 = OUT_OF_HARDWARE_RESOURCES,
                // 6 = SCANNING_TOO_FREQUENTLY.
                Log.e(TAG, "BLE scan failed: errorCode=$errorCode")
                close(IOException("BLE scan failed: errorCode=$errorCode"))
            }

            private fun handle(result: ScanResult) {
                val address = result.device?.address ?: return
                result.scanRecord?.serviceUuids
                    ?.map { it.uuid.toString() }
                    ?.let { serviceUuids.getOrPut(address) { mutableSetOf() }.addAll(it) }
                val name = (result.scanRecord?.deviceName ?: result.device.name)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.also { names[address] = it }
                    ?: names[address]
                val uuidStrings: Set<String> = serviceUuids[address] ?: emptySet()
                name?.let { lastSeenNames[address] = it }
                if (uuidStrings.isNotEmpty()) {
                    lastSeenServiceUuids[address] = uuidStrings
                }
                val family = sessionResolver.advertisementHint(
                    SessionHints(
                        manualFamily = savedFamilyHints(address),
                        advertisedName = name,
                        advertisedServices = uuidStrings,
                    ),
                )
                if (family == null) {
                    val hasRelevantService = uuidStrings.any(::isRelevantWheelServiceUuid)
                    val shouldSurfaceUnclassified = name != null || hasRelevantService
                    if (shouldSurfaceUnclassified) {
                        val wheel = DiscoveredWheel(
                            address = address,
                            displayName = name,
                            rssi = result.rssi,
                            family = null,
                        )
                        val prior = seen[address]
                        val identityUnchanged = prior != null &&
                            prior.displayName == wheel.displayName &&
                            prior.family == wheel.family
                        seen[address] = wheel
                        if (identityUnchanged) return
                        if (prior == null) {
                            Log.i(
                                TAG,
                                "discovered unclassified $address name=${wheel.displayName} " +
                                    "rssi=${result.rssi} services=$uuidStrings",
                            )
                        }
                        trySend(seen.values.toList())
                        return
                    }
                    // Not a wheel we can decode. Logged (once the name is
                    // known) rather than silently dropped: when a wheel
                    // fails to appear in the list this line is the whole
                    // diagnosis — it prints exactly what the board put on
                    // the air, so a missing model can be added to
                    // WheelNameClassifier from a logcat capture.
                    if (name != null && seenUnmatched.add(address)) {
                        Log.d(TAG, "ignoring $address name=$name services=$uuidStrings")
                    }
                    return
                }
                val wheel = DiscoveredWheel(
                    address = address,
                    displayName = name,
                    rssi = result.rssi,
                    family = family,
                )
                // Dedupe on stable identity only. DiscoveredWheel is a
                // data class that includes rssi, and in
                // SCAN_MODE_LOW_LATENCY the RSSI changes on nearly every
                // advertisement — comparing whole values meant the guard
                // almost never fired and the full list was rebuilt and
                // re-emitted per scan result, flooding collectors and
                // defeating the trailing distinctUntilChanged().
                val prior = seen[address]
                val identityUnchanged = prior != null &&
                    prior.displayName == wheel.displayName &&
                    prior.family == wheel.family
                // Keep the latest RSSI regardless, so a later emission
                // (triggered by some other device) carries fresh signal.
                seen[address] = wheel
                if (identityUnchanged) return
                if (prior == null) {
                    Log.i(
                        TAG,
                        "discovered $address name=${wheel.displayName} " +
                            "family=$family rssi=${result.rssi} services=$uuidStrings",
                    )
                }
                trySend(seen.values.toList())
            }
        }

        try {
            // Deliberately unfiltered (null filters), with the wheel/
            // not-a-wheel decision made in handle() above.
            //
            // The previous implementation passed one
            // ScanFilter.setServiceUuid() per entry of
            // GattUuids.ALL_PRIMARY_SERVICES. That filter is evaluated
            // by the Bluetooth controller against the advertising PDU,
            // so it only ever matched boards that spend some of their 31
            // advertising bytes on a service UUID — and Inmotion legacy
            // boards (V5 / V8 / V10) spend theirs on the local name
            // instead. Their FFE0/FFE5 services exist only in the GATT
            // table, which is not readable until after connecting, so
            // the filter dropped every such wheel before onScanResult
            // and they could never be selected.
            //
            // Cost of dropping the filter: the callback now sees every
            // advertiser in range, so handle() must stay cheap (it is:
            // map lookups plus a regex). Note that Android blocks
            // unfiltered scans while the screen is off — acceptable
            // because scan() is only collected by the foreground
            // scanner screen; the background BridgeService reconnects by
            // MAC through connect() and never scans.
            scanner.startScan(/* filters = */ null, settings, cb)
            // Logged at INFO on purpose: "the wheel is not in the list"
            // is ambiguous between "the scan never ran" and "the scan
            // ran and the wheel never advertised", and only the app can
            // tell those apart. This line plus the stop line below
            // bracket the window in which the absence is meaningful.
            Log.i(TAG, "BLE scan started (unfiltered)")
        } catch (t: Throwable) {
            Log.e(TAG, "startScan threw: ${t.message}", t)
            close(t); return@callbackFlow
        }
        awaitClose {
            try { scanner.stopScan(cb) } catch (_: Throwable) { /* best-effort */ }
            Log.i(
                TAG,
                "BLE scan stopped; matched=${seen.size} ignored=${seenUnmatched.size}",
            )
        }
    }.distinctUntilChanged()

    // ---- Connect -------------------------------------------------------

    override suspend fun connect(
        address: String,
        expectedFamily: WheelFamily?,
    ): WheelConnection {
        // The explicit family is scoped to this connect call. There is no
        // process-local override cache: Auto/deletion must be able to retire
        // an earlier explicit choice, and the persisted profile is the only
        // pre-connect hint that survives it.
        while (true) {
            // Work that must happen outside the global lock, decided
            // while holding it.
            var pendingTeardown: Entry? = null
            var awaitTeardown: CompletableDeferred<Unit>? = null

            val handle: WheelConnection? = connectMutex.withLock {
                val existing = entries[address]
                when {
                    existing == null -> newEntryLocked(address, expectedFamily)

                    // Teardown for this MAC is already in flight: wait
                    // for the GATT link to be gone, then re-evaluate.
                    existing.closing != null -> {
                        awaitTeardown = existing.closing
                        null
                    }

                    // Reusing a terminally-Failed connection would hand
                    // the caller a dead handle that never recovers, and
                    // the dead entry would sit in activeConnections()
                    // until someone happened to close it. Evict and
                    // rebuild instead.
                    //
                    // The same applies when expectedFamily differs from the
                    // family the existing connection was built for (or from
                    // the family it has already resolved): it was built with
                    // the wrong codec (e.g. guessed G when the rider
                    // explicitly selected V or K) and must not be reused.
                    // A `null` resolvedFamily only means the final binding is
                    // still in flight; the request is compared instead so two
                    // rapid connects for the same family share one session.
                    existing.connection.state.value is ConnectionState.Failed ||
                        (expectedFamily != null && existing.requestedFamily != expectedFamily) ||
                        (expectedFamily != null &&
                            existing.connection.resolvedFamily?.let { it != expectedFamily } == true) -> {
                        val done = CompletableDeferred<Unit>()
                        existing.closing = done
                        awaitTeardown = done
                        pendingTeardown = existing
                        null
                    }

                    else -> {
                        existing.refCount++
                        SharedWheelConnection(address, existing.connection)
                    }
                }
            }

            if (handle != null) return handle
            pendingTeardown?.let { tearDown(address, it) }
            awaitTeardown?.await()
        }
    }

    /** Build and register a fresh entry. Caller must hold [connectMutex]. */
    private fun newEntryLocked(
        address: String,
        expectedFamily: WheelFamily?,
    ): WheelConnection {
        val entryJob = SupervisorJob(parent = rootScope.coroutineContext[Job])
        val entryScope = rootScope + entryJob
        val conn = try {
            connectionFactory?.invoke(address, expectedFamily, entryScope)
                ?: createPlatformConnection(address, expectedFamily, entryScope)
        } catch (error: Throwable) {
            entryJob.cancel()
            throw error
        }
        entries[address] = Entry(conn, entryJob, refCount = 1, requestedFamily = expectedFamily)
        publishActive()
        entryScope.launch { conn.start() }
        return SharedWheelConnection(address, conn)
    }

    private fun createPlatformConnection(
        address: String,
        expectedFamily: WheelFamily?,
        entryScope: CoroutineScope,
    ): WheelConnectionImpl {
        val adapter = adapter ?: throw IOException("Bluetooth adapter unavailable")
        val device = try {
            adapter.getRemoteDevice(address)
        } catch (t: Throwable) {
            throw IOException("invalid MAC $address", t)
        }

        val hints = SessionHints(
            manualFamily = expectedFamily,
            savedFamily = if (expectedFamily == null) savedFamilyHints(address) else null,
            advertisedName = lastSeenNames[address],
            advertisedServices = lastSeenServiceUuids[address].orEmpty(),
        )
        // Provisional only: the discovered table decides. A null family is
        // allowed here — the session fails with UNKNOWN_FAMILY after discovery
        // rather than guessing G and decoding another family's bytes.
        val provisional = sessionResolver.provisional(hints)
        val initialTopology = provisional.topology ?: GattTopology.SINGLE_CHAR
        val initialCodec = provisional.family?.let { codecFactory.forFamilyWithAddress(it, address) }
        if (provisional.family == null) {
            Log.i(TAG, "device $address has no pre-connect family hint; discovery will decide")
        }

        val transport = AndroidBleTransport(
            context = checkNotNull(context),
            device = device,
            topology = initialTopology,
            resolveSession = { snapshot -> sessionResolver.resolve(hints, snapshot) },
        )
        return WheelConnectionImpl(
            transport = transport,
            codec = initialCodec,
            scope = entryScope,
            codecForResolution = { resolution ->
                val family = requireNotNull(resolution.family) { "usable resolution without family" }
                codecFactory.forFamilyWithAddress(family, address)
            },
            onRxDiagnostics = onRxDiagnostics,
        )
    }

    /**
     * Close the connection, cancel its scope and only then drop the
     * entry, completing [Entry.closing] so waiters can proceed.
     *
     * [entry] must already be marked closing.
     */
    private suspend fun tearDown(address: String, entry: Entry) {
        // NonCancellable: a cancelled caller must not abandon a
        // half-torn-down entry — the closing latch would never complete
        // and every future connect() for this MAC would hang.
        withContext(NonCancellable) {
            try {
                entry.connection.close()
            } catch (_: Throwable) {
                // best-effort; the scope cancel below still runs
            }
            entry.scopeJob.cancel()
            connectMutex.withLock {
                // Only remove our own entry: a waiter that already
                // rebuilt one for this address must not be evicted.
                if (entries[address] === entry) {
                    entries.remove(address)
                    publishActive()
                }
            }
            entry.closing?.complete(Unit)
        }
    }

    private fun publishActive() {
        _active.value = entries.mapValues { it.value.connection as WheelConnection }
    }

    /**
     * Wrapper returned by [connect] that decrements the ref-count
     * when a caller closes its handle. The real teardown of the
     * transport + codec scope only runs when the last holder lets go.
     */
    private inner class SharedWheelConnection(
        private val address: String,
        private val delegate: WheelConnectionImpl,
    ) : WheelConnection by delegate {

        private val released = java.util.concurrent.atomic.AtomicBoolean(false)

        override suspend fun close() {
            // NonCancellable around the whole critical section: close()
            // is typically invoked from scope-cleanup coroutines that
            // are themselves being cancelled. Without this, withLock
            // throws CancellationException before the refCount
            // decrement, nobody retries, and the entry (transport, live
            // GATT link, entryScope, plus a stale row in
            // activeConnections()) leaks indefinitely.
            withContext(NonCancellable) {
                var entryToTearDown: Entry? = null
                connectMutex.withLock {
                    if (!released.compareAndSet(false, true)) {
                        return@withLock
                    }
                    val entry = entries[address] ?: return@withLock
                    // A failed session may already have been replaced for this MAC.
                    // Releasing an old handle must never decrement its successor.
                    if (entry.connection !== delegate) return@withLock
                    entry.refCount -= 1
                    if (entry.refCount <= 0 && entry.closing == null) {
                        // Mark closing but LEAVE the entry in the map:
                        // it is only removed once the GATT link is
                        // really gone, so a concurrent connect() for
                        // this MAC waits instead of opening a second
                        // session against a still-disconnecting link.
                        entry.closing = CompletableDeferred()
                        entryToTearDown = entry
                    }
                }
                // Teardown runs outside the global lock so a slow GATT
                // disconnect cannot stall connect() for unrelated
                // addresses.
                entryToTearDown?.let { tearDown(address, it) }
            }
        }
    }

    private companion object {
        const val TAG = "RideFlux/BLE"
        const val BASE_UUID_SUFFIX = "-0000-1000-8000-00805f9b34fb"

        fun isRelevantWheelServiceUuid(raw: String): Boolean {
            val normalized = raw.trim().removePrefix("0x").removePrefix("0X").lowercase(Locale.ROOT)
            val canonical = when (normalized.length) {
                4 -> "0000$normalized$BASE_UUID_SUFFIX"
                8 -> "$normalized$BASE_UUID_SUFFIX"
                else -> normalized
            }
            return canonical == GattUuids.SERVICE_FFE0.toString() ||
                canonical == GattUuids.SERVICE_FFE5.toString() ||
                canonical == GattUuids.SERVICE_NUS.toString()
        }
    }
}
