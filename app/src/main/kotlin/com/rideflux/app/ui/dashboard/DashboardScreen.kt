/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.app.ui.dashboard

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Campaign
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.core.content.ContextCompat
import com.rideflux.app.R
import com.rideflux.app.ui.dashboard.components.RideFluxColors
import com.rideflux.app.ui.dashboard.pages.BatteryPackUi
import com.rideflux.app.ui.dashboard.pages.BegodeProfileUi
import com.rideflux.app.ui.dashboard.pages.BmsPage
import com.rideflux.app.ui.dashboard.pages.EventsPage
import com.rideflux.app.ui.dashboard.pages.GraphPage
import com.rideflux.app.ui.dashboard.pages.MainGaugePage
import com.rideflux.app.ui.dashboard.pages.MapPage
import com.rideflux.app.ui.dashboard.pages.ParametersPage
import com.rideflux.app.ui.dashboard.pages.TripsPage
import com.rideflux.app.recording.RecordingService
import com.rideflux.app.recording.RecordingUiState
import com.rideflux.domain.alert.ThresholdAlert
import com.rideflux.domain.command.BlockedReason
import com.rideflux.domain.command.supportsAnyCriticalControl
import com.rideflux.domain.connection.ConnectionState
import com.rideflux.domain.connection.MiRegistrationState
import com.rideflux.domain.device.PlevCategory
import com.rideflux.domain.telemetry.RideMode
import com.rideflux.domain.telemetry.WheelAlert
import com.rideflux.domain.vehicle.VehicleReadiness
import com.rideflux.domain.vehicle.VehicleReadiness.AwaitingUserAction.UserAction
import com.rideflux.domain.wheel.BegodeProtocolProfile
import com.rideflux.domain.wheel.WheelBatteryPackStore
import com.rideflux.domain.wheel.WheelFamily
import kotlinx.coroutines.delay
import kotlin.math.roundToInt
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Stateful entry point wired to Hilt. Pulls everything off the
 * ViewModel and hands it to the stateless [DashboardScreen].
 */
@Composable
fun DashboardRoute(
    onNavigateUp: () -> Unit,
    onNavigateToHud: () -> Unit,
    onOpenTrip: (Long) -> Unit,
    viewModel: DashboardViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val history by viewModel.history.collectAsStateWithLifecycle()
    val alertLog by viewModel.alertLog.collectAsStateWithLifecycle()
    val activeAlert by viewModel.activeAlert.collectAsStateWithLifecycle()
    val recordingState by RecordingService.state.collectAsStateWithLifecycle()
    val batteryPackCells by viewModel.batteryPackCells.collectAsStateWithLifecycle()
    val begodeProfile by viewModel.begodeProfile.collectAsStateWithLifecycle()
    // Begode frames carry only a voltage, so the rider has to say how many cells the pack has.
    val family = viewModel.expectedFamily ?: uiState.identity?.family
    val asksForBatteryPack = family == WheelFamily.G || family == WheelFamily.GX

    val context = androidx.compose.ui.platform.LocalContext.current
    var locationPermissionGranted by remember {
        mutableStateOf(RecordingService.hasLocationPermission(context))
    }
    val locationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result -> locationPermissionGranted = result[Manifest.permission.ACCESS_FINE_LOCATION] == true }
    LaunchedEffect(Unit) {
        if (!locationPermissionGranted) {
            locationPermissionLauncher.launch(arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            ))
        }
    }
    val bridgedMac by com.rideflux.app.bridge.BridgeService.activeMac
        .collectAsStateWithLifecycle()
    val bridgeServiceState by com.rideflux.app.bridge.BridgeService.state
        .collectAsStateWithLifecycle()
    val bridgeActive = bridgedMac == viewModel.address
    val startBridge = {
        com.rideflux.app.bridge.BridgeService.start(
            context = context,
            mac = viewModel.address,
            family = viewModel.expectedFamily,
            category = viewModel.deviceCategory,
        )
    }
    val advertisePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) startBridge()
    }

    DashboardScreen(
        uiState = uiState,
        history = history,
        events = alertLog,
        activeAlert = activeAlert,
        recordingState = recordingState,
        locationPermissionGranted = locationPermissionGranted,
        bridgeActive = bridgeActive,
        bridgeAvailable = bridgeServiceState != com.rideflux.app.bridge.BridgeState.STOPPED,
        onNavigateUp = onNavigateUp,
        onNavigateToHud = onNavigateToHud,
        onOpenTrip = onOpenTrip,
        onStopRecording = { RecordingService.stop(context) },
        onToggleBridge = {
            if (bridgeActive) {
                com.rideflux.app.bridge.BridgeService.clearTarget(context)
            } else {
                val needsAdvertisePermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.BLUETOOTH_ADVERTISE,
                    ) != PackageManager.PERMISSION_GRANTED
                if (needsAdvertisePermission) {
                    advertisePermissionLauncher.launch(Manifest.permission.BLUETOOTH_ADVERTISE)
                } else {
                    startBridge()
                }
            }
        },
        onSetHeadlight = viewModel::setHeadlight,
        onSetPedalsMode = viewModel::setPedalsMode,
        onBeep = viewModel::beep,
        onPowerOff = viewModel::powerOff,
        onCalibrate = viewModel::calibrate,
        onSetMaxSpeedKmh = viewModel::setMaxSpeedKmh,
        onLock = viewModel::onLockClicked,
        onUnlock = viewModel::onUnlockClicked,
        onMiRegistrationConsent = viewModel::onMiRegistrationConsent,
        asksForBatteryPack = asksForBatteryPack,
        batteryPackCells = batteryPackCells,
        onSetBatteryPack = viewModel::setBatteryPackCells,
        begodeProfile = begodeProfile,
        onSetBegodeProfile = viewModel::setBegodeProfile,
    )
}

