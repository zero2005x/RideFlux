/*
 * Copyright (C) 2026 RideFlux project contributors.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.rideflux.domain.settings.AlertThresholds
import com.rideflux.domain.settings.AppSettings
import com.rideflux.domain.settings.HudLayoutProfile
import com.rideflux.domain.settings.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

private val Context.rideFluxSettings by preferencesDataStore(name = "rideflux_settings")

class DataStoreSettingsRepository internal constructor(
    private val dataStore: DataStore<Preferences>,
    scope: CoroutineScope,
    private val diagnostics: DataStoreReadDiagnostics = DataStoreReadDiagnostics.Logcat,
) : SettingsRepository {
    constructor(
        context: Context,
        scope: CoroutineScope,
    ) : this(context.applicationContext.rideFluxSettings, scope)

    override val settings: StateFlow<AppSettings> = dataStore.data
        .retryTransientDataStoreReads(STORE_NAME, diagnostics)
        .map(::toSettings)
        .stateIn(scope, SharingStarted.Eagerly, AppSettings())

    override suspend fun current(): AppSettings =
        dataStore.readPreferencesWithRetry(
            STORE_NAME,
            diagnostics,
            fallback = { toSettings(emptyPreferences()) },
            decode = ::toSettings,
        )

    override suspend fun updateSettings(settings: AppSettings) {
        dataStore.editWithWarmRead { p ->
            p[Keys.HUD_PROFILES] = encodeProfiles(settings.hudProfiles)
            p[Keys.SPEED_LIMIT] = settings.alertThresholds.speedLimitKmh
            p[Keys.TEMP_LIMIT] = settings.alertThresholds.temperatureLimitC
            p[Keys.LOW_BATTERY] = settings.alertThresholds.lowBatteryPercent
            p[Keys.PWM_ALERT] = settings.alertThresholds.pwmAlertPercent
            p[Keys.ALERTS_ENABLED] = settings.alertThresholds.enabled
            p[Keys.USE_METRIC] = settings.useMetric
            p[Keys.KEEP_SCREEN_ON] = settings.keepScreenOnDashboard
            p[Keys.BRIDGE_AUTOSTART] = settings.bridgeAutostart
            p[Keys.BRIDGE_STANDBY_LOW_LATENCY] = settings.bridgeStandbyAdvertiseLowLatency
            val mac = settings.hudPeerMac?.trim()?.uppercase()?.takeIf(String::isNotEmpty)
            if (mac != null) {
                p[Keys.HUD_PEER_MAC] = mac
            } else {
                p.remove(Keys.HUD_PEER_MAC)
            }
            val ringKey = settings.ringKeyCode
            if (ringKey != null) {
                p[Keys.RING_KEY_CODE] = ringKey
            } else {
                p.remove(Keys.RING_KEY_CODE)
            }
            p[Keys.HUD_MIRROR_HORIZONTALLY] = settings.hudMirrorHorizontally
            val preferredMac = settings.preferredGlassesMac?.trim()?.uppercase()?.takeIf(String::isNotEmpty)
            if (preferredMac != null) {
                p[Keys.PREFERRED_GLASSES_MAC] = preferredMac
            } else {
                p.remove(Keys.PREFERRED_GLASSES_MAC)
            }
        }
    }

    override suspend fun setSpeedLimitKmh(value: Float) = setFloat(Keys.SPEED_LIMIT, value, 1f..150f)
    override suspend fun setTemperatureLimitC(value: Float) = setFloat(Keys.TEMP_LIMIT, value, 20f..150f)
    override suspend fun setLowBatteryPercent(value: Float) = setFloat(Keys.LOW_BATTERY, value, 1f..99f)
    override suspend fun setPwmAlertPercent(value: Float) = setFloat(Keys.PWM_ALERT, value, 1f..100f)
    override suspend fun setAlertsEnabled(value: Boolean) = setBoolean(Keys.ALERTS_ENABLED, value)
    override suspend fun setUseMetric(value: Boolean) = setBoolean(Keys.USE_METRIC, value)
    override suspend fun setKeepScreenOnDashboard(value: Boolean) = setBoolean(Keys.KEEP_SCREEN_ON, value)
    override suspend fun setBridgeAutostart(value: Boolean) = setBoolean(Keys.BRIDGE_AUTOSTART, value)
    override suspend fun setBridgeStandbyAdvertiseLowLatency(value: Boolean) =
        setBoolean(Keys.BRIDGE_STANDBY_LOW_LATENCY, value)

    override suspend fun setHudPeerMac(value: String?) {
        dataStore.editWithWarmRead { preferences ->
            val normalised = value?.trim()?.uppercase()?.takeIf(String::isNotEmpty)
            if (normalised == null) preferences.remove(Keys.HUD_PEER_MAC)
            else preferences[Keys.HUD_PEER_MAC] = normalised
        }
    }

    override suspend fun setRingKeyCode(value: Int?) {
        dataStore.editWithWarmRead { preferences ->
            if (value == null) preferences.remove(Keys.RING_KEY_CODE)
            else preferences[Keys.RING_KEY_CODE] = value
        }
    }

    override suspend fun setHudMirrorHorizontally(value: Boolean) =
        setBoolean(Keys.HUD_MIRROR_HORIZONTALLY, value)

    override suspend fun setHudProfile(id: String, profile: HudLayoutProfile) {
        require(id.matches(Regex("[A-Za-z0-9_-]{1,64}")))
        dataStore.editWithWarmRead { p ->
            val profiles = decodeProfiles(p[Keys.HUD_PROFILES]).toMutableMap()
            profiles[id] = profile.normalized()
            p[Keys.HUD_PROFILES] = encodeProfiles(profiles)
        }
    }

    override suspend fun setPreferredGlassesMac(value: String?) {
        dataStore.editWithWarmRead { preferences ->
            val normalised = value?.trim()?.uppercase()?.takeIf(String::isNotEmpty)
            if (normalised == null) preferences.remove(Keys.PREFERRED_GLASSES_MAC)
            else preferences[Keys.PREFERRED_GLASSES_MAC] = normalised
        }
    }

    private suspend fun setFloat(key: Preferences.Key<Float>, value: Float, range: ClosedFloatingPointRange<Float>) {
        require(value.isFinite() && value in range) { "$value is outside $range" }
        dataStore.editWithWarmRead { it[key] = value }
    }

    private suspend fun setBoolean(key: Preferences.Key<Boolean>, value: Boolean) {
        dataStore.editWithWarmRead { it[key] = value }
    }

    private fun toSettings(p: Preferences) = AppSettings(
        hudProfiles = decodeProfiles(p[Keys.HUD_PROFILES]),
        alertThresholds = AlertThresholds(
            speedLimitKmh = p[Keys.SPEED_LIMIT] ?: 45f,
            temperatureLimitC = p[Keys.TEMP_LIMIT] ?: 80f,
            lowBatteryPercent = p[Keys.LOW_BATTERY] ?: 25f,
            pwmAlertPercent = p[Keys.PWM_ALERT] ?: 90f,
            enabled = p[Keys.ALERTS_ENABLED] ?: true,
        ),
        useMetric = p[Keys.USE_METRIC] ?: true,
        keepScreenOnDashboard = p[Keys.KEEP_SCREEN_ON] ?: true,
        bridgeAutostart = p[Keys.BRIDGE_AUTOSTART] ?: false,
        bridgeStandbyAdvertiseLowLatency = p[Keys.BRIDGE_STANDBY_LOW_LATENCY] ?: false,
        hudPeerMac = p[Keys.HUD_PEER_MAC],
        ringKeyCode = p[Keys.RING_KEY_CODE],
        hudMirrorHorizontally = p[Keys.HUD_MIRROR_HORIZONTALLY] ?: false,
        preferredGlassesMac = p[Keys.PREFERRED_GLASSES_MAC],
    )

    private companion object {
        const val STORE_NAME = "settings"
    }

    private object Keys {
        val HUD_PROFILES = stringPreferencesKey("hud_profiles")
        val SPEED_LIMIT = floatPreferencesKey("speed_limit_kmh")
        val TEMP_LIMIT = floatPreferencesKey("temp_limit_c")
        val LOW_BATTERY = floatPreferencesKey("low_battery_percent")
        val PWM_ALERT = floatPreferencesKey("pwm_alert_percent")
        val ALERTS_ENABLED = booleanPreferencesKey("alerts_enabled")
        val USE_METRIC = booleanPreferencesKey("use_metric")
        val KEEP_SCREEN_ON = booleanPreferencesKey("keep_screen_on_dashboard")
        val BRIDGE_AUTOSTART = booleanPreferencesKey("bridge_autostart")
        val BRIDGE_STANDBY_LOW_LATENCY = booleanPreferencesKey("bridge_standby_advertise_low_latency")
        val HUD_PEER_MAC = stringPreferencesKey("hud_peer_mac")
        val RING_KEY_CODE = intPreferencesKey("ring_key_code")
        val HUD_MIRROR_HORIZONTALLY = booleanPreferencesKey("hud_mirror_horizontally")
        val PREFERRED_GLASSES_MAC = stringPreferencesKey("preferred_glasses_mac")
    }

    private fun encodeProfiles(profiles: Map<String, HudLayoutProfile>): String =
        profiles.toSortedMap().entries.joinToString("\n") { (id, profile) -> "$id:${profile.normalized().toCsv()}" }

    private fun decodeProfiles(raw: String?): Map<String, HudLayoutProfile> =
        raw.orEmpty().lineSequence().mapNotNull { line ->
            val id = line.substringBefore(':')
            val profile = HudLayoutProfile.fromCsv(line.substringAfter(':', ""))
            if (id.matches(Regex("[A-Za-z0-9_-]{1,64}")) && profile != null) id to profile else null
        }.toMap()
}
