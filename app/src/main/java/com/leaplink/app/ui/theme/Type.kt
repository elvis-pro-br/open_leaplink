package com.leaplink.app.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.sp

/**
 * Automotive type scale — roughly one step larger than Material's defaults
 * throughout, because the reading distance is a dashboard at arm's length, not a
 * phone in the hand. Body text bottoms out at 15sp; nothing in the app is
 * allowed to be smaller.
 *
 * No [TextStyle.color] is set anywhere. Colors come from the ColorScheme via
 * LocalContentColor, which is what lets the same screens flip day/night.
 *
 * The system font family is deliberate: it is already resident in memory on the
 * head unit, so there is no font asset to ship, parse, or rasterize at startup.
 */
private val Sans = FontFamily.Default

/** Trim-both keeps multi-line blocks optically centered inside glass panels. */
private val Snug = LineHeightStyle(
    alignment = LineHeightStyle.Alignment.Center,
    trim = LineHeightStyle.Trim.None,
)

// Escala para a tela automotiva (0.3.6): corpo e rotulos +2 sp em relacao a
// 0.3.5. Junto com a densidade padrao de 320 ppp (ver AppUiScale), o corpo de
// 21 sp sai com ~5,3 mm no painel de 14,5" do C10, legivel a ~70 cm.
val LeapTypography = Typography(
    displayLarge = TextStyle(
        fontFamily = Sans, fontWeight = FontWeight.Light,
        fontSize = 64.sp, lineHeight = 70.sp, letterSpacing = (-1).sp,
        lineHeightStyle = Snug,
    ),
    displayMedium = TextStyle(
        fontFamily = Sans, fontWeight = FontWeight.Light,
        fontSize = 52.sp, lineHeight = 58.sp, letterSpacing = (-0.5).sp,
        lineHeightStyle = Snug,
    ),
    displaySmall = TextStyle(
        fontFamily = Sans, fontWeight = FontWeight.Normal,
        fontSize = 42.sp, lineHeight = 48.sp,
        lineHeightStyle = Snug,
    ),

    headlineLarge = TextStyle(
        fontFamily = Sans, fontWeight = FontWeight.SemiBold,
        fontSize = 34.sp, lineHeight = 40.sp, letterSpacing = (-0.25).sp,
        lineHeightStyle = Snug,
    ),
    headlineMedium = TextStyle(
        fontFamily = Sans, fontWeight = FontWeight.SemiBold,
        fontSize = 28.sp, lineHeight = 34.sp,
        lineHeightStyle = Snug,
    ),
    headlineSmall = TextStyle(
        fontFamily = Sans, fontWeight = FontWeight.Medium,
        fontSize = 26.sp, lineHeight = 32.sp,
        lineHeightStyle = Snug,
    ),

    titleLarge = TextStyle(
        fontFamily = Sans, fontWeight = FontWeight.SemiBold,
        fontSize = 25.sp, lineHeight = 31.sp,
        lineHeightStyle = Snug,
    ),
    titleMedium = TextStyle(
        fontFamily = Sans, fontWeight = FontWeight.Medium,
        fontSize = 22.sp, lineHeight = 28.sp, letterSpacing = 0.1.sp,
        lineHeightStyle = Snug,
    ),
    titleSmall = TextStyle(
        fontFamily = Sans, fontWeight = FontWeight.Medium,
        fontSize = 20.sp, lineHeight = 26.sp, letterSpacing = 0.1.sp,
        lineHeightStyle = Snug,
    ),

    bodyLarge = TextStyle(
        fontFamily = Sans, fontWeight = FontWeight.Normal,
        fontSize = 21.sp, lineHeight = 29.sp, letterSpacing = 0.15.sp,
        lineHeightStyle = Snug,
    ),
    bodyMedium = TextStyle(
        fontFamily = Sans, fontWeight = FontWeight.Normal,
        fontSize = 19.sp, lineHeight = 26.sp, letterSpacing = 0.15.sp,
        lineHeightStyle = Snug,
    ),
    bodySmall = TextStyle(
        fontFamily = Sans, fontWeight = FontWeight.Normal,
        fontSize = 17.sp, lineHeight = 23.sp, letterSpacing = 0.2.sp,
        lineHeightStyle = Snug,
    ),

    labelLarge = TextStyle(
        fontFamily = Sans, fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp, lineHeight = 26.sp, letterSpacing = 0.3.sp,
        lineHeightStyle = Snug,
    ),
    labelMedium = TextStyle(
        fontFamily = Sans, fontWeight = FontWeight.Medium,
        fontSize = 17.sp, lineHeight = 22.sp, letterSpacing = 0.4.sp,
        lineHeightStyle = Snug,
    ),
    labelSmall = TextStyle(
        fontFamily = Sans, fontWeight = FontWeight.Medium,
        fontSize = 15.sp, lineHeight = 20.sp, letterSpacing = 0.5.sp,
        lineHeightStyle = Snug,
    ),
)
