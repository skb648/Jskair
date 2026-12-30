package com.aircontrol.ui.calibration

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aircontrol.BuildConfig
import com.aircontrol.R
import com.aircontrol.ui.Dimens
import com.aircontrol.gesture.model.GestureEngineState
import com.aircontrol.gesture.model.Pose
import com.aircontrol.ui.components.BiometricHandHud

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CalibrationScreen(
    onNavigateBack: () -> Unit,
    viewModel: CalibrationViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val preferences by viewModel.userPreferences.collectAsStateWithLifecycle()
    val engineState by viewModel.engineState.collectAsStateWithLifecycle()
    val currentPose by viewModel.currentPose.collectAsStateWithLifecycle()
    val pinchProximity by viewModel.pinchProximity.collectAsStateWithLifecycle()
    val reducedMotion = preferences.reducedMotion

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.calibration_title),
                        fontWeight = FontWeight.Bold,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(
                                R.string.content_description_navigate_back,
                            ),
                        )
                    }
                },
                actions = {
                    if (uiState.step != CalibrationStep.COMPLETE) {
                        TextButton(onClick = { viewModel.skipCalibration(); onNavigateBack() }) {
                            Text(
                                stringResource(R.string.calibration_skip),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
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
                .verticalScroll(rememberScrollState())
                .animateContentSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Step indicator
            CalibrationStepIndicator(
                currentStep = uiState.step,
                modifier = Modifier.padding(vertical = Dimens.spacing16),
            )

            AnimatedContent(
                targetState = uiState.step,
                transitionSpec = {
                    fadeIn() + slideInVertically() togetherWith fadeOut() + slideOutVertically()
                },
                label = "calibration_step",
            ) { step ->
                when (step) {
                    CalibrationStep.INTRO -> IntroStep(
                        reducedMotion = reducedMotion,
                        onStart = { viewModel.startCalibration() },
                        onSkip = { viewModel.skipCalibration(); onNavigateBack() },
                    )
                    CalibrationStep.PALM_DETECT -> PalmDetectStep(
                        handDetected = uiState.handDetected,
                        liveLandmarks = uiState.liveLandmarks,
                        frameAspectRatio = uiState.frameAspectRatio,
                        engineState = engineState,
                        currentPose = currentPose,
                        pinchProximity = pinchProximity,
                        reducedMotion = reducedMotion,
                        onProceed = { viewModel.proceedFromPalmDetect() },
                    )
                    CalibrationStep.MEASURING -> MeasuringStep(
                        progress = uiState.measuringProgress,
                        handDetected = uiState.handDetected,
                        liveLandmarks = uiState.liveLandmarks,
                        frameAspectRatio = uiState.frameAspectRatio,
                        engineState = engineState,
                        currentPose = currentPose,
                        pinchProximity = pinchProximity,
                        reducedMotion = reducedMotion,
                    )
                    CalibrationStep.TEST_GESTURES -> TestGesturesStep(
                        completed = uiState.testGesturesCompleted,
                        total = uiState.testGesturesTotal,
                        lastGesture = uiState.lastTestGestureName,
                        canProceed = uiState.canProceed,
                        handDetected = uiState.handDetected,
                        liveLandmarks = uiState.liveLandmarks,
                        frameAspectRatio = uiState.frameAspectRatio,
                        engineState = engineState,
                        currentPose = currentPose,
                        pinchProximity = pinchProximity,
                        reducedMotion = reducedMotion,
                        onSimulateGesture = { viewModel.onTestGestureRecognized(it) },
                        onComplete = { viewModel.completeCalibration() },
                    )
                    CalibrationStep.COMPLETE -> CompleteStep(
                        handSizeMm = uiState.handSizeMm,
                        pinchDistanceMm = uiState.pinchDistanceMm,
                        onDone = onNavigateBack,
                    )
                }
            }
        }
    }
}

@Composable
private fun CalibrationStepIndicator(
    currentStep: CalibrationStep,
    modifier: Modifier = Modifier,
) {
    val steps = CalibrationStep.entries
    val currentIndex = steps.indexOf(currentStep)
    val primaryColor = MaterialTheme.colorScheme.primary
    val successColor = MaterialTheme.colorScheme.secondary

    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        steps.forEachIndexed { index, _ ->
            val isActive = index == currentIndex
            val isCompleted = index < currentIndex

            Box(
                modifier = Modifier
                    .size(if (isActive) 10.dp else 6.dp)
                    .animateContentSize(),
            ) {
                Canvas(modifier = Modifier.matchParentSize()) {
                    drawCircle(
                        color = when {
                            isCompleted -> successColor
                            isActive -> primaryColor
                            else -> Color.Gray.copy(alpha = 0.3f)
                        },
                        radius = if (isActive) size.minDimension * 0.5f else size.minDimension * 0.35f,
                    )
                }
            }
            if (index < steps.lastIndex) {
                Spacer(modifier = Modifier.width(Dimens.spacing8))
            }
        }
    }
}

