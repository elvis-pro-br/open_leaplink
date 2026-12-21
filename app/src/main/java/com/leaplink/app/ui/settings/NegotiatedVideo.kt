package com.leaplink.app.ui.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.leaplink.app.cluster.panel.ClusterStatus
import com.leaplink.app.protocol.ProtocolKind
import com.leaplink.app.video.ProjectionDensity

/**
 * O que a conexão de agora estabeleceu de fato: a resolução do vídeo que chega e o DPI
 * anunciado para ela.
 *
 * O usuário escolhe resolução e DPI, mas a conexão pode mudar: o celular sem fio só
 * aceita 1280×720, a automática escolhe pela tela. Com a projeção no ar, o seletor de
 * resolução e o controle de DPI mostram estes valores (23/10/2026); a escolha salva
 * continua valendo para a próxima conexão.
 */
internal data class NegotiatedVideo(val width: Int, val height: Int, val dpi: Int?)

/** A conexão de [protocol] no ar, pelo decoder do app; `null` sem ela ou pelo adaptador. */
@Composable
internal fun negotiatedVideo(protocol: ProtocolKind): NegotiatedVideo? {
    val active by ClusterStatus.active.collectAsState()
    val density by ProjectionDensity.announced.collectAsState()
    val info = active ?: return null
    // Pelo adaptador (AutoKit) quem negocia é ele; não há o que mostrar aqui.
    if (info.projects != protocol || info.adapterName != null || !info.streaming || info.videoWidth <= 0) return null
    return NegotiatedVideo(info.videoWidth, info.videoHeight, ProjectionDensity.dpiFor(density, info.videoWidth))
}

/** "Na conexão atual: 1280×720 · 200 ppp (escolhido: Automática)". */
@Composable
internal fun NegotiatedNote(negotiated: NegotiatedVideo, chosenLabel: String?) {
    val dpi = negotiated.dpi?.let { " · $it ppp" } ?: ""
    val chosen = chosenLabel?.let { " (escolhido: $it)" } ?: ""
    Text(
        "Na conexão atual: ${negotiated.width}×${negotiated.height}$dpi$chosen",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.primary,
    )
}
