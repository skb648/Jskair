package com.aircontrol.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.progressSemantics
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aircontrol.R

/**
 * Animated power button with a rotating gradient ring when active.
 *
 * States:
 * - Active: Green ring, gradient rotates continuously, pulsing glow
 * - Paused: Orange ring, no rotation, static
 * - Off: Red ring, no rotation, dimmed
 */
@Composable
fun AnimatedPowerButton(
    isActive: Boolean,
    isPaused: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 120.dp,
    contentDescription: String = stringResource(R.string.power_toggle_default_cd),
    reducedMotion: Boolean = false,
) {
    val shouldRotate = isActive && !isPaused && !reducedMotion
    val rotation = if (shouldRotate) {
        val infiniteTransition = rememberInfiniteTransition(label = "power_rotation")
        val value by infiniteTransition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 2000, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "power_ring_rotation",
        )
        value
    } else {
        0f
    }

    val ringColor = when {
        isActive && !isPaused -> MaterialTheme.colorScheme.secondary
        isPaused -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.error
    }

    val secondaryColor = when {
        isActive && !isPaused -> MaterialTheme.colorScheme.primary
        isPaused -> MaterialTheme.colorScheme.tertiary.copy(alpha = 0.5f)
        else -> MaterialTheme.colorScheme.error.copy(alpha = 0.3f)
    }

    val inactiveIconColor = MaterialTheme.colorScheme.onSurfaceVariant
    val stateLabel = when {
        isActive && !isPaused -> stringResource(R.string.power_state_active)
        isPaused -> stringResource(R.string.power_state_paused)
        else -> stringResource(R.string.power_state_off)
    }

    Box(
        modifier = modifier
            .size(size)
            .semantics {
                this.contentDescription = contentDescription
                this.stateDescription = stateLabel
                this.toggleableState = if (isActive && !isPaused) ToggleableState.On else ToggleableState.Off
            }
            .clickable(
                role = Role.Switch,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        // Rotating gradient ring
        Canvas(modifier = Modifier.size(size)) {
            val d = this.size.minDimension
            val strokeWidth = d * 0.08f
            val arcSize = Size(d - strokeWidth, d - strokeWidth)
            val topLeft = Offset((this.size.width - arcSize.width) / 2f, (this.size.height - arcSize.height) / 2f)

            if (isActive && !isPaused) {
                rotate(rotation) {
                    drawArc(
                        brush = Brush.sweepGradient(
                            colors = listOf(
                                ringColor,
                                secondaryColor,
                                ringColor.copy(alpha = 0.3f),
                                ringColor,
                            ),
                            center = center,
                        ),
                        startAngle = 0f,
                        sweepAngle = 360f,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = strokeWidth, cap = StrokeCap.Round),
                    )
                }

                // Glow effect
                if (!reducedMotion) {
                    drawArc(
                        color = ringColor.copy(alpha = 0.15f),
                        startAngle = 0f,
                        sweepAngle = 360f,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = strokeWidth * 2.5f, cap = StrokeCap.Round),
                    )
                }
            } else {
                // Static ring when off or paused
                drawArc(
                    color = ringColor.copy(alpha = 0.6f),
                    startAngle = 135f,
                    sweepAngle = 270f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokeWidth, cap = StrokeCap.Round),
                )
            }
        }

        // Power icon in center (IEC 60417: gap centered at 12 o'clock around the stem)
        Canvas(modifier = Modifier.size(size * 0.4f)) {
            val d = this.size.minDimension
            val stroke = d * 0.10f
            val iconSize = (d - stroke) * 0.46f
            val iconColor = if (isActive) ringColor else inactiveIconColor

            // Vertical stem at 12 o'clock
            drawLine(
                color = iconColor,
                start = Offset(center.x, center.y - iconSize),
                end = Offset(center.x, center.y - iconSize * 0.2f),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )

            // Sweep -45° -> +225° so the 90° opening stays at 12 o'clock (-90°)
            drawArc(
                color = iconColor,
                startAngle = -45f,
                sweepAngle = 270f,
                useCenter = false,
                topLeft = Offset(center.x - iconSize, center.y - iconSize),
                size = Size(iconSize * 2f, iconSize * 2f),
                style = Stroke(width = stroke, cap = StrokeCap.Round),
            )
        }
    }
}
