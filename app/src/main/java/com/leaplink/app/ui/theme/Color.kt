package com.leaplink.app.ui.theme

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color

/**
 * LeapLink palette — LeapOS-inspired "nature" identity: emerald/teal accent over
 * deep forest neutrals at night, misty sage over near-white by day.
 *
 * Nothing here hardcodes a text color. Text colors come from the ColorScheme so a
 * single theme switch flips the whole app day/night (the head unit pushes that
 * state; see MainActivity.onConfigurationChanged).
 */

// ── Accent ramp (shared identity, tuned per mode for contrast) ────────────────
private val Emerald200 = Color(0xFFA8EFD9)
private val Emerald300 = Color(0xFF6FE3C0)
private val Emerald400 = Color(0xFF35D0A5) // night accent
private val Emerald600 = Color(0xFF0E8F74)
private val Emerald700 = Color(0xFF0B6E59) // day accent
private val Emerald900 = Color(0xFF07302A)
private val EmeraldInk = Color(0xFF04150F)

// ── Sage / secondary ─────────────────────────────────────────────────────────
private val Sage300 = Color(0xFF9CD3C0)
private val Sage700 = Color(0xFF3D6B5C)

// ── Warm tertiary (warnings, highlights — reads as "sand/amber" on green) ────
private val Sand300 = Color(0xFFE8C48E)
private val Sand700 = Color(0xFF8A6124)

// ── Status ───────────────────────────────────────────────────────────────────
internal val LeapGreenOk = Color(0xFF4ADE9B)
internal val LeapAmberWarn = Color(0xFFE8B45C)
internal val LeapRedError = Color(0xFFFF6B6B)
private val RedDark = Color(0xFFB3261E)

// ── Night neutrals (green-cast near-black; never pure #000 except video) ─────
private val NightBg = Color(0xFF050C0A)
private val NightSurface = Color(0xFF0B1513)
private val NightSurfaceHi = Color(0xFF13211E)
private val NightOn = Color(0xFFEAF4F0)
private val NightOnVariant = Color(0xFFA9C0B8)
private val NightOutline = Color(0xFF2A3B36)

// ── Day neutrals ─────────────────────────────────────────────────────────────
private val DayBg = Color(0xFFEBF2EF)
private val DaySurface = Color(0xFFF7FBF9)
private val DaySurfaceHi = Color(0xFFFFFFFF)
private val DayOn = Color(0xFF0A1F1A)
private val DayOnVariant = Color(0xFF47605A)
private val DayOutline = Color(0xFFBCCFC9)

internal val LeapDarkColors = darkColorScheme(
    primary = Emerald400,
    onPrimary = EmeraldInk,
    primaryContainer = Emerald900,
    onPrimaryContainer = Emerald200,
    inversePrimary = Emerald700,
    secondary = Sage300,
    onSecondary = EmeraldInk,
    secondaryContainer = Color(0xFF1C332C),
    onSecondaryContainer = Sage300,
    tertiary = Sand300,
    onTertiary = Color(0xFF2A1D05),
    tertiaryContainer = Color(0xFF3A2A0C),
    onTertiaryContainer = Sand300,
    background = NightBg,
    onBackground = NightOn,
    surface = NightSurface,
    onSurface = NightOn,
    surfaceVariant = NightSurfaceHi,
    onSurfaceVariant = NightOnVariant,
    surfaceContainerLowest = Color(0xFF060E0C),
    surfaceContainerLow = Color(0xFF0A1311),
    surfaceContainer = NightSurface,
    surfaceContainerHigh = NightSurfaceHi,
    surfaceContainerHighest = Color(0xFF1A2925),
    inverseSurface = Color(0xFFE6F1ED),
    inverseOnSurface = Color(0xFF14201D),
    outline = NightOutline,
    outlineVariant = Color(0xFF1E2C28),
    error = LeapRedError,
    onError = Color(0xFF2B0A08),
    errorContainer = Color(0xFF4A1512),
    onErrorContainer = Color(0xFFFFD9D6),
    scrim = Color(0xFF000000),
)

internal val LeapLightColors = lightColorScheme(
    primary = Emerald700,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFBFEEDF),
    onPrimaryContainer = Color(0xFF02231C),
    inversePrimary = Emerald300,
    secondary = Sage700,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFD3E9E1),
    onSecondaryContainer = Color(0xFF13302A),
    tertiary = Sand700,
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFF6E3C4),
    onTertiaryContainer = Color(0xFF2B1D04),
    background = DayBg,
    onBackground = DayOn,
    surface = DaySurface,
    onSurface = DayOn,
    surfaceVariant = Color(0xFFDDE8E4),
    onSurfaceVariant = DayOnVariant,
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF2F8F5),
    surfaceContainer = DaySurface,
    surfaceContainerHigh = DaySurfaceHi,
    surfaceContainerHighest = Color.White,
    inverseSurface = Color(0xFF14201D),
    inverseOnSurface = Color(0xFFEAF4F0),
    outline = DayOutline,
    outlineVariant = Color(0xFFCEDED8),
    error = RedDark,
    onError = Color.White,
    errorContainer = Color(0xFFF9DEDC),
    onErrorContainer = Color(0xFF410E0B),
    scrim = Color(0xFF000000),
)
