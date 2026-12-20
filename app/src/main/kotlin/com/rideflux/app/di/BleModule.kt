/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.app.di

import android.content.Context
import android.util.Log
import com.rideflux.data.ble.BleWheelCodecFactory
import com.rideflux.data.ble.WheelCodecFactoryImpl
import com.rideflux.data.ble.WheelRepositoryImpl
import com.rideflux.data.ble.ScooterRepositoryImpl
import com.rideflux.data.bridge.DiagnosticLogs
import com.rideflux.protocol.repository.PlevRepositoryImpl
import com.rideflux.domain.bond.BondStore
import com.rideflux.domain.garage.VehicleProfileStore
import com.rideflux.domain.garage.normalizeVehicleAddress
import com.rideflux.domain.codec.WheelCodecFactory
import com.rideflux.domain.repository.WheelRepository
import com.rideflux.domain.repository.PlevRepository
import com.rideflux.domain.repository.ScooterRepository
import com.rideflux.domain.wheel.BegodeProfileStore
import com.rideflux.domain.wheel.WheelBatteryPackStore
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import javax.inject.Qualifier
import javax.inject.Singleton

/**
 * Qualifier for the single process-wide [CoroutineScope] that long-lived
 * repositories (e.g. [WheelRepository]) use to host their own jobs.
 *
 * Unlike `viewModelScope` or an activity-scoped [CoroutineScope], this
 * scope outlives configuration changes and navigation. It is cancelled
 * only when the application process is torn down.
 */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class ApplicationScope

/**
 * Hilt DI module wiring the BLE data layer to the rest of the app.
 *
 * * [ApplicationScope] → a [SupervisorJob]-backed `CoroutineScope` on
 *   [Dispatchers.Default] with a [CoroutineExceptionHandler] that logs
 *   uncaught exceptions. `SupervisorJob` only prevents a child failure
 *   from cancelling siblings/parent — it does not swallow exceptions —
 *   so the handler ensures a misbehaving repository coroutine cannot
 *   crash the process unnoticed.
 * * [WheelCodecFactory] → [WheelCodecFactoryImpl] from `:data:ble`.
 * * [WheelRepository] → [WheelRepositoryImpl] from `:data:ble`,
 *   constructed with the Android [Context] and the application scope.
 *
 * All bindings are `@Singleton` because a) BLE hardware allows only
 * one active GATT client per process, and b) we want every
 * `WheelConnection` consumer to share the same ref-counted repository
 * instance.
 */
@Module
@InstallIn(SingletonComponent::class)
object BleModule {

    @Provides
    @Singleton
    @ApplicationScope
    fun provideApplicationScope(): CoroutineScope =
        CoroutineScope(
            SupervisorJob() +
                Dispatchers.IO +
                CoroutineExceptionHandler { _, throwable ->
                    Log.e("BleModule", "Uncaught exception in application scope", throwable)
                },
        )

    @Provides
    @Singleton
    fun provideWheelCodecFactoryImpl(
        packs: WheelBatteryPackStore,
        profiles: BegodeProfileStore = BegodeProfileStore.empty(),
    ): WheelCodecFactoryImpl =
        WheelCodecFactoryImpl(
            // The signature table is still non-discriminating for FFE0/FFE1 (the
            // folded evidence supports no more), so this logs which signatures
            // tied every time the resolver falls back. Without it, a wheel that
            // is mis-typed by the UUID path leaves no trace in a bug report.
            onAmbiguousDetection = { detection ->
                Log.i(
                    "BleModule",
                    "GATT signatures did not decide the family " +
                        "(candidates=${detection.candidates.ifEmpty { listOf("none") }}); " +
                        "falling back to the name/UUID inference",
                )
            },
            begodeProfileFor = { address -> profiles.profileFor(address) },
            seriesCellsFor = { address -> packs.seriesCells.value[WheelBatteryPackStore.key(address)] },
        )

    @Provides
    @Singleton
    fun bindWheelCodecFactory(impl: WheelCodecFactoryImpl): WheelCodecFactory = impl

    @Provides
    @Singleton
    fun bindBleWheelCodecFactory(impl: WheelCodecFactoryImpl): BleWheelCodecFactory = impl

    @Provides
    @Singleton
    fun provideWheelRepository(
        @ApplicationContext context: Context,
        @ApplicationScope scope: CoroutineScope,
        codecFactory: BleWheelCodecFactory,
        vehicleProfiles: VehicleProfileStore,
    ): WheelRepository =
        WheelRepositoryImpl(
            context = context,
            rootScope = scope,
            codecFactory = codecFactory,
            savedFamilyHints = { address ->
                vehicleProfiles.familyHints.value[normalizeVehicleAddress(address)]
            },
            // A wheel that connects but shows nothing is only diagnosable after
            // the fact if the receive counters are already on disk. This lands in
            // the ring log the rider exports from Settings; the line is built by
            // WheelRxDiagnostics.toLogLine and carries no address, token or key.
            onRxDiagnostics = { line -> DiagnosticLogs.record("wheel-rx", line) },
        )

    @Provides
    @Singleton
    fun provideScooterRepository(
        @ApplicationContext context: Context,
        @ApplicationScope scope: CoroutineScope,
        bondStore: BondStore,
    ): ScooterRepository = ScooterRepositoryImpl(context, scope, bondStore)

    @Provides
    @Singleton
    fun providePlevRepository(wheels: WheelRepository, scooters: ScooterRepository): PlevRepository =
        PlevRepositoryImpl(wheels, scooters)
}
