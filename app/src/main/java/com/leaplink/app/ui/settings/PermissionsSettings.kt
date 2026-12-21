package com.leaplink.app.ui.settings

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.leaplink.app.AppPermissions
import com.leaplink.app.diagnostics.OalLog

/**
 * O que falta de permissão e um botão para pedir de novo.
 *
 * A abertura do app pede cada permissão uma vez só. Quem negou, ou concedeu "só
 * desta vez", ficava sem microfone e sem localização até reinstalar. Depois de
 * duas recusas o Android não mostra mais o pedido; aí o botão leva aos ajustes do
 * app, se a central tiver essa tela.
 */
@Composable
internal fun PermissionsSettings() {
    val context = LocalContext.current
    var missing by remember { mutableStateOf(AppPermissions.missing(context)) }
    var blocked by remember { mutableStateOf(false) }
    var settingsFailed by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        missing = AppPermissions.missing(context)
        onPauseOrDispose { }
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
        missing = AppPermissions.missing(context)
        val denied = results.filterValues { !it }.keys
        val activity = context.findActivity()
        // Negada sem justificativa a mostrar: o Android nem abriu o pedido.
        blocked = denied.isNotEmpty() && denied.none { activity?.shouldShowRequestPermissionRationale(it) == true }
        OalLog.i("Permissions", "pedido pelas configurações: concedidas=${results.filterValues { it }.keys} " +
            "negadas=$denied semPedido=$blocked")
    }

    SettingTitle("Permissões", "${AppPermissions.PURPOSE} No pedido, escolha \"Permitir durante o uso do app\": " +
        "\"Só desta vez\" vale só até o app fechar.")
    val labels = missing.map(AppPermissions::label).distinct()
    Text(
        if (labels.isEmpty()) "Todas concedidas." else "Faltando: ${labels.joinToString(", ")}.",
        style = MaterialTheme.typography.bodyLarge,
        modifier = Modifier.testTag("permissionsStatus"),
    )
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Button(
                onClick = {
                    settingsFailed = false
                    launcher.launch(AppPermissions.required())
                },
                modifier = Modifier.height(56.dp).testTag("requestPermissionsButton"),
            ) { Text("Pedir permissões novamente") }
            if (blocked) {
                TextButton(
                    onClick = { settingsFailed = !openAppSettings(context) },
                    modifier = Modifier.height(56.dp).testTag("openAppSettingsButton"),
                ) { Text("Abrir ajustes do app") }
            }
        }
        if (blocked) {
            Text(
                if (settingsFailed) "A central não abriu os ajustes do app. Reinstalar o LeapLink faz o Android pedir de novo."
                else "O Android não mostra mais o pedido depois de duas recusas: conceda nos ajustes do app.",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

private fun openAppSettings(context: Context): Boolean = runCatching {
    context.startActivity(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
    true
}.getOrElse {
    OalLog.w("Permissions", "ajustes do app indisponíveis=${it.javaClass.simpleName}")
    false
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
