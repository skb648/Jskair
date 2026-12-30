package com.aircontrol.ui.onboarding

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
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
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.activity.compose.BackHandler
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aircontrol.R
import com.aircontrol.ui.Dimens
import kotlinx.coroutines.launch

@Composable
fun OnboardingScreen(
    onGetStarted: () -> Unit,
    onBack: () -> Unit = {},
    viewModel: OnboardingViewModel = hiltViewModel(),
) {
    val permissionStates by viewModel.permissionStates.collectAsStateWithLifecycle()
    val currentStep by viewModel.currentStep.collectAsStateWithLifecycle()
    val reducedMotion by viewModel.reducedMotion.collectAsStateWithLifecycle()
    val hapticFeedback by viewModel.hapticFeedback.collectAsStateWithLifecycle()
    val pagerState = rememberPagerState(initialPage = currentStep.coerceIn(0, 3), pageCount = { 4 })
    // Sync pager if ViewModel externally changes step (deep-link)
    LaunchedEffect(currentStep) {
        if (pagerState.currentPage != currentStep) pagerState.animateScrollToPage(currentStep)
    }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val haptics = LocalHapticFeedback.current
    var hasRequestedNotifications by rememberSaveable { mutableStateOf(false) }

    // Refresh every time the app returns from Android Settings. LaunchedEffect(Unit)
    // alone does not rerun because the onboarding composable stays alive while the
    // Settings activity is on top.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) viewModel.refreshPermissions()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val accessibilitySettingsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) {
        viewModel.refreshPermissions()
    }

    // Android 13+ POST_NOTIFICATIONS for boot resume notification
    val notificationLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { _ -> viewModel.refreshPermissions() }

    // Request POST_NOTIFICATIONS at most once on Android 13+ after camera permission
    LaunchedEffect(permissionStates.cameraGranted, hasRequestedNotifications) {
        if (permissionStates.cameraGranted &&
            !permissionStates.notificationsGranted &&
            !hasRequestedNotifications &&
            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU
        ) {
            hasRequestedNotifications = true
            notificationLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        viewModel.updateCameraGranted(granted)
    }

    LaunchedEffect(pagerState.currentPage) {
        viewModel.setCurrentStep(pagerState.currentPage)
    }

    LaunchedEffect(Unit) {
        viewModel.refreshPermissions()
    }

    // Fix (verified critical #3): on page 0, back returns to Home during a
    // re-run setup (or leaves the app on first launch) instead of killing the
    // app on every re-run.
    BackHandler {
        if (pagerState.currentPage > 0) {
            scope.launch { pagerState.animateScrollToPage(pagerState.currentPage - 1) }
        } else {
            onBack()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .padding(Dimens.paddingXLarge),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            HorizontalPager(
                state = pagerState,
                userScrollEnabled = false,
                modifier = Modifier.fillMaxSize(),
            ) { page ->
                when (page) {
                    0 -> WelcomeStep(reducedMotion = reducedMotion)
                    1 -> CameraPermissionStep(
                        isGranted = permissionStates.cameraGranted,
                        onRequestPermission = {
                            cameraLauncher.launch(android.Manifest.permission.CAMERA)
                        },
                        onOpenSettings = {
                            runCatching {
                                context.startActivity(
                                    viewModel.permissionsManager.openAppSettings().apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    },
                                )
                            }
                        },
                    )
                    2 -> AccessibilityPermissionStep(
                        isGranted = permissionStates.accessibilityGranted,
                        onOpenSettings = {
                            accessibilitySettingsLauncher.launch(
                                viewModel.permissionsManager.requestAccessibilityPermission(),
                            )
                        },
                    )
                    3 -> GestureTutorialStep(
                        allPermissionsGranted = permissionStates.allGranted,
                        reducedMotion = reducedMotion,
                    )
                }
            }
        }

        PageIndicator(
            pageCount = 4,
            currentPage = pagerState.currentPage,
            modifier = Modifier.padding(vertical = Dimens.paddingMedium),
        )

        NavigationControls(
            currentPage = pagerState.currentPage,
            pageCount = 4,
            canProceed = when (pagerState.currentPage) {
                1 -> permissionStates.cameraGranted
                2 -> permissionStates.accessibilityGranted
                3 -> permissionStates.allGranted // Require camera + accessibility before finishing
                else -> true
            },
            // Fix (verified critical #3): permissions are optional to explore
            // the app — a privacy-conscious user can skip setup and grant
            // later from Home/Settings.
            onSkip = {
                viewModel.completeOnboarding()
                onGetStarted()
            },
            onPrevious = {
                if (pagerState.currentPage > 0) {
                    scope.launch { pagerState.animateScrollToPage(pagerState.currentPage - 1) }
                }
            },
            onNext = {
                if (hapticFeedback) {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                }
                if (pagerState.currentPage < 3) {
                    scope.launch { pagerState.animateScrollToPage(pagerState.currentPage + 1) }
                }
            },
            onGetStarted = {
                viewModel.completeOnboarding()
                onGetStarted()
            },
        )
    }
}