@Composable
private fun IntroStep(
    reducedMotion: Boolean,
    onStart: () -> Unit,
    onSkip: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.padding(vertical = Dimens.spacing32),
    ) {
        // Hand wave illustration
        CalibrationHandIllustration(reducedMotion = reducedMotion)

        Spacer(modifier = Modifier.height(Dimens.spacing32))

        Text(
            text = stringResource(R.string.calibration_intro_title),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )

        Spacer(modifier = Modifier.height(Dimens.spacing12))

        Text(
            text = stringResource(R.string.calibration_intro_description),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )

        Spacer(modifier = Modifier.height(Dimens.spacing32))

        Button(
            onClick = onStart,
            modifier = Modifier
                .fillMaxWidth()
                .height(Dimens.buttonHeight),
            shape = RoundedCornerShape(Dimens.buttonCornerRadius),
        ) {
            Text(stringResource(R.string.calibration_start), style = MaterialTheme.typography.titleSmall)
        }

        Spacer(modifier = Modifier.height(Dimens.spacing8))

        OutlinedButton(
            onClick = onSkip,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(Dimens.buttonCornerRadius),
        ) {
            Text(
                stringResource(R.string.calibration_skip_for_now),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun PalmDetectStep(
    handDetected: Boolean,
    liveLandmarks: List<Pair<Float, Float>>,
    frameAspectRatio: Float,
    engineState: GestureEngineState,
    currentPose: Pose,
    pinchProximity: Float,
    reducedMotion: Boolean,
    onProceed: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.padding(vertical = Dimens.spacing16),
    ) {
        BiometricHandHud(
            landmarks = liveLandmarks,
            handDetected = handDetected,
            engineState = engineState,
            currentPose = currentPose,
            pinchProximity = pinchProximity,
            hudHeight = 210.dp,
            reducedMotion = reducedMotion,
            frameAspectRatio = frameAspectRatio,
        )

        Spacer(modifier = Modifier.height(Dimens.spacing24))

        if (handDetected) {
            Button(
                onClick = onProceed,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(Dimens.buttonHeight),
                shape = RoundedCornerShape(Dimens.buttonCornerRadius),
            ) {
                Text(stringResource(R.string.calibration_proceed), style = MaterialTheme.typography.titleSmall)
            }
        } else {
            Text(
                text = stringResource(R.string.calibration_position_hand_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun MeasuringStep(
    progress: Float,
    handDetected: Boolean,
    liveLandmarks: List<Pair<Float, Float>>,
    frameAspectRatio: Float,
    engineState: GestureEngineState,
    currentPose: Pose,
    pinchProximity: Float,
    reducedMotion: Boolean,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.padding(vertical = Dimens.spacing16),
    ) {
        Text(
            text = stringResource(R.string.calibration_measuring),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )

        Spacer(modifier = Modifier.height(Dimens.spacing16))

        BiometricHandHud(
            landmarks = liveLandmarks,
            handDetected = handDetected,
            engineState = engineState,
            currentPose = currentPose,
            pinchProximity = pinchProximity,
            hudHeight = 170.dp,
            reducedMotion = reducedMotion,
            frameAspectRatio = frameAspectRatio,
        )

        Spacer(modifier = Modifier.height(Dimens.spacing16))

        val progressCd = stringResource(
            R.string.calibration_measurement_progress_cd,
            (progress * 100).toInt(),
        )
        LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
                .semantics { contentDescription = progressCd },
            color = MaterialTheme.colorScheme.primary,
            trackColor = MaterialTheme.colorScheme.surfaceVariant,
        )

        Spacer(modifier = Modifier.height(Dimens.spacing12))

        Text(
            text = stringResource(R.string.calibration_progress, (progress * 100).toInt()),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (!handDetected) {
            Spacer(modifier = Modifier.height(Dimens.spacing12))
            Text(
                text = stringResource(R.string.calibration_hand_lost_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Center,
            )
        }

        Spacer(modifier = Modifier.height(Dimens.spacing16))

        Text(
            text = stringResource(R.string.calibration_measuring_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun TestGesturesStep(
    completed: Int,
    total: Int,
    lastGesture: String,
    canProceed: Boolean,
    handDetected: Boolean,
    liveLandmarks: List<Pair<Float, Float>>,
    frameAspectRatio: Float,
    engineState: GestureEngineState,
    currentPose: Pose,
    pinchProximity: Float,
    reducedMotion: Boolean,
    onSimulateGesture: (String) -> Unit,
    onComplete: () -> Unit,
) {
    val primaryColor = MaterialTheme.colorScheme.primary
    val successColor = MaterialTheme.colorScheme.secondary
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.padding(vertical = Dimens.spacing16),
    ) {
        Text(
            text = stringResource(R.string.calibration_test_title),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )

        Spacer(modifier = Modifier.height(Dimens.spacing8))

        Text(
            text = stringResource(R.string.calibration_test_description),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(modifier = Modifier.height(Dimens.spacing12))

        BiometricHandHud(
            landmarks = liveLandmarks,
            handDetected = handDetected,
            engineState = engineState,
            currentPose = currentPose,
            pinchProximity = pinchProximity,
            lastActionLabel = lastGesture,
            hudHeight = 145.dp,
            reducedMotion = reducedMotion,
            frameAspectRatio = frameAspectRatio,
        )

        Spacer(modifier = Modifier.height(Dimens.spacing16))

        // Gesture test cards
        val gestures = listOf(
            stringResource(R.string.calibration_test_open_palm) to stringResource(R.string.calibration_open_palm_instruction),
            stringResource(R.string.calibration_test_fist) to stringResource(R.string.calibration_fist_instruction),
            stringResource(R.string.calibration_test_pinch) to stringResource(R.string.calibration_pinch_instruction),
        )
        gestures.forEachIndexed { index, (name, instruction) ->
            val isCompleted = index < completed
            val isCurrent = index == completed

            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(),
                colors = CardDefaults.cardColors(
                    containerColor = when {
                        isCompleted -> successColor.copy(alpha = 0.08f)
                        isCurrent -> primaryColor.copy(alpha = 0.08f)
                        else -> MaterialTheme.colorScheme.surface
                    },
                ),
                shape = RoundedCornerShape(12.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(Dimens.paddingMedium),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (isCompleted) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = stringResource(R.string.calibration_completed),
                            tint = successColor,
                            modifier = Modifier.size(Dimens.iconMedium),
                        )
                    } else if (isCurrent) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(Dimens.iconMedium),
                            strokeWidth = 2.dp,
                            color = primaryColor,
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .size(Dimens.iconMedium)
                                .then(Modifier.animateContentSize()),
                        ) {
                            Canvas(modifier = Modifier.matchParentSize()) {
                                drawCircle(
                                    color = Color.Gray.copy(alpha = 0.3f),
                                    radius = size.minDimension * 0.3f,
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.width(Dimens.spacing12))

                    Column {
                        Text(
                            text = name,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Medium,
                            color = if (isCompleted) successColor else MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = instruction,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(Dimens.spacing8))
        }

        Spacer(modifier = Modifier.height(Dimens.spacing16))

        // Simulate gesture recognition (in production, this comes from HandTracker)
        if (BuildConfig.DEBUG && completed < total) {
            val gestureNames = listOf(
                stringResource(R.string.calibration_test_open_palm),
                stringResource(R.string.calibration_test_fist),
                stringResource(R.string.calibration_test_pinch),
            )
            FilledTonalButton(
                onClick = { onSimulateGesture(gestureNames[completed]) },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(Dimens.buttonCornerRadius),
            ) {
                Text(stringResource(R.string.simulate_prefix, gestureNames[completed]))
            }
        }

        if (canProceed) {
            Spacer(modifier = Modifier.height(Dimens.spacing12))
            Button(
                onClick = onComplete,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(Dimens.buttonHeight),
                shape = RoundedCornerShape(Dimens.buttonCornerRadius),
            ) {
                Text(stringResource(R.string.calibration_complete_button), style = MaterialTheme.typography.titleSmall)
            }
        }
    }
}

@Composable
private fun CompleteStep(
    handSizeMm: Float,
    pinchDistanceMm: Float,
    onDone: () -> Unit,
) {
    val successColor = MaterialTheme.colorScheme.secondary
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.padding(vertical = Dimens.spacing48),
    ) {
        // Success checkmark
        Box(
            modifier = Modifier.size(80.dp),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawCircle(
                    color = successColor.copy(alpha = 0.15f),
                    radius = size.minDimension * 0.5f,
                )
                drawCircle(
                    color = successColor,
                    radius = size.minDimension * 0.35f,
                )
            }
            Icon(
                imageVector = Icons.Default.Check,
                contentDescription = stringResource(R.string.calibration_complete),
                tint = MaterialTheme.colorScheme.onSecondary,
                modifier = Modifier.size(40.dp),
            )
        }

        Spacer(modifier = Modifier.height(Dimens.spacing24))

        Text(
            text = stringResource(R.string.calibration_complete),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
        )

        Spacer(modifier = Modifier.height(Dimens.spacing12))

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(Dimens.cardCornerRadius),
        ) {
            Column(
                modifier = Modifier.padding(Dimens.paddingMedium),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        stringResource(R.string.calibration_hand_size),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = if (handSizeMm > 0f) {
                            stringResource(R.string.calibration_mm_format, handSizeMm)
                        } else {
                            stringResource(R.string.calibration_unmeasured)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Spacer(modifier = Modifier.height(Dimens.spacing8))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        stringResource(R.string.calibration_pinch_distance),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = if (pinchDistanceMm > 0f) {
                            stringResource(R.string.calibration_mm_format, pinchDistanceMm)
                        } else {
                            stringResource(R.string.calibration_unmeasured)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(Dimens.spacing24))

        Text(
            text = stringResource(R.string.calibration_complete_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )

        Spacer(modifier = Modifier.height(Dimens.spacing24))

        Button(
            onClick = onDone,
            modifier = Modifier
                .fillMaxWidth()
                .height(Dimens.buttonHeight),
            shape = RoundedCornerShape(Dimens.buttonCornerRadius),
        ) {
            Text(stringResource(R.string.calibration_done_button), style = MaterialTheme.typography.titleSmall)
        }
    }
}

@Composable
private fun CalibrationHandIllustration(reducedMotion: Boolean = false) {
    val color = MaterialTheme.colorScheme.primary
    val waveOffset = if (reducedMotion) {
        0f
    } else {
        val infiniteTransition = rememberInfiniteTransition(label = "hand_wave")
        val animatedWaveOffset by infiniteTransition.animateFloat(
            initialValue = -5f,
            targetValue = 5f,
            animationSpec = infiniteRepeatable(
                animation = tween(600, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "wave_offset",
        )
        animatedWaveOffset
    }

    Canvas(modifier = Modifier.size(120.dp)) {
        val s = size.minDimension
        val cx = s / 2f
        val cy = s / 2f + waveOffset
        val strokeW = s * 0.04f

        // Simple palm
        val palmW = s * 0.3f
        val palmH = s * 0.25f
        drawRoundRect(
            color = color,
            topLeft = Offset(cx - palmW / 2, cy + s * 0.05f),
            size = androidx.compose.ui.geometry.Size(palmW, palmH),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(s * 0.03f),
            style = Stroke(width = strokeW),
        )

        // Fingers
        val fingerSpacing = palmW / 5f
        for (i in 0..4) {
            val fx = cx - palmW / 2 + fingerSpacing * (i + 0.5f)
            val fh = when (i) {
                0 -> s * 0.18f
                1 -> s * 0.3f
                2 -> s * 0.33f
                3 -> s * 0.27f
                else -> s * 0.2f
            }
            drawLine(
                color = color,
                start = Offset(fx, cy + s * 0.05f),
                end = Offset(fx, cy + s * 0.05f - fh),
                strokeWidth = strokeW * 1.2f,
                cap = StrokeCap.Round,
            )
        }
    }
}
