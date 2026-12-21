package com.leaplink.app.access

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.leaplink.app.MainActivity
import com.leaplink.app.activation.ActivationManager
import com.leaplink.app.activation.ActivationState
import com.leaplink.app.diagnostics.OalLog
import com.leaplink.app.ui.theme.LeapLinkTheme
import kotlinx.coroutines.launch

/**
 * Ponto de entrada do app. A interface principal só é criada depois da ativação.
 *
 * - **Antes de tudo:** o [TermsOfUse], com aceite tácito, uma vez por versão do termo.
 * - **Primeiro uso:** tela de Bem-vindo que ativa a licença (por baixo: gera as
 *   chaves no Keystore, fala com o servidor e importa a identidade de acessório).
 * - **Já ativado:** encaminha direto para a [MainActivity]; a revalidação roda em
 *   segundo plano e só aparece aqui se o acesso for **revogado** ou se passarem
 *   72h sem validação (bloqueio).
 */
class VinGateActivity : ComponentActivity() {
    private var opening = false
    private var termsAccepted by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runCatching { OalLog.init(packageManager.getPackageInfo(packageName, 0).versionName ?: "?") }
        ActivationManager.initialize(applicationContext)
        termsAccepted = TermsOfUse.accepted(this)
        setContent {
            LeapLinkTheme {
                val state by ActivationManager.state.collectAsState()
                if (!termsAccepted) {
                    Terms()
                    return@LeapLinkTheme
                }
                when (state) {
                    is ActivationState.Active -> { enterApp(); Loading() }
                    ActivationState.Loading -> Loading()
                    ActivationState.Activating -> Loading("Ativando licença…")
                    is ActivationState.NeedsActivation -> Welcome(state as ActivationState.NeedsActivation)
                    ActivationState.Revoked -> ErrorScreen(
                        "Acesso revogado",
                        "O acesso deste veículo ao LeapLink foi revogado. Fale com o suporte para reativar.")
                    ActivationState.Blocked -> ErrorScreen(
                        "Reative a conexão",
                        "O LeapLink não valida a licença há mais de 72 horas. Conecte o veículo à internet " +
                            "para revalidar e voltar a usar.",
                        retry = true)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!ActivationManager.allowed) ActivationManager.retry()
    }

    private fun enterApp() {
        if (opening || isFinishing || isDestroyed) return
        opening = true
        val grants = intent.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
            Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
        startActivity(Intent(intent).setClass(this, MainActivity::class.java).apply {
            flags = grants or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        })
        finish()
    }

    @Composable
    private fun Loading(message: String? = null) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator()
                message?.let { Text(it, Modifier.padding(top = 20.dp), color = MaterialTheme.colorScheme.onBackground) }
            }
        }
    }

    @Composable
    private fun Terms() {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(32.dp),
                verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                Text(TermsOfUse.TITLE, Modifier.semantics { heading() },
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground, textAlign = TextAlign.Center)
                Column(Modifier.padding(top = 20.dp).widthIn(max = 560.dp)) {
                    TermsOfUse.ITEMS.forEach {
                        Text("• $it", Modifier.padding(top = 10.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Text(TermsOfUse.TACIT, Modifier.padding(top = 20.dp).widthIn(max = 560.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onBackground, textAlign = TextAlign.Center)
                Button(
                    onClick = {
                        TermsOfUse.accept(this@VinGateActivity)
                        OalLog.i(TAG, "termo de uso v${TermsOfUse.VERSION} aceito")
                        termsAccepted = true
                    },
                    modifier = Modifier.padding(top = 24.dp).fillMaxWidth().widthIn(max = 320.dp)) {
                    Text("Continuar")
                }
            }
        }
    }

    @Composable
    private fun Welcome(state: ActivationState.NeedsActivation) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(32.dp),
                verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Bem-vindo ao LeapLink", style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground, textAlign = TextAlign.Center)
                Text(
                    "Para usar o LeapLink neste veículo é preciso ativar a sua licença. " +
                        "A ativação acontece uma única vez e prepara o veículo para espelhar o seu telefone.",
                    Modifier.padding(top = 16.dp).widthIn(max = 460.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                state.vin?.let {
                    Text("VIN: $it", Modifier.padding(top = 12.dp),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                state.message?.let {
                    Text(it, Modifier.padding(top = 16.dp).widthIn(max = 460.dp),
                        color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center)
                }
                Button(onClick = { lifecycleScope.launch { ActivationManager.activate() } },
                    modifier = Modifier.padding(top = 28.dp).fillMaxWidth().widthIn(max = 320.dp)) {
                    Text("Ativar licença")
                }
            }
        }
    }

    @Composable
    private fun ErrorScreen(title: String, body: String, retry: Boolean = false) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally) {
                Text(title, style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center)
                Text(body, Modifier.padding(top = 16.dp).widthIn(max = 460.dp),
                    color = MaterialTheme.colorScheme.onBackground, textAlign = TextAlign.Center)
                if (retry) Button(onClick = { ActivationManager.retry() }, modifier = Modifier.padding(top = 28.dp)) {
                    Text("Tentar agora")
                }
            }
        }
    }

    private companion object {
        const val TAG = "VinGate"
    }
}
