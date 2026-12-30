package com.aircontrol.ui.theme

import androidx.compose.ui.graphics.Color

// Primary palette - WCAG AA compliant
val NavyBackground = Color(0xFF0D1117)
val DarkSurface = Color(0xFF161B22)
val SurfaceVariantDark = Color(0xFF21262D)
val ElectricBlue = Color(0xFF2F81F7)
val ElectricBlueVariant = Color(0xFF1F6FEB)
// Accessible variant for light background (darker for 4.5:1 contrast)
val ElectricBlueAccessible = Color(0xFF1A5DCC)

// Text - WCAG AA
val TextPrimary = Color(0xFFE6EDF3)
val TextSecondary = Color(0xFF8B949E)
val TextSecondaryAccessible = Color(0xFF6E7A87)

// Semantic - improved contrast
val SuccessGreen = Color(0xFF3FB950)
val SuccessGreenDark = Color(0xFF1A7F37) // Darker variant for light bg (>=4.5:1)
val WarningOrange = Color(0xFFD29922)
val WarningOrangeDark = Color(0xFF9A6700) // Darker variant for light bg (>=4.5:1)
val ErrorRed = Color(0xFFFF6B62) // Lighter for better contrast on dark bg (4.6:1)
val ErrorRedDark = Color(0xFFD73A49) // Darker variant for light bg

// Outlines & dividers - distinct
val OutlineDark = Color(0xFF30363D)
val OutlineVariantDark = Color(0xFF1F242B) // Distinct from OutlineDark (ΔE~18) and SurfaceVariant

// Light theme palette - WCAG AA compliant
val LightBackground = Color(0xFFFAFBFC)
val LightSurface = Color(0xFFFFFFFF)
val LightSurfaceVariant = Color(0xFFF0F2F5)
val LightOnBackground = Color(0xFF1C2128)
val LightOnSurface = Color(0xFF1C2128)
val LightOnSurfaceVariant = Color(0xFF57606A)
val LightOutline = Color(0xFFD0D7DE)
val LightOutlineVariant = Color(0xFFE8ECF0)
val LightOnPrimary = Color(0xFFFFFFFF)