@Composable
private fun WelcomeStep(reducedMotion: Boolean = false) {
    val scale = remember { Animatable(if (reducedMotion) 1f else 0f) }
    val alpha = remember { Animatable(if (reducedMotion) 1f else 0f) }

    LaunchedEffect(reducedMotion) {
        if (reducedMotion) {
            scale.snapTo(1f)
            alpha.snapTo(1f)
        } else {
            scale.animateTo(
                targetValue = 1f,
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioLowBouncy,
                    stiffness = Spring.StiffnessLow,
                ),
            )
        }
    }

    LaunchedEffect(reducedMotion) {
        if (!reducedMotion) {
            alpha.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 600),
            )
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .size(Dimens.onboardingIllustrationSize)
                .graphicsLayer {
                    scaleX = scale.value
                    scaleY = scale.value
                    this.alpha = alpha.value
                },
            contentAlignment = Alignment.Center,
        ) {
            HandWaveIllustration(reducedMotion = reducedMotion)
        }

        Spacer(modifier = Modifier.height(Dimens.spacing32))

        Text(
            text = stringResource(R.string.onboarding_welcome_title),
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center,
        )

        Spacer(modifier = Modifier.height(Dimens.spacing12))

        Text(
            text = stringResource(R.string.onboarding_welcome_subtitle),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun CameraPermissionStep(
    isGranted: Boolean,
    onRequestPermission: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val context = LocalContext.current

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        CameraIllustration(isGranted = isGranted)

        Spacer(modifier = Modifier.height(Dimens.spacing32))

        Text(
            text = stringResource(R.string.onboarding_camera_title),
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center,
        )

        Spacer(modifier = Modifier.height(Dimens.spacing12))

        Text(
            text = stringResource(R.string.onboarding_camera_rationale),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )

        Spacer(modifier = Modifier.height(Dimens.spacing32))

        if (isGranted) {
            PermissionGrantedBadge()
        } else {
            Button(
                onClick = onRequestPermission,
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics {
                        contentDescription = context.getString(
                            R.string.onboarding_camera_button_desc,
                        )
                    },
                shape = RoundedCornerShape(Dimens.buttonCornerRadius),
            ) {
                Text(text = stringResource(R.string.onboarding_camera_button))
            }

            Spacer(modifier = Modifier.height(Dimens.spacing8))

            OutlinedButton(
                onClick = onOpenSettings,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(Dimens.buttonCornerRadius),
            ) {
                Text(text = stringResource(R.string.onboarding_open_settings))
            }
        }
    }
}

