package com.leaplink.app.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.leaplink.app.ui.projection.ProjectionScreen
import com.leaplink.app.ui.projection.ProjectionViewModel
import com.leaplink.app.ui.settings.SettingsScreen
import com.leaplink.app.ui.settings.SettingsViewModel
import com.leaplink.app.ui.settings.SafeAreaEditorScreen

object AppDestinations {
    const val PROJECTION = "projection"
    const val SETTINGS = "settings"
    const val DIAGNOSTICS = "diagnostics"
    const val SAFE_AREA_EDITOR = "safe_area_editor"
}

@Composable
fun AppNavHost(navController: NavHostController = rememberNavController()) {
    // Share ViewModels across screens
    val settingsViewModel: SettingsViewModel = viewModel()
    val projectionViewModel: ProjectionViewModel = viewModel()

    NavHost(
        navController = navController,
        startDestination = AppDestinations.PROJECTION
    ) {
        composable(AppDestinations.PROJECTION) {
            val projectionUiState by projectionViewModel.uiState.collectAsStateWithLifecycle()
            val activeProjection by projectionViewModel.activeProjection.collectAsStateWithLifecycle()
            val cableWaitingPhone by projectionViewModel.cableWaitingPhone.collectAsStateWithLifecycle()

            ProjectionScreen(
                viewModel = projectionViewModel,
                onNavigateToSettings = {
                    // Legacy — no longer used, settings are an overlay now
                },
                onReconnect = { settingsViewModel.saveAndReconnect() },
                settingsOverlay = { onBack, onShowDiagnostics ->
                    SettingsScreen(
                        viewModel = settingsViewModel,
                        sessionState = projectionUiState.sessionState,
                        onSaveAndConnect = {
                            settingsViewModel.saveAndReconnect()
                            onBack()
                        },
                        onBack = onBack,
                        onNavigateToDiagnostics = onShowDiagnostics,
                        onNavigateToSafeAreaEditor = {
                            navController.navigate(AppDestinations.SAFE_AREA_EDITOR)
                        },
                        activeProjection = activeProjection,
                        cableWaitingPhone = cableWaitingPhone,
                        onSwitchToCablePhone = projectionViewModel::switchToCablePhone,
                    )
                },
                diagnosticsOverlay = { _ -> },
            )
        }
        composable(AppDestinations.SAFE_AREA_EDITOR) {
            val uiState by settingsViewModel.uiState.collectAsStateWithLifecycle()
            SafeAreaEditorScreen(
                initialTop = uiState.safeAreaTop,
                initialBottom = uiState.safeAreaBottom,
                initialLeft = uiState.safeAreaLeft,
                initialRight = uiState.safeAreaRight,
                displayMode = uiState.displayMode,
                onDone = { top, bottom, left, right ->
                    settingsViewModel.updateSafeAreaInsets(top, bottom, left, right)
                    navController.popBackStack()
                },
                onBack = { navController.popBackStack() },
            )
        }
    }
}
