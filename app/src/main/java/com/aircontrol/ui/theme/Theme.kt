package com.aircontrol.ui.theme

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

private val DarkColorScheme = darkColorScheme(
    primary = ElectricBlue,
    onPrimary = NavyBackground,
    primaryContainer = ElectricBlueVariant,
    onPrimaryContainer = TextPrimary,
    secondary = SuccessGreen,
    onSecondary = NavyBackground,
    secondaryContainer = SuccessGreen.copy(alpha = 0.15f),
    onSecondaryContainer = SuccessGreen,
    tertiary = WarningOrange,
    onTertiary = NavyBackground,
    tertiaryContainer = WarningOrange.copy(alpha = 0.15f),
    onTertiaryContainer = WarningOrange,
    error = ErrorRed,
    onError = NavyBackground,
    errorContainer = ErrorRed.copy(alpha = 0.15f),
    onErrorContainer = ErrorRed,
    background = NavyBackground,
    onBackground = TextPrimary,
    surface = DarkSurface,
    onSurface = TextPrimary,
    surfaceVariant = SurfaceVariantDark,
    onSurfaceVariant = TextSecondary,
    outline = OutlineDark,
    outlineVariant = OutlineVariantDark,
    inverseSurface = TextPrimary,
    inverseOnSurface = NavyBackground,
)

private val LightColorScheme = lightColorScheme(
    primary = ElectricBlueAccessible,
    onPrimary = LightOnPrimary,
    primaryContainer = ElectricBlueAccessible.copy(alpha = 0.12f),
    onPrimaryContainer = ElectricBlueAccessible,
    secondary = SuccessGreenDark,
    onSecondary = LightOnPrimary,
    secondaryContainer = SuccessGreenDark.copy(alpha = 0.12f),
    onSecondaryContainer = SuccessGreenDark,
    tertiary = WarningOrangeDark,
    onTertiary = LightOnPrimary,
    tertiaryContainer = WarningOrangeDark.copy(alpha = 0.12f),
    onTertiaryContainer = WarningOrangeDark,
    error = ErrorRedDark,
    onError = LightOnPrimary,
    errorContainer = ErrorRedDark.copy(alpha = 0.12f),
    onErrorContainer = ErrorRedDark,
    background = LightBackground,
    onBackground = LightOnBackground,
    surface = LightSurface,
    onSurface = LightOnSurface,
    surfaceVariant = LightSurfaceVariant,
    onSurfaceVariant = LightOnSurfaceVariant,
    outline = LightOutline,
    outlineVariant = LightOutlineVariant,
    inverseSurface = NavyBackground,
    inverseOnSurface = TextPrimary,
)

@Composable
fun AirControlTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit,
) {
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkColorScheme
        else -> LightColorScheme
    }

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val activity = view.context as? Activity ?: return@SideEffect
            val window = activity.window
            val insetsController = WindowCompat.getInsetsController(window, view)
            // Dark theme: light icons on dark background (isAppearanceLight = false)
            // Light theme: dark icons on light background (isAppearanceLight = true)
            insetsController.isAppearanceLightStatusBars = !darkTheme
            insetsController.isAppearanceLightNavigationBars = !darkTheme
        }
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = AirControlTypography,
        content = content,
    )
}