@Composable
private fun AccessibilityPermissionStep(
    isGranted: Boolean,
    onOpenSettings: () -> Unit,
) {
    val context = LocalContext.current

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        AccessibilityIllustration(isGranted = isGranted)

        Spacer(modifier = Modifier.height(Dimens.spacing32))

        Text(
            text = stringResource(R.string.onboarding_accessibility_title),
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center,
        )

        Spacer(modifier = Modifier.height(Dimens.spacing12))

        Text(
            text = stringResource(R.string.onboarding_accessibility_rationale),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )

        Spacer(modifier = Modifier.height(Dimens.spacing12))

        Text(
            text = stringResource(R.string.onboarding_accessibility_guide),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )

        Spacer(modifier = Modifier.height(Dimens.spacing32))

        if (isGranted) {
            PermissionGrantedBadge()
        } else {
            Button(
                onClick = onOpenSettings,
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics {
                        contentDescription = context.getString(
                            R.string.onboarding_accessibility_button_desc,
                        )
                    },
                shape = RoundedCornerShape(Dimens.buttonCornerRadius),
            ) {
                Text(text = stringResource(R.string.onboarding_accessibility_button))
            }
        }
    }
}

@Composable
private fun PermissionGrantedBadge() {
    val context = LocalContext.current
    val successColor = MaterialTheme.colorScheme.secondary
    val scale = remember { Animatable(0f) }

    LaunchedEffect(Unit) {
        scale.animateTo(
            targetValue = 1f,
            animationSpec = spring(
                dampingRatio = Spring.DampingRatioLowBouncy,
                stiffness = Spring.StiffnessMedium,
            ),
        )
    }

    Row(
        modifier = Modifier
            .graphicsLayer {
                scaleX = scale.value
                scaleY = scale.value
            }
            .semantics {
                contentDescription = context.getString(R.string.onboarding_permission_granted)
            },
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Default.Check,
            contentDescription = null,
            tint = successColor,
            modifier = Modifier.size(Dimens.iconLarge),
        )
        Spacer(modifier = Modifier.width(Dimens.spacing8))
        Text(
            text = stringResource(R.string.onboarding_permission_granted),
            style = MaterialTheme.typography.titleMedium,
            color = successColor,
        )
    }
}

@Composable
private fun PageIndicator(
    pageCount: Int,
    currentPage: Int,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val primaryColor = MaterialTheme.colorScheme.primary

    Row(
        modifier = modifier.semantics {
            contentDescription = context.getString(
                R.string.onboarding_page_indicator_desc,
                currentPage + 1,
                pageCount,
            )
        },
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(pageCount) { index ->
            val isSelected = index == currentPage
            val color = if (isSelected) {
                primaryColor
            } else {
                MaterialTheme.colorScheme.outline
            }
            val width = if (isSelected) Dimens.pageIndicatorActiveWidth else Dimens.pageIndicatorInactiveWidth

            Box(
                modifier = Modifier
                    .padding(horizontal = Dimens.spacing4)
                    .height(Dimens.pageIndicatorHeight)
                    .width(width)
                    .background(color = color, shape = RoundedCornerShape(Dimens.spacing4)),
            )
        }
    }
}

@Composable
private fun NavigationControls(
    currentPage: Int,
    pageCount: Int,
    canProceed: Boolean,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onGetStarted: () -> Unit,
    onSkip: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = Dimens.paddingMedium),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (currentPage > 0) {
            OutlinedButton(
                onClick = onPrevious,
                shape = RoundedCornerShape(Dimens.buttonCornerRadius),
            ) {
                Text(text = stringResource(R.string.onboarding_back))
            }
        } else {
            Spacer(modifier = Modifier.width(1.dp))
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimens.spacing8),
        ) {
            // Single Skip button available on every page until final setup is complete.
            if (!(currentPage == pageCount - 1 && canProceed)) {
                TextButton(onClick = onSkip) {
                    Text(text = stringResource(R.string.onboarding_skip))
                }
            }

            if (currentPage < pageCount - 1) {
                FilledTonalButton(
                    onClick = onNext,
                    enabled = canProceed,
                    shape = RoundedCornerShape(Dimens.buttonCornerRadius),
                ) {
                    Text(text = stringResource(R.string.onboarding_next))
                }
            } else {
                Button(
                    onClick = onGetStarted,
                    enabled = canProceed,
                    shape = RoundedCornerShape(Dimens.buttonCornerRadius),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                    ),
                ) {
                    Text(text = stringResource(R.string.onboarding_get_started))
                }
            }
        }
    }
}

