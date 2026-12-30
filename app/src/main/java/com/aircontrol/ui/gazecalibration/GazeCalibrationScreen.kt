package com.aircontrol.ui.gazecalibration

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aircontrol.R

/**
 * Full-screen 9-point gaze calibration.
 *
 * Shows one target dot at a time. The user fixates on it (a fixate delay gives
 * time to settle), then raw gaze is averaged per point. When all 9 are done a
 * personalized head-pose-aware model (or affine fallback) is fitted and saved.
 *
 * Errors are surfaced with an explicit "Retry" button (no auto-retry loop), and
 * eye tracking being disabled shows clear guidance instead of a confusing error.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GazeCalibrationScreen(
    onNavigateBack: () -> Unit,
    viewModel: GazeCalibrationViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val reducedMotion by viewModel.reducedMotion.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    var showClearConfirm by remember { mutableStateOf(false) }

    // Refresh prerequisites on resume after an error, and pause collection on ON_PAUSE.
    DisposableEffect(lifecycleOwner, state.error, state.isComplete, state.isCollecting) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    if (state.error != null && !state.isComplete && !state.isCollecting) {
                        viewModel.refreshEyeTracking()
                    }
                }
                Lifecycle.Event.ON_PAUSE -> {
                    if (state.isCollecting) {
                        viewModel.pauseCollection()
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Auto-collect the next dot, but only AFTER the user's explicit Start
    // (Fix verified critical #5): no machine-paced surprise collection.
    LaunchedEffect(state.currentPointIndex, state.prerequisitesChecked, state.awaitingStart) {
        if (state.prerequisitesChecked && !state.awaitingStart &&
            !state.isComplete && state.error == null
        ) {
            viewModel.collectCurrentPoint()
        }
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text(stringResource(R.string.gaze_calibration_clear_title)) },
            text = { Text(stringResource(R.string.gaze_calibration_clear_body)) },
            confirmButton = {
                TextButton(onClick = {
                    showClearConfirm = false
                    viewModel.clearCalibration()
                }) {
                    Text(stringResource(R.string.gaze_calibration_clear_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    val primaryColor = MaterialTheme.colorScheme.primary
    val successColor = MaterialTheme.colorScheme.secondary
    val errorColor = MaterialTheme.colorScheme.error
    val isActiveDotPhase = state.prerequisitesChecked && !state.isComplete && state.error == null && !state.awaitingStart

    if (isActiveDotPhase) {
        // Draw dots in full-screen coordinates so (nx, ny) matches CursorOverlay's screen space.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background),
        ) {
            CalibrationCanvas(
                targets = GazeCalibrationViewModel.CALIBRATION_TARGET_POINTS,
                pointIndex = state.currentPointIndex,
                isCollecting = state.isCollecting,
                reducedMotion = reducedMotion,
            )
            // Keep Back clear of top calibration dots and the top-center target (x=0.5, y=0.1).
            TextButton(
                onClick = onNavigateBack,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 12.dp),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.72f),
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.content_description_navigate_back),
                    color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.72f),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
        return
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.gaze_calibration_title), fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.content_description_navigate_back),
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
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState()),
            contentAlignment = Alignment.Center,
        ) {
            when {
                !state.prerequisitesChecked -> CircularProgressIndicator(color = primaryColor)
                state.isComplete -> {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(32.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.gaze_calibration_complete),
                            style = MaterialTheme.typography.headlineSmall,
                            color = successColor,
                        )
                        // Fix (verified critical #5): tell the user how good
                        // the fit was instead of hiding p95 in the logs.
                        state.qualityP95?.let { p95 ->
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = stringResource(
                                    R.string.gaze_calibration_quality,
                                    (p95 * 100f).toInt().coerceAtMost(100),
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                textAlign = TextAlign.Center,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(modifier = Modifier.height(20.dp))
                        Button(onClick = onNavigateBack) {
                            Text(stringResource(R.string.gaze_calibration_go_back))
                        }
                        TextButton(
                            onClick = { showClearConfirm = true },
                            modifier = Modifier.padding(top = 8.dp),
                        ) {
                            Text(stringResource(R.string.gaze_calibration_clear))
                        }
                    }
                }
                // Fix C4: every failure now says exactly what is wrong and what
                // to do about it, instead of a generic "error, retry?" loop.
                state.error != null -> {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(32.dp),
                    ) {
                        Text(
                            text = gazeErrorText(state.error),
                            style = MaterialTheme.typography.bodyLarge,
                            textAlign = TextAlign.Center,
                            color = errorColor,
                        )
                        val needsActionOutsideScreen = state.error in listOf(
                            GazeCalibrationError.EYE_TRACKING_DISABLED,
                            GazeCalibrationError.MASTER_SWITCH_OFF,
                            GazeCalibrationError.CAMERA_NOT_RUNNING,
                        )
                        if (needsActionOutsideScreen) {
                            Button(
                                onClick = onNavigateBack,
                                modifier = Modifier.padding(top = 24.dp),
                            ) {
                                Text(stringResource(R.string.gaze_calibration_go_back))
                            }
                        } else {
                            Button(
                                onClick = { viewModel.retryCurrentPoint() },
                                modifier = Modifier.padding(top = 24.dp),
                            ) {
                                Text(stringResource(R.string.gaze_calibration_retry))
                            }
                        }
                        Button(
                            onClick = { viewModel.restartCalibration() },
                            modifier = Modifier.padding(top = 8.dp),
                        ) {
                            Text(stringResource(R.string.gaze_calibration_restart))
                        }
                        TextButton(
                            onClick = { showClearConfirm = true },
                            modifier = Modifier.padding(top = 4.dp),
                        ) {
                            Text(stringResource(R.string.gaze_calibration_clear))
                        }
                    }
                }
                state.awaitingStart -> {
                    ReadyGate(
                        pointIndex = state.currentPointIndex,
                        totalPoints = state.totalPoints,
                        onStart = { viewModel.startCollection() },
                        onResetSaved = { showClearConfirm = true },
                    )
                }
            }
        }
    }
}

@Composable
private fun gazeErrorText(error: GazeCalibrationError?): String = when (error) {
    GazeCalibrationError.EYE_TRACKING_DISABLED ->
        stringResource(R.string.gaze_calibration_need_eye_tracking)
    GazeCalibrationError.MASTER_SWITCH_OFF ->
        stringResource(R.string.gaze_calibration_error_master_off)
    GazeCalibrationError.CAMERA_NOT_RUNNING ->
        stringResource(R.string.gaze_calibration_error_camera)
    GazeCalibrationError.FACE_NOT_VISIBLE ->
        stringResource(R.string.gaze_calibration_error_face)
    GazeCalibrationError.NOT_ENOUGH_SAMPLES ->
        stringResource(R.string.gaze_calibration_error_samples)
    GazeCalibrationError.FIT_FAILED, null ->
        stringResource(R.string.gaze_calibration_error_fit)
}

@Composable
private fun ReadyGate(
    pointIndex: Int,
    totalPoints: Int,
    onStart: () -> Unit,
    onResetSaved: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.padding(32.dp),
    ) {
        Text(
            text = stringResource(R.string.gaze_calibration_ready_title),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = stringResource(R.string.gaze_calibration_ready_body, pointIndex + 1, totalPoints),
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = stringResource(R.string.gaze_calibration_head_still_tip),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.primary,
        )
        Spacer(modifier = Modifier.height(24.dp))
        Button(onClick = onStart) {
            Text(stringResource(R.string.gaze_calibration_start_button))
        }
        TextButton(
            onClick = onResetSaved,
            modifier = Modifier.padding(top = 8.dp),
        ) {
            Text(stringResource(R.string.gaze_calibration_clear))
        }
    }
}

@Composable
private fun CalibrationCanvas(
    targets: List<Pair<Float, Float>>,
    pointIndex: Int,
    isCollecting: Boolean,
    reducedMotion: Boolean = false,
) {
    val primaryColor = MaterialTheme.colorScheme.primary
    val successColor = MaterialTheme.colorScheme.secondary
    val pulseScale = if (reducedMotion || !isCollecting) {
        1.15f
    } else {
        val infiniteTransition = rememberInfiniteTransition(label = "calibrationPulse")
        val animatedPulseScale by infiniteTransition.animateFloat(
            initialValue = 1f,
            targetValue = 1.45f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 800),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "pulseRing",
        )
        animatedPulseScale
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val offsets = targets.map { (nx, ny) ->
                Offset(size.width * nx, size.height * ny)
            }
            // Draw subtle inactive markers so user knows calibration grid without distracting peripheral vision
            offsets.forEachIndexed { i, offset ->
                if (i != pointIndex) {
                    // Fix (verified U5): 10% white was invisible on the light
                    // theme — use a theme-neutral grey visible on both.
                    drawCircle(
                        color = Color(0xFF8A94A6).copy(alpha = 0.45f),
                        radius = 4.dp.toPx(),
                        center = offset,
                    )
                }
            }

            // Prominently draw the single active fixation target
            if (pointIndex in offsets.indices) {
                val activeOffset = offsets[pointIndex]
                val outerRadius = 14.dp.toPx()

                // Subtle pulsing outer lock ring
                drawCircle(
                    color = if (isCollecting) successColor.copy(alpha = 0.35f) else primaryColor.copy(alpha = 0.30f),
                    radius = outerRadius * pulseScale,
                    center = activeOffset,
                    style = Stroke(width = 2.dp.toPx()),
                )

                // Tight bullseye ring keeps the user's fovea anchored accurately
                drawCircle(
                    color = if (isCollecting) successColor else primaryColor,
                    radius = outerRadius,
                    center = activeOffset,
                    style = Stroke(width = 2.5.dp.toPx()),
                )

                // Pinpoint 6dp core dot (radius 3dp)
                drawCircle(
                    color = if (isCollecting) successColor else primaryColor,
                    radius = 3.dp.toPx(),
                    center = activeOffset,
                )
            }
        }

        // Placed at ~70% height (midway between y=0.50 and y=0.90 target rows) on every screen size.
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(modifier = Modifier.weight(0.7f))
            Text(
                text = if (isCollecting) {
                    stringResource(R.string.gaze_calibration_hold_still)
                } else {
                    stringResource(
                        R.string.gaze_calibration_look_at,
                        pointIndex + 1,
                        targets.size,
                    )
                },
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.titleMedium,
                color = if (isCollecting) successColor else MaterialTheme.colorScheme.onBackground,
            )
            Spacer(modifier = Modifier.weight(0.3f))
        }
    }
}
