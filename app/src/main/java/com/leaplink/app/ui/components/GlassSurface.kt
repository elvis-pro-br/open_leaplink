package com.leaplink.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp
import com.leaplink.app.ui.theme.LeapPillShape
import com.leaplink.app.ui.theme.LeapTheme

/**
 * The one translucent surface the whole app is built from.
 *
 * Readability is engineered, not hoped for: the panel fill carries most of its
 * opacity from the glass token (0.90 night / 0.95 day), a faint top-to-bottom
 * darkening lifts text off the brightest part of the backdrop, and a 1dp
 * specular top edge plus hairline border make it read as a pane of glass. There
 * is intentionally **no** RenderEffect/backdrop blur — that is a full-screen
 * offscreen pass per frame, the one cost we refuse while a decoder runs.
 *
 * Content color is pinned to [onSurface] so any text/icon dropped inside is
 * legible without each call site restating it.
 */
@Composable
fun GlassSurface(
    modifier: Modifier = Modifier,
    shape: Shape = MaterialTheme.shapes.large,
    contentPadding: PaddingValues = PaddingValues(LeapTheme.metrics.panelPadding),
    tone: GlassTone = GlassTone.Panel,
    content: @Composable () -> Unit,
) {
    val glass = LeapTheme.glass
    val fill = when (tone) {
        GlassTone.Panel -> glass.panel
        GlassTone.Soft -> glass.panelSoft
        GlassTone.Pill -> glass.pill
    }
    Box(
        modifier = modifier
            .clip(shape)
            // Base translucency.
            .background(fill)
            // Vertical sheen: brighter top, calmer bottom — seats text.
            .background(
                Brush.verticalGradient(
                    listOf(glass.highlight, Color.Transparent, Color.Transparent),
                )
            )
            .border(BorderStroke(1.dp, glass.border), shape)
    ) {
        CompositionLocalProvider(
            LocalContentColor provides MaterialTheme.colorScheme.onSurface
        ) {
            Box(Modifier.padding(contentPadding)) { content() }
        }
    }
}

/** Convenience for status pills / floating chips over live video. */
@Composable
fun GlassPill(
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
    content: @Composable () -> Unit,
) = GlassSurface(
    modifier = modifier,
    shape = LeapPillShape,
    contentPadding = contentPadding,
    tone = GlassTone.Pill,
    content = content,
)

enum class GlassTone { Panel, Soft, Pill }