/**
 * Top-level pages exposed by the dashboard pager. Order is the
 * swipe order; [titleRes] renders above the page indicator.
 */
private enum class DashboardPage(@androidx.annotation.StringRes val titleRes: Int) {
    Main(R.string.page_dashboard),
    Graph(R.string.page_graph),
    Parameters(R.string.page_parameters),
    Bms(R.string.page_battery),
    Trips(R.string.page_trips),
    Events(R.string.page_events),
    Map(R.string.page_map),
}

/**
 * Stateless dashboard. Wraps a [HorizontalPager] of seven pages
 * with a Wheellog-style top toolbar (live HH:mm:ss clock, vehicle
 * model, HUD link) and a coloured page indicator at the bottom.
 *
 * Page 1 (Main) also hosts the wheel-control card (headlight,
 * pedals mode, beep, safety-guarded actions) so riders don't have
 * to hunt for it during use.
 */
@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun DashboardScreen(
    uiState: DashboardUiState,
    history: List<TelemetrySample>,
    events: List<TimedAlert>,
    activeAlert: DashboardAlert?,
    recordingState: RecordingUiState = RecordingUiState(),
    locationPermissionGranted: Boolean = false,
    bridgeActive: Boolean = false,
    bridgeAvailable: Boolean = false,
    onNavigateUp: () -> Unit,
    onNavigateToHud: () -> Unit = {},
    onOpenTrip: (Long) -> Unit = {},
    onStopRecording: () -> Unit = {},
    onToggleBridge: () -> Unit = {},
    onSetHeadlight: (Boolean) -> Unit = {},
    onSetPedalsMode: (Int) -> Unit = {},
    onBeep: () -> Unit = {},
    onPowerOff: () -> Unit = {},
    onCalibrate: () -> Unit = {},
    onSetMaxSpeedKmh: (Float) -> Unit = {},
    onLock: () -> Unit = {},
    onUnlock: () -> Unit = {},
    onMiRegistrationConsent: (Boolean) -> Unit = {},
    asksForBatteryPack: Boolean = false,
    batteryPackCells: Int? = null,
    onSetBatteryPack: (Int) -> Unit = {},
    begodeProfile: BegodeProtocolProfile = BegodeProtocolProfile.UNKNOWN,
    onSetBegodeProfile: (BegodeProtocolProfile) -> Unit = {},
) {
    val localView = LocalView.current
    DisposableEffect(uiState.keepScreenOnDashboard) {
        val previous = localView.keepScreenOn
        localView.keepScreenOn = uiState.keepScreenOnDashboard
        onDispose { localView.keepScreenOn = previous }
    }
    val pagerState = rememberPagerState(pageCount = { DashboardPage.values().size })
    val currentPage by remember {
        derivedStateOf { DashboardPage.values()[pagerState.currentPage] }
    }
    val clock by produceClockState()

    var showPowerOffDialog by remember { mutableStateOf(false) }
    var showCalibrateDialog by remember { mutableStateOf(false) }
    var showSpeedLimitDialog by remember { mutableStateOf(false) }
    var showBatteryPackDialog by remember { mutableStateOf(false) }
    var showBegodeProfileDialog by remember { mutableStateOf(false) }

    val isMoving = (uiState.speedKmh ?: 0f) > 0f
    val actionsPermitted = isVehicleActionPermitted(uiState.connectionState, uiState.speedKmh)

    if (showPowerOffDialog) {
        AlertDialog(
            onDismissRequest = { showPowerOffDialog = false },
            title = { Text(stringResource(R.string.dialog_power_off_title)) },
            text = { Text(stringResource(R.string.dialog_power_off_warning)) },
            confirmButton = {
                Button(
                    onClick = {
                        showPowerOffDialog = false
                        onPowerOff()
                    },
                    enabled = actionsPermitted,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Text(stringResource(R.string.dialog_power_off_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showPowerOffDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    if (showCalibrateDialog) {
        AlertDialog(
            onDismissRequest = { showCalibrateDialog = false },
            title = { Text(stringResource(R.string.dialog_calibrate_title)) },
            text = { Text(stringResource(R.string.dialog_calibrate_warning)) },
            confirmButton = {
                Button(
                    onClick = {
                        showCalibrateDialog = false
                        onCalibrate()
                    },
                    enabled = actionsPermitted,
                ) {
                    Text(stringResource(R.string.dialog_calibrate_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showCalibrateDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    if (showBatteryPackDialog) {
        val volt = stringResource(R.string.unit_volt)
        AlertDialog(
            onDismissRequest = { showBatteryPackDialog = false },
            title = { Text(stringResource(R.string.battery_pack_dialog_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.battery_pack_dialog_body))
                    WheelBatteryPackStore.SUPPORTED_SERIES_CELLS.forEach { cells ->
                        FilterChip(
                            selected = cells == batteryPackCells,
                            onClick = {
                                showBatteryPackDialog = false
                                onSetBatteryPack(cells)
                            },
                            label = {
                                // A fully charged lithium cell is 4.2 V: 16S = 67.2 V, 20S = 84 V.
                                Text("${cells}S · ${"%.1f".format(Locale.US, cells * 4.2)} $volt")
                            },
                        )
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showBatteryPackDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    if (showBegodeProfileDialog) {
        AlertDialog(
            onDismissRequest = { showBegodeProfileDialog = false },
            title = { Text(stringResource(R.string.begode_profile_dialog_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.begode_profile_dialog_body))
                    BegodeProtocolProfile.entries.forEach { profile ->
                        FilterChip(
                            selected = profile == begodeProfile,
                            onClick = {
                                showBegodeProfileDialog = false
                                onSetBegodeProfile(profile)
                            },
                            label = { Text(begodeProfileLabel(profile)) },
                        )
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showBegodeProfileDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    if (showSpeedLimitDialog) {
        var selectedKmh by remember { mutableFloatStateOf(uiState.maxSpeedKmh ?: 25f) }
        AlertDialog(
            onDismissRequest = { showSpeedLimitDialog = false },
            title = { Text(stringResource(R.string.dialog_speed_limit_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.dialog_speed_limit_warning))
                    Text(
                        text = stringResource(R.string.dialog_speed_limit_label, selectedKmh.roundToInt()),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Slider(
                        value = selectedKmh,
                        onValueChange = { selectedKmh = it },
                        valueRange = 10f..70f,
                        steps = 59,
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showSpeedLimitDialog = false
                        onSetMaxSpeedKmh(selectedKmh)
                    },
                    enabled = actionsPermitted,
                ) {
                    Text(stringResource(R.string.dialog_speed_limit_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showSpeedLimitDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    if (uiState.readiness == VehicleReadiness.AwaitingUserAction(UserAction.REGISTRATION)) {
        AlertDialog(
            onDismissRequest = { onMiRegistrationConsent(false) },
            title = { Text(stringResource(R.string.mi_registration_dialog_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(R.string.mi_registration_dialog_warning_stationary),
                        color = MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        stringResource(R.string.mi_registration_dialog_disclaimer_speed),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Text(
                        stringResource(R.string.mi_registration_dialog_warning_token_invalidation),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        stringResource(R.string.mi_registration_dialog_recommend_import),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(stringResource(R.string.mi_registration_dialog_instructions))
                }
            },
            confirmButton = {
                TextButton(onClick = { onMiRegistrationConsent(true) }) {
                    Text(stringResource(R.string.mi_registration_dialog_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { onMiRegistrationConsent(false) }) {
                    Text(stringResource(R.string.mi_registration_dialog_cancel))
                }
            },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = clock,
                            style = MaterialTheme.typography.titleLarge,
                            color = RideFluxColors.Cyan,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = uiState.deviceModel ?: uiState.identity?.modelName
                                ?: uiState.identity?.address
                                ?: stringResource(currentPage.titleRes),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onNavigateUp) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.action_back),
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                },
                actions = {
                    ConnectionDot(state = uiState.connectionState)
                    Spacer(Modifier.width(8.dp))
                    // Assigns/clears *this wheel* as the bridge's
                    // relay target. It does not start or stop the
                    // bridge itself — that switch lives on the
                    // scanner screen — so it is disabled while the
                    // service is stopped rather than silently doing
                    // nothing, which is what made the two controls
                    // read as the same thing.
                    // A BMS is read while stopped and never owns the glasses.
                    val bridgeSelectable = bridgeAvailable && uiState.deviceCategory != PlevCategory.BMS
                    IconButton(
                        onClick = onToggleBridge,
                        enabled = bridgeSelectable,
                        modifier = Modifier.testTag("dashboard_bridge_toggle"),
                    ) {
                        Icon(
                            imageVector = if (bridgeActive)
                                Icons.Filled.CastConnected
                            else
                                Icons.Filled.Cast,
                            contentDescription = stringResource(
                                if (bridgeActive) R.string.dashboard_bridge_remove
                                else R.string.dashboard_bridge_send,
                            ),
                            tint = when {
                                !bridgeSelectable -> RideFluxColors.Mute
                                bridgeActive -> RideFluxColors.Neon
                                else -> MaterialTheme.colorScheme.primary
                            },
                        )
                    }
                    IconButton(onClick = onNavigateToHud) {
                        Icon(
                            Icons.Filled.Tv,
                            contentDescription = stringResource(R.string.dashboard_open_ar_hud),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    titleContentColor = MaterialTheme.colorScheme.onSurface,
                ),
            )
        },
        bottomBar = {
            PageIndicator(
                pageCount = DashboardPage.values().size,
                selected = pagerState.currentPage,
                label = stringResource(currentPage.titleRes),
            )
        },
        containerColor = MaterialTheme.colorScheme.background,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            ReadinessBanner(uiState)
            AlertBanner(
                alert = activeAlert,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize(),
            ) { pageIndex ->
                when (DashboardPage.values()[pageIndex]) {
                    DashboardPage.Main -> Column(modifier = Modifier.fillMaxSize()) {
                        MainGaugePage(
                            state = uiState,
                            modifier = Modifier.weight(1f, fill = false),
                            batteryPack = if (asksForBatteryPack) {
                                BatteryPackUi(batteryPackCells) { showBatteryPackDialog = true }
                            } else {
                                null
                            },
                            begodeProfile = if (asksForBatteryPack) {
                                BegodeProfileUi(
                                    profile = begodeProfile,
                                    label = begodeProfileLabel(begodeProfile),
                                ) { showBegodeProfileDialog = true }
                            } else {
                                null
                            },
                        )
                        if (uiState.deviceCategory == PlevCategory.SCOOTER) {
                            uiState.commandFailure?.let { failure ->
                                Text(
                                    text = commandFailureText(failure),
                                    modifier = Modifier
                                        .padding(horizontal = 16.dp, vertical = 4.dp)
                                        .testTag("dashboard_command_failure"),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                            Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                val enabled = isScooterLockActionEnabled(uiState)
                                Button(onClick = onLock, enabled = enabled, modifier = Modifier.weight(1f)) {
                                    Text("Lock")
                                }
                                OutlinedButton(onClick = onUnlock, enabled = enabled,
                                    modifier = Modifier.weight(1f)) { Text("Unlock") }
                            }
                        } else if (uiState.deviceCategory == PlevCategory.WHEEL) ControlsCard(
                            headlightOn = uiState.headlightOn,
                            rideMode = uiState.rideMode,
                            capabilities = uiState.capabilities,
                            support = uiState.support,
                            commandFailure = uiState.commandFailure,
                            headlightPending = uiState.headlightPending,
                            enabled = uiState.connectionState == ConnectionState.Ready,
                            actionsPermitted = actionsPermitted,
                            isMoving = isMoving,
                            onSetHeadlight = onSetHeadlight,
                            onSetPedalsMode = onSetPedalsMode,
                            onBeep = onBeep,
                            onOpenPowerOff = { showPowerOffDialog = true },
                            onOpenCalibrate = { showCalibrateDialog = true },
                            onOpenSpeedLimit = { showSpeedLimitDialog = true },
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                    }
                    DashboardPage.Graph -> GraphPage(history = history, useMetric = uiState.useMetric)
                    DashboardPage.Parameters -> ParametersPage(state = uiState)
                    DashboardPage.Bms -> BmsPage(state = uiState)
                    DashboardPage.Trips -> TripsPage(
                        state = uiState,
                        recordingState = recordingState,
                        onStopRecording = onStopRecording,
                        onOpenTrip = onOpenTrip,
                    )
                    DashboardPage.Events -> EventsPage(events = events)
                    DashboardPage.Map -> MapPage(
                        samples = recordingState.samples,
                        locationPermissionGranted = locationPermissionGranted,
                    )
                }
            }
        }
    }
}

@Composable
private fun begodeProfileLabel(profile: BegodeProtocolProfile): String = when (profile) {
    BegodeProtocolProfile.UNKNOWN -> stringResource(R.string.begode_profile_unknown)
    BegodeProtocolProfile.A2_CAPTURED -> stringResource(R.string.begode_profile_a2)
    BegodeProtocolProfile.LEGACY_DOCUMENTED -> stringResource(R.string.begode_profile_legacy)
}

// ---------------------------------------------------------------------
// Top-bar / chrome composables
// ---------------------------------------------------------------------

@Composable
private fun produceClockState(): androidx.compose.runtime.State<String> {
    val state = remember { mutableStateOf(currentClockString()) }
    LaunchedEffect(Unit) {
        while (true) {
            state.value = currentClockString()
            delay(500L)
        }
    }
    return state
}

private val CLOCK_FORMAT = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
private fun currentClockString(): String = CLOCK_FORMAT.format(Date())

/**
 * Tiny coloured dot summarising the connection state in the top
 * bar. Cyan/green = ready, orange = handshaking/connecting,
 * red = failed, mute = disconnected.
 */
@Composable
private fun ConnectionDot(state: ConnectionState) {
    val tint = when (state) {
        ConnectionState.Ready -> RideFluxColors.Neon
        ConnectionState.Connecting -> RideFluxColors.Warning
        is ConnectionState.Handshaking, ConnectionState.ScooterHandshaking -> RideFluxColors.Warning
        ConnectionState.Disconnected -> RideFluxColors.Mute
        is ConnectionState.Failed -> RideFluxColors.Danger
    }
    Box(
        modifier = Modifier
            .size(10.dp)
            .clip(RoundedCornerShape(5.dp))
            .background(tint),
    )
}

/**
 * Bottom page indicator: dots tinted with the RideFlux cyan accent
 * for the active page and a faint mute tone for the rest, with
 * the current page's title rendered above so the user always
 * knows where they are.
 */
@Composable
private fun PageIndicator(pageCount: Int, selected: Int, label: String) {
    Surface(color = MaterialTheme.colorScheme.surface) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                // uppercase() with the default locale: the page labels are
                // translated, and casing rules are language-specific.
                text = label.uppercase(Locale.getDefault()),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (i in 0 until pageCount) {
                    val active = i == selected
                    Box(
                        modifier = Modifier
                            .size(if (active) 10.dp else 6.dp)
                            .clip(RoundedCornerShape(5.dp))
                            .background(
                                if (active) RideFluxColors.Cyan
                                else RideFluxColors.Mute.copy(alpha = 0.6f),
                            ),
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------
// Active alert banner (shared across every page)
// ---------------------------------------------------------------------

/** UI affordance only; the connection's MotionInterlock remains authoritative. */
fun isScooterLockActionEnabled(state: DashboardUiState): Boolean =
    state.deviceCategory == PlevCategory.SCOOTER && state.lockControlsSupported &&
        state.connectionState == ConnectionState.Ready && state.speedKmh == 0f

/**
 * Tells the rider what the vehicle is waiting for, from the common readiness.
 * Consent is not shown here: it is a dialog, because the app itself asks it.
 */
@Composable
private fun ReadinessBanner(state: DashboardUiState) {
    val action = (state.readiness as? VehicleReadiness.AwaitingUserAction)?.action
        ?.takeIf { state.readiness.countdownSeconds != null }
    val isMiAuthenticating = state.readiness == VehicleReadiness.Connecting &&
        state.miRegistrationState == MiRegistrationState.AUTHENTICATING
    // Keeps the last prompt on screen while the exit transition runs.
    var lastAction by remember { mutableStateOf<UserAction?>(null) }
    if (action != null) lastAction = action

    val visible = action != null || isMiAuthenticating
    val haptics = LocalHapticFeedback.current
    LaunchedEffect(visible) {
        if (visible) haptics.performHapticFeedback(HapticFeedbackType.LongPress)
    }
    AnimatedVisibility(visible = visible) {
        Surface(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            color = MaterialTheme.colorScheme.tertiaryContainer,
            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
            shape = RoundedCornerShape(12.dp),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (isMiAuthenticating) {
                    Text(stringResource(R.string.mi_registration_authenticating))
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                } else {
                    val shown = action ?: lastAction ?: return@Column
                    Text(
                        stringResource(
                            if (shown == UserAction.CONFIRMATION) R.string.scooter_confirm_banner_prompt
                            else R.string.scooter_pairing_banner_prompt,
                        ),
                    )
                    val maxSeconds = VehicleReadiness.AwaitingUserAction(shown).countdownSeconds
                        ?: return@Column
                    val remaining = (state.handshakeRemainingSeconds ?: maxSeconds).coerceIn(0, maxSeconds)
                    Text("$remaining s", style = MaterialTheme.typography.labelLarge)
                    LinearProgressIndicator(
                        progress = { remaining / maxSeconds.toFloat() },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@Composable
fun AlertBanner(alert: DashboardAlert?, modifier: Modifier = Modifier) {
    // Keep the last non-null alert around so AnimatedVisibility's exit
    // transition has content to animate when `alert` becomes null;
    // returning early would make the banner vanish abruptly.
    var lastAlert by remember { mutableStateOf<DashboardAlert?>(null) }
    if (alert != null) lastAlert = alert
    AnimatedVisibility(
        visible = alert != null,
        enter = fadeIn() + expandVertically(),
        exit = fadeOut() + shrinkVertically(),
        modifier = modifier,
    ) {
        val a = alert ?: lastAlert ?: return@AnimatedVisibility
        val (title, body, severe) = describeAlert(a)
        val container = if (severe) {
            MaterialTheme.colorScheme.errorContainer
        } else {
            RideFluxColors.Warning.copy(alpha = 0.25f)
        }
        val content = if (severe) {
            MaterialTheme.colorScheme.onErrorContainer
        } else {
            MaterialTheme.colorScheme.onSurface
        }
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
            color = container,
            contentColor = content,
            shape = RoundedCornerShape(12.dp),
        ) {
            Row(
                modifier = Modifier.padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Filled.Warning,
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                )
                Spacer(Modifier.width(10.dp))
                Column {
                    Text(
                        title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(body, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

private data class AlertDescription(val title: String, val body: String, val severe: Boolean)

/**
 * Numbers stay on [Locale.US] so the decimal separator matches the units
 * ("45.0 km/h", never "45,0 km/h" beside an ASCII unit), while the
 * surrounding sentence comes from the translated string resources.
 */
private fun Float.fmt1(): String = "%.1f".format(Locale.US, this)
private fun Float.fmt0(): String = "%.0f".format(Locale.US, this)

@Composable
private fun describeAlert(alert: DashboardAlert): AlertDescription = when (alert) {
    is DashboardAlert.Wheel -> describeWheelAlert(alert.value)
    is DashboardAlert.Threshold -> when (val threshold = alert.value) {
        is ThresholdAlert.Overspeed -> AlertDescription(
            stringResource(R.string.alert_speed_limit_title),
            stringResource(
                R.string.alert_speed_limit_body,
                threshold.speedKmh.fmt1(),
                threshold.limitKmh.fmt1(),
            ),
            true,
        )
        is ThresholdAlert.OverTemperature -> AlertDescription(
            stringResource(R.string.alert_mos_temperature_title),
            stringResource(
                R.string.alert_mos_temperature_body,
                threshold.temperatureC.fmt1(),
                threshold.limitC.fmt1(),
            ),
            true,
        )
        is ThresholdAlert.LowBattery -> AlertDescription(
            stringResource(R.string.alert_low_battery_title),
            stringResource(
                R.string.alert_low_battery_body,
                threshold.percent.fmt0(),
                threshold.limitPercent.fmt0(),
            ),
            true,
        )
        is ThresholdAlert.PwmLoad -> AlertDescription(
            stringResource(R.string.alert_pwm_load_title),
            stringResource(
                R.string.alert_pwm_load_body,
                threshold.pwmPercent.fmt0(),
                threshold.limitPercent.fmt0(),
            ),
            true,
        )
    }
}

@Composable
private fun describeWheelAlert(alert: WheelAlert): AlertDescription = when (alert) {
    is WheelAlert.TiltBack -> AlertDescription(
        title = stringResource(R.string.alert_tilt_back_title),
        body = stringResource(
            R.string.alert_tilt_back_body,
            alert.speedKmh.fmt0(),
            alert.limit.fmt0(),
        ),
        severe = true,
    )
    is WheelAlert.SpeedCutoff -> AlertDescription(
        title = stringResource(R.string.alert_speed_cutoff_title),
        body = stringResource(R.string.alert_speed_cutoff_body, alert.speedKmh.fmt0()),
        severe = true,
    )
    is WheelAlert.LowBattery -> AlertDescription(
        title = stringResource(R.string.alert_wheel_low_battery_title),
        body = stringResource(R.string.alert_wheel_low_battery_body, alert.voltageV.fmt1()),
        severe = false,
    )
    is WheelAlert.OverTemperature -> AlertDescription(
        title = stringResource(R.string.alert_over_temperature_title),
        // The source is a protocol enum name — deliberately untranslated.
        body = alert.source.name + (alert.temperatureC?.let { " · ${it.fmt0()}°C" } ?: ""),
        severe = true,
    )
    is WheelAlert.FallDown -> AlertDescription(
        title = stringResource(R.string.alert_fall_title),
        body = stringResource(R.string.alert_fall_body),
        severe = true,
    )
    is WheelAlert.FaultSetChanged -> AlertDescription(
        title = stringResource(R.string.alert_fault_set_title),
        body = faultSetSummary(alert),
        severe = alert.added.isNotEmpty(),
    )
    is WheelAlert.Raw -> AlertDescription(
        title = stringResource(
            R.string.alert_raw_title,
            alert.domain,
            alert.code.toString(16).uppercase(Locale.ROOT),
        ),
        body = stringResource(R.string.alert_raw_body, alert.payload.size),
        severe = false,
    )
}

/**
 * "+2 faults -1 cleared", or the fallback when the wheel reported a change
 * with neither set populated. Both fragments are resolved unconditionally
 * because [stringResource] may not be called inside a data-dependent branch.
 */
@Composable
internal fun faultSetSummary(alert: WheelAlert.FaultSetChanged): String {
    val added = stringResource(R.string.alert_faults_added, alert.added.size)
    val cleared = stringResource(R.string.alert_faults_cleared, alert.removed.size)
    val fallback = stringResource(R.string.alert_updated)
    return listOfNotNull(
        added.takeIf { alert.added.isNotEmpty() },
        cleared.takeIf { alert.removed.isNotEmpty() },
    ).joinToString(" ").ifBlank { fallback }
}

// ---------------------------------------------------------------------
// Wheel controls (kept on the main page for at-glance access)
// ---------------------------------------------------------------------

private data class PedalsModePreset(val code: Int, @androidx.annotation.StringRes val labelRes: Int)

private val DEFAULT_PEDALS_PRESETS: List<PedalsModePreset> = listOf(
    PedalsModePreset(0, R.string.pedals_soft),
    PedalsModePreset(1, R.string.pedals_medium),
    PedalsModePreset(2, R.string.pedals_hard),
)

@Composable
internal fun limitedSupportText(support: com.rideflux.domain.wheel.WheelSupport): String =
    when (support.reason) {
        "model-unknown" -> stringResource(R.string.support_limited_family)
        "firmware-unknown" -> stringResource(R.string.support_limited_firmware)
        "layout-unestablished", "layout-partial" ->
            stringResource(R.string.support_limited_layout)
        "control-contract-not-closed" -> stringResource(R.string.support_limited_control)
        "unidentified" -> stringResource(R.string.support_limited_unidentified)
        // An unrecognised reason must not splice English diagnostic prose
        // into a translated sentence. The detail stays on the model for
        // logs; the rider sees translated copy in every case.
        else -> stringResource(
            R.string.support_limited_generic,
            stringResource(R.string.support_limited_reason_unknown),
        )
    }

@Composable
private fun commandFailureText(failure: CommandFailure): String = when (failure.reason) {
    CommandFailureReason.UNSUPPORTED -> stringResource(R.string.command_failed_unsupported)
    CommandFailureReason.BLOCKED -> when (failure.blockedReason) {
        BlockedReason.Moving, null -> stringResource(R.string.command_blocked_moving)
        BlockedReason.TelemetryStale -> stringResource(R.string.command_blocked_stale)
        BlockedReason.NotStationaryConfirmed -> stringResource(R.string.command_blocked_not_stationary)
        BlockedReason.Forbidden -> stringResource(R.string.command_blocked_forbidden)
        BlockedReason.RegistrationRequired -> stringResource(R.string.command_blocked_registration)
    }
    CommandFailureReason.INVALID_ARGUMENT ->
        stringResource(R.string.command_failed_invalid, failure.detail.orEmpty())
    CommandFailureReason.TRANSPORT_ERROR -> stringResource(R.string.command_failed_transport)
    CommandFailureReason.NOT_CONNECTED -> stringResource(R.string.command_failed_not_connected)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ControlsCard(
    headlightOn: Boolean,
    rideMode: RideMode?,
    capabilities: com.rideflux.domain.wheel.WheelCapabilities?,
    support: com.rideflux.domain.wheel.WheelSupport?,
    commandFailure: CommandFailure?,
    headlightPending: Boolean,
    enabled: Boolean,
    actionsPermitted: Boolean,
    isMoving: Boolean,
    onSetHeadlight: (Boolean) -> Unit,
    onSetPedalsMode: (Int) -> Unit,
    onBeep: () -> Unit,
    onOpenPowerOff: () -> Unit,
    onOpenCalibrate: () -> Unit,
    onOpenSpeedLimit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ready = enabled
    val headlightEnabled = ready && capabilities?.headlight == true
    val rideModesEnabled = actionsPermitted && capabilities?.rideModes == true
    val beepEnabled = ready && capabilities?.beep == true
    val speedLimitEnabled = actionsPermitted && capabilities?.maxSpeed == true
    val calibrateEnabled = actionsPermitted && capabilities?.calibration == true
    val powerOffEnabled = actionsPermitted && capabilities?.powerOff == true
    val hasCriticalControl = capabilities == null || capabilities.supportsAnyCriticalControl()

    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(16.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            support?.takeIf { it.isLimited }?.let { limited ->
                Text(
                    text = limitedSupportText(limited),
                    modifier = Modifier.testTag("dashboard_support_notice"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            commandFailure?.let { failure ->
                Text(
                    text = commandFailureText(failure),
                    modifier = Modifier.testTag("dashboard_command_failure"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.controls_headlight),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Switch(
                    checked = headlightOn,
                    onCheckedChange = onSetHeadlight,
                    enabled = headlightEnabled && !headlightPending,
                    modifier = Modifier.testTag("dashboard_control_headlight"),
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = MaterialTheme.colorScheme.primary,
                        checkedTrackColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.4f),
                    ),
                )
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DEFAULT_PEDALS_PRESETS.forEach { preset ->
                    val selected = rideMode?.code == preset.code
                    FilterChip(
                        selected = selected,
                        onClick = { onSetPedalsMode(preset.code) },
                        enabled = rideModesEnabled,
                        modifier = Modifier.testTag("dashboard_control_ride_mode_${preset.code}"),
                        label = { Text(stringResource(preset.labelRes), fontSize = 12.sp) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primary,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                    )
                }
                Spacer(Modifier.weight(1f))
                Button(
                    onClick = onBeep,
                    enabled = beepEnabled,
                    modifier = Modifier.testTag("dashboard_control_beep"),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                ) {
                    Icon(
                        Icons.Filled.Campaign,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        stringResource(R.string.action_beep),
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 12.sp,
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            if (isMoving && hasCriticalControl) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth().testTag("dashboard_moving_safety_notice"),
                ) {
                    Icon(
                        Icons.Filled.Warning,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        stringResource(R.string.controls_safety_locked_moving),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                OutlinedButton(
                    onClick = onOpenSpeedLimit,
                    enabled = speedLimitEnabled,
                    modifier = Modifier.weight(1f).testTag("dashboard_control_speed_limit"),
                    contentPadding = ControlButtonPadding,
                ) {
                    Icon(
                        Icons.Filled.Speed,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    ControlButtonLabel(stringResource(R.string.controls_speed_limit_button))
                }

                OutlinedButton(
                    onClick = onOpenCalibrate,
                    enabled = calibrateEnabled,
                    modifier = Modifier.weight(1f).testTag("dashboard_control_calibrate"),
                    contentPadding = ControlButtonPadding,
                ) {
                    Icon(
                        Icons.Filled.Tune,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    ControlButtonLabel(stringResource(R.string.controls_calibrate_button))
                }

                OutlinedButton(
                    onClick = onOpenPowerOff,
                    enabled = powerOffEnabled,
                    modifier = Modifier.weight(1f).testTag("dashboard_control_power_off"),
                    contentPadding = ControlButtonPadding,
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                ) {
                    Icon(
                        Icons.Filled.PowerSettingsNew,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    ControlButtonLabel(stringResource(R.string.controls_power_off_button))
                }
            }
        }
    }
}

// Three equal-width buttons share one row, so the Material default 24 dp
// side padding left too little room for longer translations (es, pt, vi,
// nl) and the single-line labels were clipped mid-word. Tighter padding
// plus a two-line, centred label keeps every locale readable; automatic
// hyphenation splits single long compounds (nl "Snelheidslimiet",
// uk "Калібрування") at a syllable instead of an arbitrary letter.
private val ControlButtonPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)

@Composable
private fun ControlButtonLabel(text: String) {
    Text(
        text,
        fontSize = 11.sp,
        lineHeight = 13.sp,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        textAlign = TextAlign.Center,
        style = LocalTextStyle.current.copy(hyphens = Hyphens.Auto),
    )
}

// ---------------------------------------------------------------------
// Re-exports kept for source compatibility with previews / tests
// that previously imported `SpeedometerDisplay` / `BatteryGauge`
// from this package.
// ---------------------------------------------------------------------

@Composable
@Suppress("unused")
fun SpeedometerDisplay(speedKmh: Float?, modifier: Modifier = Modifier) {
    com.rideflux.app.ui.dashboard.components.SpeedGauge(
        speedKmh = speedKmh, modifier = modifier,
    )
}

@Composable
@Suppress("unused")
fun BatteryGauge(percent: Float?, voltageV: Float?, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        com.rideflux.app.ui.dashboard.components.BatteryBar(percent = percent)
        Spacer(Modifier.height(6.dp))
        Text(
            text = voltageV?.let { "%.1f".format(Locale.US, it) }
                ?.plus(" ${stringResource(R.string.unit_volt)}")
                ?: "${stringResource(R.string.value_unavailable)} ${stringResource(R.string.unit_volt)}",
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
    }
}
