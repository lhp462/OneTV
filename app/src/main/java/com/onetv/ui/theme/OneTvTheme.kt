package com.onetv.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

data class BrowsingStyle(
    val smooth: Boolean = false,
    val largeText: Boolean = false,
    val dense: Boolean = false,
    val dynamicBackdrop: Boolean = true
)

val LocalBrowsingStyle = staticCompositionLocalOf { BrowsingStyle() }

/**
 * Restrained Cinema Neutral Palette inspired by Apple tvOS / Infuse.
 * Neutral obsidian greys keep movie artwork colors faithful without neon tinting.
 */
object OneTvColors {
    val BackgroundDeep = Color(0xFF09090B)
    val BackgroundElevated = Color(0xFF121215)
    val GlassSurface = Color(0xCC16161A)
    val GlassSurfaceLight = Color(0x1AFFFFFF)
    val GlassBorder = Color(0x18FFFFFF)
    val GlassBorderStrong = Color(0x38FFFFFF)

    val FocusFill = Color(0xFFF4F4F5)
    val FocusInk = Color(0xFF09090B)
    val FocusRing = Color(0xFFF8FAFC)

    // Warm cinema amber for ratings, DoVi tags & playback progress
    val AccentGold = Color(0xFFF59E0B)
    val AccentWarm = Color(0xFFEAB308)
    val StatusOnline = Color(0xFF22C55E)

    // Compatibility aliases mapped to restrained cinema tones
    val AccentViolet = Color(0xFFF4F4F5)
    val AccentEmerald = Color(0xFFEAB308)
    val AccentCyan = Color(0xFFE4E4E7)

    val TextPrimary = Color(0xFFFAFAFA)
    val TextSecondary = Color(0xFFA1A1AA)
    val TextMuted = Color(0xFF71717A)
    val Danger = Color(0xFFEF4444)
}

private val DarkScheme = darkColorScheme(
    primary = OneTvColors.FocusFill,
    secondary = OneTvColors.AccentGold,
    tertiary = OneTvColors.TextSecondary,
    background = OneTvColors.BackgroundDeep,
    surface = OneTvColors.BackgroundElevated,
    onPrimary = OneTvColors.FocusInk,
    onSecondary = Color.Black,
    onBackground = OneTvColors.TextPrimary,
    onSurface = OneTvColors.TextPrimary
)

@Composable
fun OneTvTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkScheme,
        content = content
    )
}
