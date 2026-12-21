package com.leaplink.app.ui.projection

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.leaplink.app.R
import com.leaplink.app.protocol.ProtocolKind
import kotlinx.coroutines.delay

/**
 * A tela vazia enquanto o vídeo não tem imagem: o ícone do protocolo pulsando no centro,
 * em vez de preto (C10, 23/10/2026). Entre a conexão (ou a troca de tela cheia) e o
 * primeiro quadro bom passam de 3 a 7 s, e a tela preta parada parecia travamento.
 *
 * Só com a tela vazia ([com.leaplink.app.video.VideoStats.pictureShown] falso): com uma
 * imagem congelada fica o aviso pequeno do rodapé, para não cobrir o que já se vê.
 */
@Composable
internal fun ProjectionWaitOverlay(
    protocol: ProtocolKind,
    /** A conexão já mostrou imagem antes: a espera é de um reinício do vídeo. */
    resuming: Boolean,
    /**
     * O decodificador de hardware da central travou ([com.leaplink.app.video.VideoCodecHealth]):
     * só reiniciar a central devolve a imagem, e a espera não diz isso sozinha.
     */
    videoStuck: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val pulse = rememberInfiniteTransition(label = "espera")
    val scale by pulse.animateFloat(
        initialValue = 1f, targetValue = 1.08f, label = "escala",
        animationSpec = infiniteRepeatable(tween(PULSE_MS, easing = FastOutSlowInEasing), RepeatMode.Reverse),
    )
    val alpha by pulse.animateFloat(
        initialValue = 0.7f, targetValue = 1f, label = "opacidade",
        animationSpec = infiniteRepeatable(tween(PULSE_MS, easing = FastOutSlowInEasing), RepeatMode.Reverse),
    )
    var waitedS by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        val since = System.currentTimeMillis()
        while (true) {
            delay(1_000)
            waitedS = (System.currentTimeMillis() - since) / 1000
        }
    }
    val name = when (protocol) {
        ProtocolKind.CARPLAY -> "CarPlay"
        else -> "Android Auto"
    }
    Box(
        modifier.fillMaxSize().background(Color.Black).testTag("projectionWaitOverlay"),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Image(
                painterResource(if (protocol == ProtocolKind.CARPLAY) R.drawable.ic_carplay else R.drawable.ic_android_auto),
                contentDescription = name,
                modifier = Modifier.size(256.dp).scale(scale).alpha(alpha),
            )
            Spacer(Modifier.height(32.dp))
            Text(
                if (resuming) "Ajustando a imagem…" else "Conectando ao $name…",
                fontSize = 28.sp, fontWeight = FontWeight.Medium, color = Color.White,
            )
            if (videoStuck) {
                Spacer(Modifier.height(12.dp))
                Text(
                    "O vídeo da central travou. Reinicie a central para voltar a ter imagem.",
                    fontSize = 22.sp, fontWeight = FontWeight.Medium, color = Color(0xFFFFB74D),
                    modifier = Modifier.testTag("projectionVideoStuck"),
                )
            } else if (waitedS >= 5) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "Aguardando a imagem do celular há $waitedS s",
                    fontSize = 20.sp, color = Color(0xFFB0B0B0),
                )
            }
        }
    }
}

private const val PULSE_MS = 600
