package com.leaplink.app.ui.protocol

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.leaplink.app.protocol.ProtocolKind

/**
 * A linha abaixo das abas quando a aba selecionada não conecta.
 *
 * Diz o que falta, não "em breve": o que falta é diferente em cada protocolo
 * e é essa frase que responde "por que não funciona" sem abrir diagnóstico.
 * Nada é renderizado para uma aba ligada.
 */
@Composable
fun ProtocolPendingNote(
    kind: ProtocolKind,
    modifier: Modifier = Modifier,
) {
    if (kind.enabled) return
    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag("protocolPendingNote_${kind.name}"),
    ) {
        Text(
            text = "${kind.label} ainda não projeta",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = kind.pendingReason,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
