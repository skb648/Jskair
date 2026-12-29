package com.aircontrol.ui.debug

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.camera.view.PreviewView
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aircontrol.R
import com.aircontrol.gesture.model.GestureEngineState
import com.aircontrol.gesture.model.Pose
import com.aircontrol.tracking.HandConnections
import com.aircontrol.tracking.HandFrame
import com.aircontrol.tracking.Handedness
import com.aircontrol.ui.Dimens
import com.aircontrol.ui.theme.ElectricBlue
import com.aircontrol.ui.theme.ErrorRed
import com.aircontrol.ui.theme.SuccessGreen
import com.aircontrol.ui.theme.WarningOrange
import java.util.Locale

/**
 * Debug screen for development: live camera preview with landmark skeleton overlay,
 * FPS counter, hand detection status, confidence readout, gesture label, and
 * state machine visualization.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DebugScreen(
    onNavigateBack: () -> Unit,
    viewModel: DebugViewModel = hiltViewModel(),
) {
    val handFrame by viewModel.handFrame.collectAsStateWithLifecycle()
    val isServiceRunning by viewModel.isServiceRunning.collectAsStateWithLifecycle()
    val currentFps by viewModel.currentFps.collectAsStateWithLifecycle()
    val isHandDetected by viewModel.isHandDetected.collectAsStateWithLifecycle()
    val measuredFps by viewModel.measuredFps.collectAsStateWithLifecycle()
    val gestureLabel by viewModel.gestureLabel.collectAsStateWithLifecycle()
    val engineState by viewModel.engineState.collectAsStateWithLifecycle()
    val currentPose by viewModel.currentPose.collectAsStateWithLifecycle()
    val armingProgress by viewModel.armingProgress.collectAsStateWithLifecycle()
    val guardFailures by viewModel.guardFailures.collectAsStateWithLifecycle()
    val guardLog by viewModel.guardLog.collectAsStateWithLifecycle()
    val swipeDebug by viewModel.swipeDebug.collectAsStateWithLifecycle()
    val swipeRejections by viewModel.swipeRejections.collectAsStateWithLifecycle()
    val swipeLog by viewModel.swipeLog.collectAsStateWithLifecycle()

    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    LaunchedEffect(Unit) {
        viewModel.startTracking(context)
    }

    DisposableEffect(Unit) {
        onDispose {
            viewModel.stopTracking(context)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(text = stringResource(R.string.debug_title)) },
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
                .padding(innerPadding),
        ) {
            // Stats bar
            StatsBar(
                measuredFps = measuredFps,
                targetFps = currentFps,
                isHandDetected = isHandDetected,
                confidence = handFrame.confidence,
                handedness = handFrame.handedness,
                engineState = engineState,
                currentPose = currentPose,
                guardFailures = guardFailures,
                guardLog = guardLog,
            )

            // Swipe intent telemetry (debug builds only - see GestureDetector.swipeDebug).
            SwipeIntentStrip(
                info = swipeDebug,
                rejectionCounts = swipeRejections,
                verdicts = swipeLog,
            )

            // Camera preview with skeleton overlay
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                // Live camera preview
                if (isServiceRunning) {
                    AndroidView(
                        factory = { ctx ->
                            PreviewView(ctx).apply {
                                implementationMode = PreviewView.ImplementationMode.PERFORMANCE
                                scaleType = PreviewView.ScaleType.FILL_CENTER
                            }
                        },
                        modifier = Modifier
                            .fillMaxSize()
                            .semantics {
                                contentDescription = context.getString(
                                    R.string.debug_camera_preview_desc,
                                )
                            },
                        update = { previewView ->
                            viewModel.bindPreview(previewView, lifecycleOwner)
                        },
                    )
                }

                // Landmark skeleton overlay
                HandSkeletonOverlay(
                    handFrame = handFrame,
                    modifier = Modifier.fillMaxSize(),
                )

                // FPS overlay in top-right corner
                FpsOverlay(
                    fps = measuredFps,
                    isHandDetected = isHandDetected,
                    modifier = Modifier.align(Alignment.TopEnd),
                )

                // Gesture label overlay at bottom center
                GestureLabelOverlay(
                    gestureLabel = gestureLabel,
                    engineState = engineState,
                    armingProgress = armingProgress,
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }
        }
    }
}

/**
 * Top stats bar showing FPS, detection status, confidence, handedness,
 * engine state, and current pose.
 */
