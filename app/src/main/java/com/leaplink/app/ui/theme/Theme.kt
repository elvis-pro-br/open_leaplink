package com.leaplink.app.ui.theme

import android.app.Activity
import android.content.res.Configuration
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

/**
 * LeapLink theme. One switch flips the entire app day/night: the head unit
 * reports its mode through [Configuration.uiMode] (see
 * MainActivity.onConfigurationChanged), Compose re-reads it via
 * [LocalConfiguration], and every color — Material slots *and* the custom glass/
 * backdrop tokens — is chosen from that single boolean here.
 *
 * Renomeado de OpenAutoLinkTheme na 0.3.3: o nome do projeto de origem
 * sobrevivia no dex e no manifesto, e este fork se apresenta como outro
 * app. O comentario antigo dizia que o nome ficava para o diff com o
 * upstream
 * lineage stay recognizable.
 *
 * @param dark forces a mode; null (default) follows the head unit.
 * @param accent cor principal escolhida pelo usuário; null é o verde
 *   original. Ver [ThemeAccent].
 */
@Composable
fun LeapLinkTheme(
    dark: Boolean? = null,
    accent: ThemeAccent? = null,
    content: @Composable () -> Unit,
) {
    val configuration = LocalConfiguration.current
    val isDark = dark ?: ((configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) !=
        Configuration.UI_MODE_NIGHT_NO)

    val colorScheme = androidx.compose.runtime.remember(isDark, accent) {
        (if (isDark) LeapDarkColors else LeapLightColors).retint(accent)
    }
    val glass = androidx.compose.runtime.remember(isDark, accent) {
        (if (isDark) NightGlass else DayGlass).retint(accent)
    }
    val backdrop = androidx.compose.runtime.remember(isDark, accent) {
        (if (isDark) NightBackdrop else DayBackdrop).retint(accent)
    }

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as Activity).window
            @Suppress("DEPRECATION")
            window.statusBarColor = android.graphics.Color.TRANSPARENT
            @Suppress("DEPRECATION")
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
            WindowCompat.getInsetsController(window, view).apply {
                // Icons contrast against the backdrop, which is dark at night,
                // light by day — so light-appearance bars track !isDark.
                isAppearanceLightStatusBars = !isDark
                isAppearanceLightNavigationBars = !isDark
            }
        }
    }

    CompositionLocalProvider(
        LocalLeapGlass provides glass,
        LocalLeapBackdrop provides backdrop,
        LocalLeapMetrics provides LeapMetrics(),
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = LeapTypography,
            shapes = LeapShapes,
            content = content,
        )
    }
}

/** Ergonomic accessors so screens read `LeapTheme.glass` instead of the locals. */
object LeapTheme {
    val glass: LeapGlass
        @Composable get() = LocalLeapGlass.current
    val backdrop: LeapBackdrop
        @Composable get() = LocalLeapBackdrop.current
    val metrics: LeapMetrics
        @Composable get() = LocalLeapMetrics.current
}
