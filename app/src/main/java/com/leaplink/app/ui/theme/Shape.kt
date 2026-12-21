package com.leaplink.app.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.unit.dp

/**
 * Generous, consistent rounding. Large radii read as "soft glass" and match the
 * rounded language of the stock head-unit UI; the scale is wide enough that a
 * pill, a panel and a dialog are visually distinct without any border needed.
 */
val LeapShapes = Shapes(
    extraSmall = RoundedCornerShape(10.dp),
    small = RoundedCornerShape(14.dp),
    medium = RoundedCornerShape(20.dp),
    large = RoundedCornerShape(28.dp),
    extraLarge = RoundedCornerShape(36.dp),
)

/** Fully rounded — status pills, floating buttons, chips. */
val LeapPillShape = RoundedCornerShape(percent = 50)
