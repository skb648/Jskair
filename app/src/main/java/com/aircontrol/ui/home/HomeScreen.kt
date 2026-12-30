package com.aircontrol.ui.home

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Mouse
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.outlined.Vibration
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aircontrol.BuildConfig
import com.aircontrol.R
import com.aircontrol.accessibility.GestureAction
import com.aircontrol.accessibility.displayNameRes
import com.aircontrol.permissions.MissingPermission
import com.aircontrol.ui.Dimens
import com.aircontrol.ui.components.AnimatedPowerButton
import com.aircontrol.ui.components.BiometricHandHud
import com.aircontrol.ui.components.CursorLatencyArenaCard
import com.aircontrol.ui.components.HandPresenceIndicator
import com.aircontrol.ui.components.LivePipelineTelemetryHud

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    onNavigateToSettings: () -> Unit,
    onNavigateToGestureMap: () -> Unit,
    onNavigateToCalibration: () -> Unit,
    onNavigateToOnboarding: () -> Unit,
    onNavigateToDebug: () -> Unit,
    onNavigateToCustomGesture: () -> Unit = {},
    onNavigateToGazeCalibration: () -> Unit = {},
    viewModel: HomeViewModel = hiltViewModel(),
) {
    val preferences by viewModel.userPreferences.collectAsStateWithLifecycle()
    val permissionStates by viewModel.permissionStates.collectAsStateWithLifecycle()
    val serviceState by viewModel.serviceState.collectAsStateWithLifecycle()
    val sessionStats by viewModel.sessionStats.collectAsStateWithLifecycle()
    val handDetected by viewModel.handDetected.collectAsStateWithLifecycle()
    val liveLandmarks by viewModel.liveLandmarks.collectAsStateWithLifecycle()
    val trackedHands by viewModel.trackedHands.collectAsStateWithLifecycle()
    val engineState by viewModel.engineState.collectAsStateWithLifecycle()
    val currentPose by viewModel.currentPose.collectAsStateWithLifecycle()
    val pinchProximity by viewModel.pinchProximity.collectAsStateWithLifecycle()
    val lastActionRaw by viewModel.lastActionLabel.collectAsStateWithLifecycle()
    val lastActionLabel = GestureAction.entries
        .firstOrNull { it.name == lastActionRaw }
        ?.let { stringResource(it.displayNameRes()) }
        ?: lastActionRaw.replace('_', ' ')
    val thermalStatus by viewModel.thermalStatus.collectAsStateWithLifecycle()
    val gazeTracking by viewModel.gazeTracking.collectAsStateWithLifecycle()
    val liveTelemetry by viewModel.liveTelemetry.collectAsStateWithLifecycle()
    val cursorState by viewModel.cursorState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val tickHaptic: () -> Unit = {
        if (preferences.hapticFeedback) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
    }
    val pressHaptic: () -> Unit = {
        if (preferences.hapticFeedback) haptics.performHapticFeedback(HapticFeedbackType.LongPress)
    }

    LaunchedEffect(Unit) {
        viewModel.refreshPermissions()
    }

    // Fix (audit #25): "Fix Now" for the camera used to dump the user into the
    // full App Info page. Ask with the system permission dialog first; the App
    // Info page is only the fallback once that dialog is denied.
    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!granted) {
            runCatching {
                context.startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:${context.packageName}"),
                    ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) },
                )
            }
        }
    }

    val settingsCd = stringResource(R.string.content_description_settings)
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.home_title),
                        fontWeight = FontWeight.Bold,
                    )
                },
                actions = {
                    IconButton(
                        onClick = {
                            pressHaptic()
                            onNavigateToSettings()
                        },
                        modifier = Modifier.semantics {
                            contentDescription = settingsCd
                        },
                    ) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    titleContentColor = MaterialTheme.colorScheme.onBackground,
                ),
            )
        },
        containerColor = MaterialTheme.colorScheme.background,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = Dimens.paddingLarge)
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // === Permission Warning Cards ===
            AnimatedVisibility(
                visible = permissionStates.missingPermissions.isNotEmpty(),
                enter = fadeIn() + slideInVertically(),
                exit = fadeOut() + slideOutVertically(),
            ) {
                Column {
                    permissionStates.missingPermissions.forEach { missing ->
                        PermissionWarningCard(
                            missingPermission = missing,
                            onFixClick = {
                                tickHaptic()
                                when (missing) {
                                    MissingPermission.CAMERA -> {
                                        cameraPermissionLauncher.launch(android.Manifest.permission.CAMERA)
                                    }
                                    MissingPermission.ACCESSIBILITY -> {
                                        runCatching {
                                            context.startActivity(
                                                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                },
                                            )
                                        }
                                    }
                                    MissingPermission.NOTIFICATIONS -> {
                                        runCatching {
                                            context.startActivity(
                                                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                                                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                },
                                            )
                                        }
                                    }
                                }
                            },
                            onReRunOnboarding = {
                                pressHaptic()
                                onNavigateToOnboarding()
                            },
                        )
                        Spacer(modifier = Modifier.height(Dimens.spacing12))
                    }
                }
            }

            // Fix (audit #27): the accessibility setting is ON but the service is
            // still connecting — an informational card, NOT a red "required" card.
            AnimatedVisibility(
                visible = permissionStates.accessibilityConnecting,
                enter = fadeIn() + slideInVertically(),
                exit = fadeOut() + slideOutVertically(),
            ) {
                Card(
                    modifier = Modifier.fillMaxWidth().animateContentSize(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    ),
                    shape = RoundedCornerShape(Dimens.cardCornerRadius),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(Dimens.paddingMedium),
                    ) {
                        Text(
                            text = stringResource(R.string.home_accessibility_connecting_title),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = stringResource(R.string.home_accessibility_connecting_message),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // === Thermal Warning Banner ===
            val thermalWarningRes = when (thermalStatus) {
                com.aircontrol.tracking.ThermalStatus.MODERATE -> R.string.home_thermal_warning_moderate
                com.aircontrol.tracking.ThermalStatus.SEVERE -> R.string.home_thermal_warning_severe
                com.aircontrol.tracking.ThermalStatus.CRITICAL -> R.string.home_thermal_warning_critical
                else -> null
            }
            AnimatedVisibility(
                visible = thermalWarningRes != null,
                enter = fadeIn() + slideInVertically(),
                exit = fadeOut() + slideOutVertically(),
            ) {
                if (thermalWarningRes != null) {
                    val warnColor = if (thermalStatus == com.aircontrol.tracking.ThermalStatus.CRITICAL) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.tertiary
                    }
                    Column {
                        Card(
                            modifier = Modifier.fillMaxWidth().animateContentSize(),
                            colors = CardDefaults.cardColors(containerColor = warnColor.copy(alpha = 0.14f)),
                            shape = RoundedCornerShape(Dimens.cardCornerRadius),
                        ) {
                            Column(modifier = Modifier.fillMaxWidth().padding(Dimens.paddingMedium)) {
                                Text(
                                    text = stringResource(R.string.home_thermal_warning_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = warnColor,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = stringResource(thermalWarningRes),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(Dimens.spacing12))
                    }
                }
            }

            // === Hero Status Card ===
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                ),
                shape = RoundedCornerShape(Dimens.cardCornerRadius),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = Dimens.spacing32),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    // Animated Power Button - FIXED logic: OFF -> ON, ON/PAUSED -> OFF with haptic
                    AnimatedPowerButton(
                        isActive = serviceState == ServiceState.ACTIVE,
                        isPaused = serviceState == ServiceState.PAUSED,
                        onClick = {
                            pressHaptic()
                            // Fix (verified critical #1): a PAUSED tap promised
                            // "tap to resume" but passed shouldEnable=false,
                            // which fully STOPPED tracking. PAUSED now resumes
                            // (same as turning ON from OFF); only ACTIVE stops.
                            val shouldEnable = serviceState != ServiceState.ACTIVE
                            viewModel.toggleGestures(shouldEnable)
                        },
                        size = 120.dp,
                        contentDescription = when (serviceState) {
                            ServiceState.ACTIVE -> stringResource(R.string.home_power_active_cd)
                            ServiceState.PAUSED -> stringResource(R.string.home_power_paused_cd)
                            ServiceState.OFF -> stringResource(R.string.home_power_off_cd)
                        },
                        reducedMotion = preferences.reducedMotion,
                    )

                    // Fix (audit #23): Enabled vs Ready — say whether the gaze
                    // pipeline actually sees a face, only while tracking is active.
                    if (preferences.eyeTrackingEnabled && preferences.gesturesEnabled && serviceState == ServiceState.ACTIVE) {
                        Text(
                            text = stringResource(
                                if (gazeTracking) R.string.home_gaze_ready else R.string.home_gaze_waiting,
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(modifier = Modifier.height(Dimens.spacing8))
                    }

                    Spacer(modifier = Modifier.height(Dimens.spacing16))

                    // Service state label
                    Text(
                        text = when (serviceState) {
                            ServiceState.ACTIVE -> stringResource(R.string.home_status_active)
                            ServiceState.PAUSED -> stringResource(R.string.home_status_paused)
                            ServiceState.OFF -> stringResource(R.string.home_status_inactive)
                        },
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = when (serviceState) {
                            ServiceState.ACTIVE -> MaterialTheme.colorScheme.secondary
                            ServiceState.PAUSED -> MaterialTheme.colorScheme.tertiary
                            ServiceState.OFF -> MaterialTheme.colorScheme.error
                        },
                    )

                    Spacer(modifier = Modifier.height(Dimens.spacing4))

                    // Hand presence indicator - FIXED: real detection vs fake service state
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Dimens.spacing8),
                    ) {
                        HandPresenceIndicator(
                            handDetected = handDetected && serviceState == ServiceState.ACTIVE,
                            activeColor = MaterialTheme.colorScheme.secondary,
                            reducedMotion = preferences.reducedMotion,
                        )
                        Text(
                            text = when {
                                serviceState == ServiceState.OFF -> stringResource(R.string.home_service_inactive)
                                serviceState == ServiceState.PAUSED -> stringResource(R.string.home_status_paused)
                                handDetected -> stringResource(R.string.home_hand_detected)
                                preferences.eyeTrackingEnabled && gazeTracking -> stringResource(R.string.home_eye_mode_no_hand)
                                else -> stringResource(R.string.home_no_hand)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    Spacer(modifier = Modifier.height(Dimens.spacing16))

                    // Session stats
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(Dimens.spacing32),
                    ) {
                        StatChip(
                            label = stringResource(R.string.home_gestures_executed),
                            value = sessionStats.gesturesExecuted.toString(),
                        )
                        StatChip(
                            label = stringResource(R.string.home_uptime),
                            value = formatUptime(sessionStats.uptimeSeconds),
                        )
                    }
                }
            }

            // === Live JARVIS Biometric Hand Skeleton HUD ===
            AnimatedVisibility(
                visible = serviceState == ServiceState.ACTIVE,
                enter = fadeIn() + slideInVertically(),
                exit = fadeOut() + slideOutVertically(),
            ) {
                Column {
                    Spacer(modifier = Modifier.height(Dimens.spacing16))
                    BiometricHandHud(
                        landmarks = liveLandmarks,
                        handDetected = handDetected,
                        trackedHands = trackedHands,
                        engineState = engineState,
                        currentPose = currentPose,
                        pinchProximity = pinchProximity,
                        lastActionLabel = lastActionLabel,
                        hudHeight = 165.dp,
                        reducedMotion = preferences.reducedMotion,
                    )
                }
            }

            Spacer(modifier = Modifier.height(Dimens.spacing16))

            // === Collapsible Pro HUD & Latency Arena (clean default Home screen) ===
            var showDiagnostics by rememberSaveable { mutableStateOf(false) }
            Card(
                onClick = { showDiagnostics = !showDiagnostics },
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(Dimens.cardCornerRadius),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(Dimens.paddingMedium),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.home_diagnostics_toggle),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = stringResource(R.string.home_diagnostics_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Icon(
                        imageVector = Icons.Default.Tune,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }

            AnimatedVisibility(
                visible = showDiagnostics,
                enter = fadeIn() + slideInVertically(),
                exit = fadeOut() + slideOutVertically(),
            ) {
                Column {
                    Spacer(modifier = Modifier.height(Dimens.spacing12))
                    LivePipelineTelemetryHud(
                        telemetry = liveTelemetry,
                        selectedProfile = preferences.cursorResponseProfile,
                        onSelectProfile = { profile ->
                            tickHaptic()
                            viewModel.updateCursorResponseProfile(profile)
                        },
                    )
                    Spacer(modifier = Modifier.height(Dimens.spacing16))
                    CursorLatencyArenaCard(
                        cursorState = cursorState,
                        reducedMotion = preferences.reducedMotion,
                        hapticEnabled = preferences.hapticFeedback,
                    )
                }
            }

            Spacer(modifier = Modifier.height(Dimens.spacing24))

            // === Quick Toggles Row ===
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Dimens.spacing8),
            ) {
                QuickToggleCard(
                    icon = Icons.Default.Mouse,
                    label = stringResource(R.string.home_cursor_mode),
                    enabled = preferences.cursorEnabled,
                    onToggle = {
                        tickHaptic()
                        viewModel.toggleCursorMode(it)
                    },
                    modifier = Modifier.weight(1f),
                )
                QuickToggleCard(
                    icon = Icons.Outlined.Vibration,
                    label = stringResource(R.string.home_haptics),
                    enabled = preferences.hapticFeedback,
                    onToggle = {
                        tickHaptic()
                        viewModel.toggleHapticFeedback(it)
                    },
                    modifier = Modifier.weight(1f),
                )
                QuickToggleCard(
                    icon = Icons.Default.Bolt,
                    label = stringResource(R.string.home_battery_saver),
                    enabled = preferences.batterySaver,
                    onToggle = {
                        tickHaptic()
                        viewModel.toggleBatterySaver(it)
                    },
                    modifier = Modifier.weight(1f),
                )
            }

            Spacer(modifier = Modifier.height(Dimens.spacing24))

            // === Action Buttons ===
            FilledTonalButton(
                onClick = {
                    pressHaptic()
                    onNavigateToGestureMap()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(Dimens.buttonHeight),
                shape = RoundedCornerShape(Dimens.buttonCornerRadius),
            ) {
                Icon(
                    imageVector = Icons.Default.TouchApp,
                    contentDescription = null,
                    modifier = Modifier.size(Dimens.iconMedium),
                )
                Spacer(modifier = Modifier.width(Dimens.spacing8))
                Text(
                    text = stringResource(R.string.home_view_gesture_map),
                    style = MaterialTheme.typography.titleSmall,
                )
                Spacer(modifier = Modifier.weight(1f))
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(modifier = Modifier.height(Dimens.spacing12))

            FilledTonalButton(
                onClick = {
                    pressHaptic()
                    onNavigateToCalibration()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(Dimens.buttonHeight),
                shape = RoundedCornerShape(Dimens.buttonCornerRadius),
            ) {
                Icon(
                    imageVector = Icons.Default.Tune,
                    contentDescription = null,
                    modifier = Modifier.size(Dimens.iconMedium),
                )
                Spacer(modifier = Modifier.width(Dimens.spacing8))
                Text(
                    text = stringResource(R.string.home_open_calibration),
                    style = MaterialTheme.typography.titleSmall,
                )
                Spacer(modifier = Modifier.weight(1f))
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (preferences.eyeTrackingEnabled) {
                Spacer(modifier = Modifier.height(Dimens.spacing12))
                FilledTonalButton(
                    onClick = {
                        pressHaptic()
                        onNavigateToGazeCalibration()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(Dimens.buttonHeight),
                    shape = RoundedCornerShape(Dimens.buttonCornerRadius),
                ) {
                    Icon(
                        imageVector = Icons.Default.Mouse,
                        contentDescription = null,
                        modifier = Modifier.size(Dimens.iconMedium),
                    )
                    Spacer(modifier = Modifier.width(Dimens.spacing8))
                    Text(
                        text = stringResource(R.string.home_open_gaze_calibration),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Spacer(modifier = Modifier.weight(1f))
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (BuildConfig.DEBUG) {
                Spacer(modifier = Modifier.height(Dimens.spacing12))
                FilledTonalButton(
                    onClick = {
                        pressHaptic()
                        onNavigateToDebug()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(Dimens.buttonHeight),
                    shape = RoundedCornerShape(Dimens.buttonCornerRadius),
                ) {
                    Icon(
                        imageVector = Icons.Default.BugReport,
                        contentDescription = null,
                        modifier = Modifier.size(Dimens.iconMedium),
                    )
                    Spacer(modifier = Modifier.width(Dimens.spacing8))
                    Text(text = stringResource(R.string.home_debug), style = MaterialTheme.typography.titleSmall)
                }
            }

            Spacer(modifier = Modifier.height(Dimens.spacing12))

            FilledTonalButton(
                onClick = {
                    pressHaptic()
                    onNavigateToCustomGesture()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(Dimens.buttonHeight),
                shape = RoundedCornerShape(Dimens.buttonCornerRadius),
            ) {
                Icon(
                    imageVector = Icons.Default.TouchApp,
                    contentDescription = null,
                    modifier = Modifier.size(Dimens.iconMedium),
                )
                Spacer(modifier = Modifier.width(Dimens.spacing8))
                Text(
                    text = stringResource(R.string.home_custom_gestures),
                    style = MaterialTheme.typography.titleSmall,
                )
                Spacer(modifier = Modifier.weight(1f))
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(modifier = Modifier.height(Dimens.spacing32))
        }
    }
}

@Composable
private fun StatChip(
    label: String,
    value: String,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = value,
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun QuickToggleCard(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val primaryColor = MaterialTheme.colorScheme.primary
    val mutedColor = MaterialTheme.colorScheme.onSurfaceVariant
    val onLabel = stringResource(R.string.state_on)
    val offLabel = stringResource(R.string.state_off)
    Card(
        modifier = modifier
            .animateContentSize()
            // Fix (verified U6): the quick cards are switches but announced
            // as plain buttons — TalkBack never said on/off for them.
            .semantics {
                role = Role.Switch
                toggleableState = if (enabled) ToggleableState.On else ToggleableState.Off
                stateDescription = if (enabled) onLabel else offLabel
            },
        colors = CardDefaults.cardColors(
            containerColor = if (enabled) {
                primaryColor.copy(alpha = 0.12f)
            } else {
                MaterialTheme.colorScheme.surface
            },
        ),
        shape = RoundedCornerShape(Dimens.cardCornerRadius),
        onClick = { onToggle(!enabled) },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(Dimens.spacing12),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null, // decorative: label below provides TalkBack
                tint = if (enabled) primaryColor else mutedColor,
                modifier = Modifier.size(Dimens.iconMedium),
            )
            Spacer(modifier = Modifier.height(Dimens.spacing4))
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = if (enabled) primaryColor else mutedColor,
            )
            Spacer(modifier = Modifier.height(Dimens.spacing4))
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(if (enabled) primaryColor else MaterialTheme.colorScheme.outlineVariant),
            )
        }
    }
}

@Composable
private fun PermissionWarningCard(
    missingPermission: MissingPermission,
    onFixClick: () -> Unit,
    onReRunOnboarding: () -> Unit,
) {
    val title = when (missingPermission) {
        MissingPermission.CAMERA -> stringResource(R.string.home_warning_camera_title)
        MissingPermission.ACCESSIBILITY -> stringResource(R.string.home_warning_accessibility_title)
        MissingPermission.NOTIFICATIONS -> stringResource(R.string.home_warning_notifications_title_v2)
    }
    val message = when (missingPermission) {
        MissingPermission.CAMERA -> stringResource(R.string.home_warning_camera_message)
        MissingPermission.ACCESSIBILITY -> stringResource(R.string.home_warning_accessibility_message)
        MissingPermission.NOTIFICATIONS -> stringResource(R.string.home_warning_notifications_message)
    }

    // Fix F-2: only a *blocking* problem is an error. Notifications are optional -
    // AirControl works fully without them - so painting that row in the same alarm
    // red as a missing camera made a fresh install look broken at the exact moment
    // the user is deciding whether the app works.
    val accentColor = when (missingPermission) {
        MissingPermission.NOTIFICATIONS -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.error
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = accentColor.copy(alpha = 0.12f),
        ),
        shape = RoundedCornerShape(Dimens.cardCornerRadius),
    ) {
        Column(
            modifier = Modifier.padding(Dimens.paddingMedium),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(accentColor),
                )
                Spacer(modifier = Modifier.width(Dimens.spacing8))
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = accentColor,
                )
            }
            Spacer(modifier = Modifier.height(Dimens.spacing4))
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(Dimens.spacing12))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Dimens.spacing8),
            ) {
                OutlinedButton(
                    onClick = onFixClick,
                    shape = RoundedCornerShape(Dimens.buttonCornerRadius),
                ) {
                    Text(text = stringResource(R.string.home_warning_fix_button))
                }
                OutlinedButton(
                    onClick = onReRunOnboarding,
                    shape = RoundedCornerShape(Dimens.buttonCornerRadius),
                ) {
                    Text(text = stringResource(R.string.home_warning_rerun_button))
                }
            }
        }
    }
}

@Composable
private fun formatUptime(seconds: Long): String {
    return when {
        seconds < 60 -> stringResource(R.string.uptime_seconds, seconds)
        seconds < 3600 -> stringResource(R.string.uptime_minutes_seconds, seconds / 60, seconds % 60)
        else -> stringResource(R.string.uptime_hours_minutes, seconds / 3600, seconds % 3600 / 60)
    }
}