@Composable
private fun HandWaveIllustration(reducedMotion: Boolean = false) {
    val primaryColor = MaterialTheme.colorScheme.primary
    val infiniteTransition = rememberInfiniteTransition(label = "hand_wave")
    val animatedWaveAngle by infiniteTransition.animateFloat(
        initialValue = -15f,
        targetValue = 15f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 600, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "wave_angle",
    )
    val waveAngle = if (reducedMotion) 0f else animatedWaveAngle

    Canvas(modifier = Modifier.fillMaxSize()) {
        val centerX = size.width / 2f
        val centerY = size.height / 2f
        val handScale = size.minDimension / 280f

        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    primaryColor.copy(alpha = 0.15f),
                    Color.Transparent,
                ),
                center = Offset(centerX, centerY),
                radius = size.minDimension / 2f,
            ),
        )

        rotate(waveAngle, pivot = Offset(centerX, centerY + 60f * handScale)) {
            val palmPath = Path().apply {
                moveTo(centerX, centerY - 40f * handScale)
                lineTo(centerX - 30f * handScale, centerY - 40f * handScale)
                lineTo(centerX - 35f * handScale, centerY + 10f * handScale)
                lineTo(centerX + 35f * handScale, centerY + 10f * handScale)
                lineTo(centerX + 30f * handScale, centerY - 40f * handScale)
                close()
            }

            drawPath(
                path = palmPath,
                color = primaryColor,
                style = Stroke(width = 3f * handScale, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )

            val fingerOffsets = listOf(-20f, -8f, 4f, 16f)
            fingerOffsets.forEach { xOffset ->
                drawLine(
                    color = primaryColor,
                    start = Offset(centerX + xOffset * handScale, centerY - 40f * handScale),
                    end = Offset(centerX + (xOffset - 2f) * handScale, centerY - 70f * handScale),
                    strokeWidth = 3f * handScale,
                    cap = StrokeCap.Round,
                )
            }

            drawLine(
                color = primaryColor,
                start = Offset(centerX - 30f * handScale, centerY - 25f * handScale),
                end = Offset(centerX - 48f * handScale, centerY - 50f * handScale),
                strokeWidth = 3f * handScale,
                cap = StrokeCap.Round,
            )
        }
    }
}

@Composable
private fun CameraIllustration(isGranted: Boolean) {
    val primaryColor = MaterialTheme.colorScheme.primary
    val successColor = MaterialTheme.colorScheme.secondary
    val tint = if (isGranted) successColor else primaryColor

    Canvas(modifier = Modifier.size(Dimens.onboardingIllustrationSize)) {
        val centerX = size.width / 2f
        val centerY = size.height / 2f
        val camScale = size.minDimension / 240f

        drawRoundRect(
            color = tint,
            topLeft = Offset(centerX - 50f * camScale, centerY - 35f * camScale),
            size = Size(100f * camScale, 70f * camScale),
            cornerRadius = CornerRadius(12f * camScale),
            style = Stroke(width = 3f * camScale),
        )

        drawCircle(
            color = tint,
            center = Offset(centerX, centerY),
            radius = 22f * camScale,
            style = Stroke(width = 3f * camScale),
        )

        drawCircle(
            color = tint,
            center = Offset(centerX, centerY),
            radius = 8f * camScale,
        )

        drawRoundRect(
            color = tint,
            topLeft = Offset(centerX - 15f * camScale, centerY - 45f * camScale),
            size = Size(30f * camScale, 12f * camScale),
            cornerRadius = CornerRadius(4f * camScale),
            style = Stroke(width = 2f * camScale),
        )

        if (isGranted) {
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(successColor.copy(alpha = 0.2f), Color.Transparent),
                    center = Offset(centerX, centerY),
                    radius = 60f * camScale,
                ),
            )
        }
    }
}