@Composable
private fun StatsBar(
    measuredFps: Int,
    targetFps: Int,
    isHandDetected: Boolean,
    confidence: Float,
    handedness: Handedness,
    engineState: GestureEngineState,
    currentPose: Pose,
    guardFailures: Int,
    guardLog: List<String>,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(Dimens.paddingSmall),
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                // Measured FPS
                val fpsColor by animateColorAsState(
                    targetValue = when {
                        measuredFps >= targetFps * 0.9 -> SuccessGreen
                        measuredFps >= targetFps * 0.5 -> WarningOrange
                        else -> ErrorRed
                    },
                    animationSpec = tween(durationMillis = 300),
                    label = "fps_color",
                )
                Text(
                    text = stringResource(R.string.debug_fps_label, measuredFps),
                    style = MaterialTheme.typography.labelMedium,
                    color = fpsColor,
                )

                // Target FPS
                Text(
                    text = stringResource(R.string.debug_target_fps_label, targetFps),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                // Hand detection status
                val detectedColor by animateColorAsState(
                    targetValue = if (isHandDetected) SuccessGreen
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    animationSpec = tween(durationMillis = 300),
                    label = "detected_color",
                )
                Text(
                    text = if (isHandDetected) {
                        stringResource(R.string.debug_hand_detected)
                    } else {
                        stringResource(R.string.debug_no_hand)
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = detectedColor,
                )

                // Confidence
                Text(
                    text = stringResource(
                        R.string.debug_confidence_label,
                        (confidence * 100).toInt(),
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (confidence > 0.6f) SuccessGreen else WarningOrange,
                )

                // Handedness
                val handednessLabel = when (handedness) {
                    Handedness.LEFT -> stringResource(R.string.debug_handedness_left)
                    Handedness.RIGHT -> stringResource(R.string.debug_handedness_right)
                    Handedness.UNKNOWN -> stringResource(R.string.debug_handedness_unknown)
                }
                Text(
                    text = handednessLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(modifier = Modifier.height(Dimens.spacing4))

            // Second row: Engine state and current pose
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                // Engine state
                val stateColor by animateColorAsState(
                    targetValue = when (engineState) {
                        GestureEngineState.ARMED -> SuccessGreen
                        GestureEngineState.ARMING -> WarningOrange
                        GestureEngineState.EXECUTING -> ElectricBlue
                        GestureEngineState.COOLDOWN -> WarningOrange
                        GestureEngineState.DISARMED -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    animationSpec = tween(200),
                    label = "state_color",
                )
                Text(
                    text = stringResource(R.string.debug_engine_state_label, engineState.name),
                    style = MaterialTheme.typography.labelMedium,
                    color = stateColor,
                )

                // Current pose
                val poseColor by animateColorAsState(
                    targetValue = if (currentPose != Pose.NONE) ElectricBlue
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    animationSpec = tween(200),
                    label = "pose_color",
                )
                Text(
                    text = stringResource(R.string.debug_pose_label, currentPose.name),
                    style = MaterialTheme.typography.labelMedium,
                    color = poseColor,
                )
            }

            // Third row: resilience. Failures here are recovered from, not crashes, but a
            // number that keeps climbing means something is fighting the pipeline.
            Spacer(modifier = Modifier.height(Dimens.spacing4))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = if (guardFailures == 0) {
                        stringResource(R.string.debug_guard_failures_none)
                    } else {
                        stringResource(R.string.debug_guard_failures_label, guardFailures)
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = if (guardFailures == 0) {
                        SuccessGreen
                    } else if (guardFailures < 4) {
                        WarningOrange
                    } else {
                        ErrorRed
                    },
                )
                val last = guardLog.firstOrNull()
                if (last != null) {
                    Text(
                        text = last,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false).padding(start = Dimens.paddingSmall),
                    )
                }
            }

            // Perf audit P18: live telemetry row — the same ring-buffer
            // snapshot the rate-limited "PerfTelemetry" logcat lines print,
            // polled once a second (this is a debug screen, not the frame
            // path; snapshot() is a synchronized copy of ~20 longs).
            Spacer(modifier = Modifier.height(Dimens.spacing4))
            var perfSummary by remember { mutableStateOf("") }
            LaunchedEffect(Unit) {
                while (true) {
                    val s = com.aircontrol.runtime.PerfTelemetry.snapshot()
                    perfSummary = if (s.framesProcessed == 0L) {
                        "perf: waiting for frames"
                    } else {
                        (
                            "perf: actual %dfps (cfg %d) · p50 %dms p95 %dms · drop T%d/N%d · " +
                                "anlz %dms · hand %dms face %dms"
                            ).format(
                            Locale.US,
                            s.actualFps.toInt(), s.configuredFps,
                            s.intervalP50Ms, s.intervalP95Ms,
                            s.framesDroppedThrottle, s.framesDroppedNoTracker,
                            s.analyzerAvgMs, s.handInferAvgMs, s.faceInferAvgMs,
                        )
                    }
                    kotlinx.coroutines.delay(1000L)
                }
            }
            Text(
                text = perfSummary,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Semi-transparent FPS overlay in the top-right corner of the camera preview.
 */
@Composable
private fun FpsOverlay(
    fps: Int,
    isHandDetected: Boolean,
    modifier: Modifier = Modifier,
) {
    val bgColor by animateColorAsState(
        targetValue = if (isHandDetected) {
            MaterialTheme.colorScheme.scrim.copy(alpha = 0.6f)
        } else {
            MaterialTheme.colorScheme.scrim.copy(alpha = 0.4f)
        },
        animationSpec = tween(300),
        label = "fps_bg",
    )
    val indicatorColor by animateColorAsState(
        targetValue = if (isHandDetected) SuccessGreen else WarningOrange,
        animationSpec = tween(300),
        label = "fps_indicator",
    )

    Box(
        modifier = modifier
            .padding(Dimens.paddingSmall)
            .background(bgColor, RoundedCornerShape(Dimens.spacing8)),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Dimens.spacing12, vertical = Dimens.spacing4),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Detection indicator dot
            Canvas(modifier = Modifier.size(8.dp)) {
                drawCircle(color = indicatorColor)
            }
            Spacer(modifier = Modifier.width(Dimens.spacing4))
            Text(
                text = stringResource(R.string.debug_fps_label, fps),
                style = MaterialTheme.typography.labelSmall,
                color = Color.White, // Debug overlay fixed white for contrast on camera
            )
        }
    }
}

/**
 * Gesture label overlay at the bottom center of the camera preview.
 * Shows the currently recognized gesture name and arming progress.
 */
@Composable
private fun GestureLabelOverlay(
    gestureLabel: String,
    engineState: GestureEngineState,
    armingProgress: Float,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(Dimens.paddingMedium),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Arming progress bar (visible during ARMING state)
        if (engineState == GestureEngineState.ARMING) {
            LinearProgressIndicator(
                progress = { armingProgress },
                modifier = Modifier
                    .fillMaxWidth(0.6f)
                    .padding(bottom = Dimens.paddingSmall),
                color = WarningOrange,
                trackColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
            )
        }

        // Gesture label
        if (gestureLabel.isNotEmpty()) {
            val labelColor = when (engineState) {
                GestureEngineState.ARMED -> SuccessGreen
                GestureEngineState.EXECUTING -> ElectricBlue
                GestureEngineState.ARMING -> WarningOrange
                else -> Color.White // High contrast on dark scrim in both themes
            }
            Box(
                modifier = Modifier
                    .background(
                        MaterialTheme.colorScheme.scrim.copy(alpha = 0.6f),
                        RoundedCornerShape(Dimens.spacing8),
                    )
                    .padding(horizontal = Dimens.paddingMedium, vertical = Dimens.paddingSmall),
            ) {
                Text(
                    text = gestureLabel,
                    style = MaterialTheme.typography.titleMedium,
                    color = labelColor,
                )
            }
        }
    }
}

/**
 * Draws the hand skeleton overlay on a transparent Canvas.
 */
@Composable
private fun HandSkeletonOverlay(
    handFrame: HandFrame,
    modifier: Modifier = Modifier,
) {
    val landmarkColor = ElectricBlue
    val connectionColor = ElectricBlue.copy(alpha = 0.5f)
    val tipColor = SuccessGreen
    val wristColor = WarningOrange

    val contentDescriptionText = if (handFrame.isDetected) {
        stringResource(
            R.string.debug_skeleton_cd_detected,
            handFrame.landmarks.size,
            (handFrame.confidence * 100).toInt(),
        )
    } else {
        stringResource(R.string.debug_no_hand_detected)
    }

    Canvas(
        modifier = modifier.semantics {
            contentDescription = contentDescriptionText
        },
    ) {
        if (!handFrame.isDetected || handFrame.landmarks.isEmpty()) {
            return@Canvas
        }

        val canvasWidth = size.width
        val canvasHeight = size.height
        val frameAspect = handFrame.frameAspectRatio
        val d = density

        fun mapPt(x: Float, y: Float): Offset {
            val mapped = mapLandmarkToFillCenter(x, y, frameAspect, canvasWidth, canvasHeight)
            return Offset(mapped.first, mapped.second)
        }

        // Draw bone connections
        HandConnections.CONNECTIONS.forEach { (startIdx, endIdx) ->
            val start = handFrame.landmarks.getOrNull(startIdx)
            val end = handFrame.landmarks.getOrNull(endIdx)
            if (start != null && end != null) {
                val p0 = mapPt(start.x, start.y)
                val p1 = mapPt(end.x, end.y)
                val path = Path().apply {
                    moveTo(p0.x, p0.y)
                    lineTo(p1.x, p1.y)
                }
                drawPath(
                    path = path,
                    color = connectionColor,
                    style = Stroke(
                        width = 1.8f * d,
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                    ),
                )
            }
        }

        // Draw distal bone connections (fingertip segments) with brighter color
        val tipConnectionColor = ElectricBlue.copy(alpha = 0.8f)
        val tipConnections = listOf(
            3 to 4, 7 to 8, 11 to 12, 15 to 16, 19 to 20,
        )
        tipConnections.forEach { (startIdx, endIdx) ->
            val start = handFrame.landmarks.getOrNull(startIdx)
            val end = handFrame.landmarks.getOrNull(endIdx)
            if (start != null && end != null) {
                drawLine(
                    color = tipConnectionColor,
                    start = mapPt(start.x, start.y),
                    end = mapPt(end.x, end.y),
                    strokeWidth = 2.4f * d,
                    cap = StrokeCap.Round,
                )
            }
        }

        // Draw all landmark points (wrist drawn once with larger marker)
        val fingerTips = setOf(4, 8, 12, 16, 20)
        handFrame.landmarks.forEachIndexed { index, landmark ->
            if (index == 0) return@forEachIndexed
            val isTip = index in fingerTips
            val radius = (if (isTip) 4.2f else 2.6f) * d
            val color = if (isTip) tipColor else landmarkColor
            val pt = mapPt(landmark.x, landmark.y)

            if (isTip) {
                drawCircle(
                    color = color.copy(alpha = 0.3f),
                    center = pt,
                    radius = radius + 2.2f * d,
                )
            }

            drawCircle(
                color = color,
                center = pt,
                radius = radius,
            )
        }

        // Draw wrist with special marker
        handFrame.landmarks.getOrNull(0)?.let { wrist ->
            val pt = mapPt(wrist.x, wrist.y)
            drawCircle(
                color = wristColor.copy(alpha = 0.3f),
                center = pt,
                radius = 7.2f * d,
            )
            drawCircle(
                color = wristColor,
                center = pt,
                radius = 4.4f * d,
            )
        }
    }
}

/**
 * Projects a normalized [0, 1] landmark from a camera frame with aspect ratio
 * [frameAspect] (width / height) onto a view of size [viewWidth] x [viewHeight]
 * using the same uniform center-crop math as [PreviewView.ScaleType.FILL_CENTER].
 */
internal fun mapLandmarkToFillCenter(
    normX: Float,
    normY: Float,
    frameAspect: Float,
    viewWidth: Float,
    viewHeight: Float,
): Pair<Float, Float> {
    if (!frameAspect.isFinite() || frameAspect <= 0f || viewWidth <= 0f || viewHeight <= 0f) {
        return (normX * viewWidth) to (normY * viewHeight)
    }
    val viewAspect = viewWidth / viewHeight
    val displayedW: Float
    val displayedH: Float
    val offsetX: Float
    val offsetY: Float
    if (frameAspect > viewAspect) {
        displayedH = viewHeight
        displayedW = viewHeight * frameAspect
        offsetX = (viewWidth - displayedW) * 0.5f
        offsetY = 0f
    } else {
        displayedW = viewWidth
        displayedH = viewWidth / frameAspect
        offsetX = 0f
        offsetY = (viewHeight - displayedH) * 0.5f
    }
    return (offsetX + normX * displayedW) to (offsetY + normY * displayedH)
}

/**
 * What the swipe state machine currently thinks, in its own words: phase, the intent
 * score against the two thresholds it has to cross, how long the candidate has been
 * held, what it is waiting for, and the onset counters for this session.
 *
 * Renders nothing until the first hand frame of a debug build: the source flow is
 * never written when `BuildConfig.DEBUG` is false, so a release build pays one null
 * check per frame in the detector path and shows no strip at all.
 */
@Composable
private fun SwipeIntentStrip(
    info: com.aircontrol.gesture.detection.DynamicGestureDetector.SwipeDebugInfo?,
    rejectionCounts: Map<String, Int>,
    verdicts: List<String>,
) {
    if (info == null && verdicts.isEmpty()) return
    Column(modifier = Modifier.fillMaxWidth().padding(Dimens.paddingSmall)) {
        Text(
            text = info?.format() ?: "swipe: waiting for a hand",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
        )
        if (rejectionCounts.isNotEmpty()) {
            Text(
                text = rejectionCounts.entries.joinToString(" · ") { "${it.key} x${it.value}" },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        verdicts.take(3).forEach { line ->
            Text(
                text = line,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
