package com.leaplink.app.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.leaplink.app.input.KeyCaptureBus
import com.leaplink.app.input.KeyRemapParser
import com.leaplink.app.input.LeapOsWheelPolicy
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@Composable
internal fun LeapOsWheelSettings(viewModel: SettingsViewModel, serializedMap: String) {
    var target by remember { mutableStateOf<Pair<Int, String>?>(null) }
    var captured by remember { mutableStateOf<Int?>(null) }
    val mappings = remember(serializedMap) { KeyRemapParser.parse(serializedMap) }
    SettingTitle("Controles do volante", "Para atribuir um botão, mantenha a projeção conectada, escolha a função " +
        "e pressione o botão do volante. O volume é controlado pela central, inclusive fora da projeção.")
    listOf(87 to "Próxima faixa", 88 to "Faixa anterior", 85 to "Reproduzir / pausar", 84 to "Assistente de voz").forEach { action ->
        TextButton(onClick = { captured = null; target = action }) { Text(action.second) }
    }
    if (mappings.isNotEmpty()) TextButton(onClick = { viewModel.updateKeyRemap("") }) { Text("Restaurar botões padrão") }
    target?.let { selected ->
        DisposableEffect(selected) {
            val listener: (Int) -> Unit = { captured = it }
            KeyCaptureBus.listener = listener
            onDispose { if (KeyCaptureBus.listener === listener) KeyCaptureBus.listener = null }
        }
        AlertDialog(
            onDismissRequest = { target = null },
            title = { Text(selected.second) },
            text = {
                Column {
                    DialogKeyCaptureWindowHook()
                    Text(captured?.let { code ->
                        if (code in 20_001..20_011) "Botão LeapOS: ${LeapOsWheelPolicy.actionName(code - LeapOsWheelPolicy.KEY_BASE)}"
                        else "Botão: ${android.view.KeyEvent.keyCodeToString(code)}"
                    } ?: "Pressione o botão desejado.")
                }
            },
            confirmButton = {
                TextButton(enabled = captured != null, onClick = {
                    val code = captured ?: return@TextButton
                    val updated = mappings + (code to selected.first)
                    viewModel.updateKeyRemap(JsonObject(updated.mapKeys { it.key.toString() }.mapValues { JsonPrimitive(it.value) }).toString())
                    target = null
                }) { Text("Salvar") }
            },
            dismissButton = { TextButton(onClick = { target = null }) { Text("Cancelar") } },
        )
    }
}

@Composable
internal fun DialogKeyCaptureWindowHook() {
    val dialogView = androidx.compose.ui.platform.LocalView.current
    DisposableEffect(dialogView) {
        val provider = com.leaplink.app.input.findDialogWindowProvider(dialogView)
        val window = provider?.window
        val original = window?.callback
        val callback = if (original != null) {
            object : android.view.Window.Callback by original {
                override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
                    if (com.leaplink.app.input.KeyCaptureBus.handle(event,
                            consume = com.leaplink.app.session.SessionManager.instanceOrNull()?.isProjectionInputActive() == true)) return true
                    return original.dispatchKeyEvent(event)
                }
            }
        } else {
            null
        }
        if (window != null && callback != null) {
            window.callback = callback
        }
        onDispose {
            if (window != null && callback != null && window.callback === callback) {
                window.callback = original
            }
        }
    }
}
