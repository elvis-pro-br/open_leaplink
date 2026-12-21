package com.leaplink.app.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Design tokens that Material3's ColorScheme has no slot for: the translucent
 * "glass" panels, the procedural nature backdrop, and the automotive sizing
 * scale.
 *
 * All three are [Immutable] and published through [staticCompositionLocalOf], so
 * reading them costs nothing at runtime and never triggers recomposition — they
 * only change when the theme itself flips day/night.
 */

/**
 * Translucent panel colors.
 *
 * Alpha is chosen for *reading over a gradient*, not for maximum effect: panels
 * that carry body text sit at ~0.88 so small text keeps its contrast ratio, and
 * only decorative chrome (pills, scrims) goes more transparent. There is
 * deliberately no [android.graphics.RenderEffect] blur anywhere — a real
 * backdrop blur costs a full-screen offscreen pass every frame, which is the one
 * thing this head unit cannot spare while a video decoder is running.
 */
@Immutable
data class LeapGlass(
    /** Primary reading surface: dialogs, settings panels, sheets. */
    val panel: Color,
    /** Nested/secondary blocks inside a panel. */
    val panelSoft: Color,
    /** Light chrome over live video: status pills, floating buttons. */
    val pill: Color,
    /** Hairline edge that separates glass from the backdrop. */
    val border: Color,
    /** Stronger edge for focused/selected glass. */
    val borderStrong: Color,
    /** Top-edge specular highlight that makes glass read as glass. */
    val highlight: Color,
    /** Full-screen dim behind a modal. */
    val scrim: Color,
)

/**
 * Stops for the procedural nature backdrop drawn by
 * [com.leaplink.app.ui.components.NatureBackdrop].
 *
 * A gradient instead of a photograph: no asset bytes in the APK, no bitmap
 * decode, no memory held for a full-screen image, and it stays sharp at any
 * head-unit resolution.
 */
@Immutable
data class LeapBackdrop(
    val skyTop: Color,
    val skyMid: Color,
    val horizon: Color,
    /** Aurora (night) / sun haze (day) radial bloom. */
    val glow: Color,
    val hillFar: Color,
    val hillMid: Color,
    val hillNear: Color,
    val vignette: Color,
)

/**
 * Sizing scale for a dashboard reached at arm's length, often in motion.
 *
 * [touchMin] is 64dp rather than Material's 48dp: the baseline target is tuned
 * for a phone held in the hand, not for a passenger stabbing at a dash over a
 * speed bump. [touchComfortable] is 76dp, the AAOS minimum for primary
 * controls. Raised in 0.3.6 for the C10's 14.5" 2560×1440 panel (see AppUiScale).
 */
@Immutable
data class LeapMetrics(
    val touchMin: Dp = 64.dp,
    val touchComfortable: Dp = 76.dp,
    val iconSmall: Dp = 22.dp,
    val icon: Dp = 30.dp,
    val iconLarge: Dp = 40.dp,
    val gutter: Dp = 24.dp,
    val panelPadding: Dp = 24.dp,
    val itemSpacing: Dp = 14.dp,
    val sectionSpacing: Dp = 28.dp,
    val hairline: Dp = 1.dp,
)

internal val NightGlass = LeapGlass(
    panel = Color(0xE60A1512),       // 90% — body text over gradient
    panelSoft = Color(0x990F1D19),   // 60% — nested blocks
    pill = Color(0xB3060F0D),        // 70% — chrome over video
    border = Color(0x1FFFFFFF),
    borderStrong = Color(0x4D35D0A5),
    highlight = Color(0x14FFFFFF),
    scrim = Color(0xB3000714),
)

internal val DayGlass = LeapGlass(
    panel = Color(0xF2F9FCFA),       // 95% — light glass needs more body
    panelSoft = Color(0xB3EDF4F1),
    pill = Color(0xCCF7FBF9),
    border = Color(0x1F0A1F1A),
    borderStrong = Color(0x590B6E59),
    highlight = Color(0x66FFFFFF),
    scrim = Color(0x591B2E28),
)

/** Night: deep forest under a teal aurora. */
internal val NightBackdrop = LeapBackdrop(
    skyTop = Color(0xFF02100F),
    skyMid = Color(0xFF05201C),
    horizon = Color(0xFF0A3029),
    glow = Color(0xFF136E5C),
    hillFar = Color(0xFF07231F),
    hillMid = Color(0xFF051A17),
    hillNear = Color(0xFF030F0D),
    vignette = Color(0xFF000000),
)

/** Day: misty sage valley under a hazy sky. */
internal val DayBackdrop = LeapBackdrop(
    skyTop = Color(0xFFCFE4DC),
    skyMid = Color(0xFFDFEDE6),
    horizon = Color(0xFFEFF5F0),
    glow = Color(0xFFFFFFFF),
    hillFar = Color(0xFFB9D2C7),
    hillMid = Color(0xFFA3C4B6),
    hillNear = Color(0xFF8FB5A5),
    vignette = Color(0xFF3C5A50),
)

val LocalLeapGlass = staticCompositionLocalOf { NightGlass }
val LocalLeapBackdrop = staticCompositionLocalOf { NightBackdrop }
val LocalLeapMetrics = staticCompositionLocalOf { LeapMetrics() }
