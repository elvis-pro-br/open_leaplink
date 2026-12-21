package com.leaplink.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.leaplink.app.session.ProjectionArbiter
import com.leaplink.app.ui.components.GlassSurface
import com.leaplink.app.ui.components.GlassTone
import com.leaplink.app.ui.projection.ActiveProjection
import com.leaplink.app.ui.projection.ActiveProjectionInfo
import com.leaplink.app.ui.projection.CableWaitingPhone
import androidx.compose.material3.OutlinedButton
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import com.leaplink.app.ui.protocol.ProtocolIcon
import kotlinx.coroutines.delay

/**
 * Qual projeção está ativa, com o botão de encerrá-la; ou que não há nenhuma.
 * Com vários aparelhos na memória, o botão sozinho não dizia o que encerrava.
 */
@Composable
internal fun ActiveProjectionCard(
    holder: ProjectionArbiter.Owner?,
    info: ActiveProjectionInfo?,
    onEnd: () -> Unit,
    /** Celular no cabo esperando; com ele, o cartão oferece a troca. */
    waiting: CableWaitingPhone? = null,
    onSwitch: (CableWaitingPhone) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    GlassSurface(
        modifier = modifier.testTag("activeProjectionCard"),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        tone = GlassTone.Soft,
    ) {
        if (holder == null && info == null) {
            Text(
                "Nenhuma projeção ativa no momento.",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("activeProjectionNone"),
            )
            return@GlassSurface
        }
        // O "há N min" anda sozinho com a tela aberta.
        var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
        LaunchedEffect(Unit) {
            while (true) {
                delay(15_000)
                now = System.currentTimeMillis()
            }
        }
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (info != null) {
                ProtocolIcon(
                    protocol = info.projects,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(64.dp),
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    info?.name ?: "Projeção em andamento",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("activeProjectionName"),
                )
                if (info != null) {
                    Text(
                        ActiveProjection.statusLine(info, now),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    ActiveProjection.technicalLine(info)?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            FilledTonalButton(
                onClick = onEnd,
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                ),
                modifier = Modifier.heightIn(min = 56.dp).testTag("endProjection"),
            ) {
                Text("Encerrar projeção")
            }
        }
        // Um celular plugado não derruba a projeção de pé; a troca fica aqui.
        if (waiting != null) {
            OutlinedButton(
                onClick = { onSwitch(waiting) },
                modifier = Modifier.heightIn(min = 56.dp).testTag("switchToCablePhone"),
            ) {
                ProtocolIcon(
                    protocol = waiting.projects,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text("Alternar para ${waiting.name} pelo cabo")
            }
        }
        }
    }
}