@Composable
private fun AccessibilityIllustration(isGranted: Boolean) {
    val primaryColor = MaterialTheme.colorScheme.primary
    val successColor = MaterialTheme.colorScheme.secondary
    val tint = if (isGranted) successColor else primaryColor
    val outlineColor = MaterialTheme.colorScheme.outline

    Canvas(modifier = Modifier.size(Dimens.onboardingIllustrationSize)) {
        val centerX = size.width / 2f
        val centerY = size.height / 2f
        val accScale = size.minDimension / 240f

        drawCircle(
            color = tint,
            center = Offset(centerX, centerY),
            radius = 50f * accScale,
            style = Stroke(width = 3f * accScale),
        )

        drawCircle(
            color = tint,
            center = Offset(centerX, centerY - 28f * accScale),
            radius = 8f * accScale,
        )

        drawLine(
            color = tint,
            start = Offset(centerX, centerY - 20f * accScale),
            end = Offset(centerX, centerY + 15f * accScale),
            strokeWidth = 3f * accScale,
            cap = StrokeCap.Round,
        )

        drawLine(
            color = tint,
            start = Offset(centerX - 18f * accScale, centerY - 5f * accScale),
            end = Offset(centerX + 18f * accScale, centerY - 5f * accScale),
            strokeWidth = 3f * accScale,
            cap = StrokeCap.Round,
        )

        drawLine(
            color = tint,
            start = Offset(centerX, centerY + 15f * accScale),
            end = Offset(centerX - 15f * accScale, centerY + 35f * accScale),
            strokeWidth = 3f * accScale,
            cap = StrokeCap.Round,
        )

        drawLine(
            color = tint,
            start = Offset(centerX, centerY + 15f * accScale),
            end = Offset(centerX + 15f * accScale, centerY + 35f * accScale),
            strokeWidth = 3f * accScale,
            cap = StrokeCap.Round,
        )

        drawRoundRect(
            color = tint,
            topLeft = Offset(centerX + 55f * accScale, centerY - 30f * accScale),
            size = Size(50f * accScale, 25f * accScale),
            cornerRadius = CornerRadius(6f * accScale),
            style = Stroke(width = 2f * accScale),
        )

        val toggleX = if (isGranted) centerX + 83f * accScale else centerX + 65f * accScale
        drawCircle(
            color = if (isGranted) successColor else outlineColor,
            center = Offset(toggleX, centerY - 17.5f * accScale),
            radius = 8f * accScale,
        )
    }
}

@Composable
private fun GestureTutorialStep(
    allPermissionsGranted: Boolean,
    reducedMotion: Boolean = false,
) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        GestureTutorialIllustration(reducedMotion = reducedMotion)

        Spacer(modifier = Modifier.height(Dimens.spacing32))

        Text(
            text = stringResource(R.string.onboarding_tutorial_title),
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center,
        )

        Spacer(modifier = Modifier.height(Dimens.spacing12))

        Text(
            text = stringResource(R.string.onboarding_tutorial_subtitle),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )

        Spacer(modifier = Modifier.height(Dimens.spacing24))

        // Gesture list
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(Dimens.spacing12),
        ) {
            GestureItem(
                icon = "✋",
                title = stringResource(R.string.onboarding_tutorial_open_palm_title),
                description = stringResource(R.string.onboarding_tutorial_open_palm_desc),
            )
            GestureItem(
                icon = "👌",
                title = stringResource(R.string.onboarding_tutorial_pinch_title),
                description = stringResource(R.string.onboarding_tutorial_pinch_desc),
            )
            GestureItem(
                icon = "👋",
                title = stringResource(R.string.onboarding_tutorial_swipe_title),
                description = stringResource(R.string.onboarding_tutorial_swipe_desc),
            )
            GestureItem(
                icon = "✌️",
                title = stringResource(R.string.onboarding_tutorial_victory_title),
                description = stringResource(R.string.onboarding_tutorial_victory_desc),
            )
            // Fix (verified E8): eye tracking was invisible until you found
            // it at the bottom of Settings — mention it during onboarding.
            GestureItem(
                icon = "👁",
                title = stringResource(R.string.onboarding_tutorial_eye_title),
                description = stringResource(R.string.onboarding_tutorial_eye_desc),
            )
        }

        Spacer(modifier = Modifier.height(Dimens.spacing32))

        if (!allPermissionsGranted) {
            Text(
                text = stringResource(R.string.onboarding_tutorial_permissions_required),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(Dimens.spacing8))
        }
    }
}

