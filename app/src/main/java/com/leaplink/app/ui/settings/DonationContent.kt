package com.leaplink.app.ui.settings

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.leaplink.app.BuildConfig
import com.leaplink.app.diagnostics.DiagnosticLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val POLL_INTERVAL_MS = 4_000L
// A cobrança vale 60 minutos no servidor; depois disso, para de consultar.
private const val POLL_LIMIT_MS = 60 * 60_000L

private sealed interface DonationUi {
    data object Choosing : DonationUi
    data class Creating(val amount: Int) : DonationUi
    data class Waiting(val charge: DonationCharge, val qr: ImageBitmap) : DonationUi
    data class Approved(val amount: Int) : DonationUi
    data class Failed(val message: String) : DonationUi
}

/** Doação Pix ao JailLeap, embutida na aba Sobre. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DonationContent(
    client: DonationClient = remember { DonationClient(BuildConfig.DONATION_ENDPOINT) },
) {
    var ui by remember { mutableStateOf<DonationUi>(DonationUi.Choosing) }
    val scope = rememberCoroutineScope()

    fun start(amount: Int) {
        ui = DonationUi.Creating(amount)
        scope.launch {
            val result = withContext(Dispatchers.IO) { client.create(amount) }
            ui = result.fold(
                onSuccess = { charge ->
                    // Sem copia e cola no carro: sem a imagem não há como pagar.
                    decodeQr(charge.qrPngBase64)?.let { DonationUi.Waiting(charge, it) }
                        ?: DonationUi.Failed("Não foi possível mostrar o QR Code. Tente de novo.")
                },
                onFailure = {
                    DiagnosticLog.w("donation", "Donation charge failed: ${it.javaClass.simpleName}")
                    DonationUi.Failed(failureMessage(it))
                },
            )
        }
    }

    Column(Modifier.fillMaxWidth().testTag("donationContent"),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Apoie o JailLeap", style = MaterialTheme.typography.titleLarge)
        Text("O LeapLink é desenvolvido de forma independente pela equipe JailLeap, sem " +
            "patrocínio de montadora. Cada doação ajuda a bancar os custos do " +
            "desenvolvimento — servidor, aparelhos e centrais para teste, ferramentas e as " +
            "horas dedicadas ao projeto — e acelera a chegada de novas versões, correções " +
            "e recursos para toda a comunidade Leapmotor.",
            style = MaterialTheme.typography.bodyLarge)

        when (val state = ui) {
            DonationUi.Choosing -> {
                Text("Escolha um valor para gerar o QR Code Pix:",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    DONATION_AMOUNTS.forEach { amount ->
                        FilledTonalButton(onClick = { start(amount) },
                            modifier = Modifier.heightIn(min = 56.dp).testTag("donate_$amount")) {
                            Text(formatReais(amount), style = MaterialTheme.typography.titleMedium)
                        }
                    }
                }
            }
            is DonationUi.Creating -> Text("Gerando o Pix de ${formatReais(state.amount)}…",
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            is DonationUi.Waiting -> WaitingForPix(state, client,
                onApproved = { ui = DonationUi.Approved(state.charge.amount) },
                onExpired = { ui = DonationUi.Failed("O QR Code expirou. Gere um novo para doar.") },
                onCancel = { ui = DonationUi.Choosing })
            is DonationUi.Approved -> ThankYouBanner(state.amount,
                onDonateAgain = { ui = DonationUi.Choosing })
            is DonationUi.Failed -> {
                Text(state.message, style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("donationError")
                        .semantics { liveRegion = LiveRegionMode.Polite })
                TextButton(onClick = { ui = DonationUi.Choosing },
                    modifier = Modifier.heightIn(min = 56.dp)) { Text("Tentar de novo") }
            }
        }
    }
}

/**
 * Agradecimento depois que o servidor confirmou o Pix no Mercado Pago (pelo
 * webhook ou pela consulta). Um bloco só para o leitor de tela, lido inteiro e
 * anunciado de forma assertiva assim que aparece.
 */
@Composable
private fun ThankYouBanner(amount: Int, onDonateAgain: () -> Unit) {
    LaunchedEffect(amount) { DiagnosticLog.i("donation", "Donation approved: R$ $amount") }
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
        modifier = Modifier.fillMaxWidth().testTag("donationApproved")
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Assertive },
    ) {
        Row(Modifier.padding(20.dp), horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Favorite, contentDescription = null, modifier = Modifier.size(48.dp))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Obrigado pela doação!", style = MaterialTheme.typography.headlineSmall)
                Text(thankYouMessage(amount), style = MaterialTheme.typography.bodyLarge)
                Text("Equipe JailLeap", style = MaterialTheme.typography.titleSmall)
            }
        }
    }
    TextButton(onClick = onDonateAgain,
        modifier = Modifier.heightIn(min = 56.dp).testTag("donationAgain")) { Text("Fazer outra doação") }
}

internal fun thankYouMessage(amount: Int): String =
    "Recebemos seus ${formatReais(amount)}. Sua doação ajuda a bancar e acelerar o " +
        "desenvolvimento do LeapLink para toda a comunidade Leapmotor."

@Composable
private fun WaitingForPix(
    state: DonationUi.Waiting,
    client: DonationClient,
    onApproved: () -> Unit,
    onExpired: () -> Unit,
    onCancel: () -> Unit,
) {
    val charge = state.charge

    LaunchedEffect(charge.id) {
        val started = System.currentTimeMillis()
        while (System.currentTimeMillis() - started < POLL_LIMIT_MS) {
            delay(POLL_INTERVAL_MS)
            // Falha de rede numa consulta não encerra a espera: tenta na próxima.
            when (withContext(Dispatchers.IO) { client.status(charge.id) }.getOrNull()) {
                DonationStatus.APPROVED -> { onApproved(); return@LaunchedEffect }
                DonationStatus.EXPIRED, DonationStatus.FAILED -> { onExpired(); return@LaunchedEffect }
                DonationStatus.PENDING, null -> Unit
            }
        }
        onExpired()
    }

    Text("Pix de ${formatReais(charge.amount)} para JailLeap. Aponte a câmera do " +
        "celular para o QR Code, pelo aplicativo do seu banco. A confirmação aparece aqui " +
        "sozinha assim que o pagamento cair.",
        style = MaterialTheme.typography.bodyLarge)
    Image(bitmap = state.qr,
        contentDescription = "QR Code Pix de ${formatReais(charge.amount)} para JailLeap",
        modifier = Modifier.size(260.dp).testTag("donationQr"))
    TextButton(onClick = onCancel,
        modifier = Modifier.heightIn(min = 56.dp).testTag("donationCancel")) { Text("Cancelar") }
    Text("Aguardando o pagamento…", style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

private fun decodeQr(base64: String): ImageBitmap? = runCatching {
    val bytes = Base64.decode(base64, Base64.DEFAULT)
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
}.getOrNull()

internal fun formatReais(amount: Int): String = "R$ $amount,00"

internal fun failureMessage(error: Throwable): String = when ((error as? DonationHttpException)?.code) {
    429 -> "Muitas tentativas seguidas. Aguarde alguns minutos e tente de novo."
    502, 503 -> "O Mercado Pago não respondeu agora. Tente de novo em instantes."
    null -> "Sem conexão com o servidor de doações. Verifique a internet da central."
    else -> "Não foi possível gerar o Pix agora. Tente de novo em instantes."
}