@Composable
private fun GestureItem(
    icon: String,
    title: String,
    description: String,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(Dimens.cardCornerRadius),
            )
            .padding(Dimens.paddingMedium),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = icon,
            style = MaterialTheme.typography.headlineMedium,
        )
        Spacer(modifier = Modifier.width(Dimens.spacing12))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun GestureTutorialIllustration(reducedMotion: Boolean = false) {
    val primaryColor = MaterialTheme.colorScheme.primary
    val successColor = MaterialTheme.colorScheme.secondary
    val infiniteTransition = rememberInfiniteTransition(label = "tutorial")
    val animatedPulseScale by infiniteTransition.animateFloat(
        initialValue = 0.95f,
        targetValue = 1.05f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1500, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pulse_scale",
    )
    val pulseScale = if (reducedMotion) 1f else animatedPulseScale

    Canvas(
        modifier = Modifier
            .size(Dimens.onboardingIllustrationSize)
            .graphicsLayer {
                scaleX = pulseScale
                scaleY = pulseScale
            },
    ) {
        val centerX = size.width / 2f
        val centerY = size.height / 2f
        val scale = size.minDimension / 240f

        // Outer glow
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    primaryColor.copy(alpha = 0.2f),
                    Color.Transparent,
                ),
                center = Offset(centerX, centerY),
                radius = size.minDimension / 2f,
            ),
        )

        // Hand outline (open palm)
        val palmPath = Path().apply {
            moveTo(centerX, centerY - 40f * scale)
            lineTo(centerX - 30f * scale, centerY - 40f * scale)
            lineTo(centerX - 35f * scale, centerY + 10f * scale)
            lineTo(centerX + 35f * scale, centerY + 10f * scale)
            lineTo(centerX + 30f * scale, centerY - 40f * scale)
            close()
        }

        drawPath(
            path = palmPath,
            color = primaryColor,
            style = Stroke(width = 3f * scale, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )

        // Fingers
        val fingerOffsets = listOf(-20f, -8f, 4f, 16f)
        fingerOffsets.forEach { xOffset ->
            drawLine(
                color = primaryColor,
                start = Offset(centerX + xOffset * scale, centerY - 40f * scale),
                end = Offset(centerX + (xOffset - 2f) * scale, centerY - 70f * scale),
                strokeWidth = 3f * scale,
                cap = StrokeCap.Round,
            )
        }

        // Thumb
        drawLine(
            color = primaryColor,
            start = Offset(centerX - 30f * scale, centerY - 25f * scale),
            end = Offset(centerX - 48f * scale, centerY - 50f * scale),
            strokeWidth = 3f * scale,
            cap = StrokeCap.Round,
        )

        // Gesture indicators (small circles around hand)
        val indicatorRadius = 4f * scale
        val indicatorDistance = 80f * scale
        val angles = listOf(0f, 90f, 180f, 270f)

        angles.forEach { angle ->
            val radians = Math.toRadians(angle.toDouble())
            val x = centerX + indicatorDistance * Math.cos(radians).toFloat()
            val y = centerY + indicatorDistance * Math.sin(radians).toFloat()

            drawCircle(
                color = successColor,
                radius = indicatorRadius,
                center = Offset(x, y),
            )
        }
    }
}
