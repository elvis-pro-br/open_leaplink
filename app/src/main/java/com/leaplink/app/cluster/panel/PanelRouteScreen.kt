package com.leaplink.app.cluster.panel

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.leaplink.app.navigation.DistanceFormatter
import java.util.Calendar
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * A tela "Navegação" do painel do motorista: a próxima manobra com o ícone grande, a
 * distância e a rua, as faixas quando o celular manda, e a chegada no rodapé. Os dados
 * vêm de [PanelRoute], iguais para o Android Auto e o CarPlay.
 */
@Composable
internal fun RouteScreen(route: PanelRoute.Route) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(20.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(28.dp)) {
            Box(contentAlignment = Alignment.Center) {
                Icon(painterResource(route.icon), contentDescription = null,
                    tint = MaterialTheme.colorScheme.onBackground, modifier = Modifier.size(180.dp))
                // A saída da rotatória sobre o ícone, num círculo no canto.
                route.roundaboutExit?.let { exit ->
                    Box(
                        Modifier.align(Alignment.TopEnd).size(52.dp)
                            .background(MaterialTheme.colorScheme.primary, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("$exit", fontSize = 28.sp, fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onPrimary)
                    }
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(route.distance, fontSize = 56.sp, fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground, maxLines = 1)
                if (route.road.isNotBlank()) {
                    Text(route.road, fontSize = 30.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (route.lanes.isNotEmpty()) Lanes(route.lanes)
        arrivalLine(route)?.let {
            Text(it, fontSize = 26.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
    }
}

/** As faixas lado a lado: a indicada em destaque, as outras apagadas. */
@Composable
private fun Lanes(lanes: List<PanelRoute.Lane>) {
    val strong = MaterialTheme.colorScheme.onBackground
    val weak = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
    Row(
        Modifier.background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
            androidx.compose.foundation.shape.RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        lanes.take(MAX_LANES).forEach { lane ->
            LaneArrows(lane.anglesDeg, if (lane.recommended) strong else weak)
        }
    }
}

/** Uma faixa: a haste sobe do pé e cada direção permitida sai do meio dela, com a ponta. */
@Composable
private fun LaneArrows(anglesDeg: List<Int>, color: Color) {
    Canvas(Modifier.size(width = 48.dp, height = 64.dp)) {
        val stroke = Stroke(width = 6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val base = Offset(size.width / 2, size.height - 4.dp.toPx())
        val mid = Offset(size.width / 2, size.height * 0.55f)
        val reach = size.height * 0.42f
        val head = 10.dp.toPx()
        drawLine(color, base, mid, stroke.width, StrokeCap.Round)
        anglesDeg.distinct().forEach { angle ->
            // 0° em frente; negativo à esquerda. O retorno (±180) desce do meio.
            val radians = (angle.coerceIn(-180, 180) - 90) * PI / 180
            val tip = Offset(mid.x + (reach * cos(radians)).toFloat(), mid.y + (reach * sin(radians)).toFloat())
            drawLine(color, mid, tip, stroke.width, StrokeCap.Round)
            val left = radians + PI * 0.8
            val right = radians - PI * 0.8
            val arrow = Path().apply {
                moveTo(tip.x + (head * cos(left)).toFloat(), tip.y + (head * sin(left)).toFloat())
                lineTo(tip.x, tip.y)
                lineTo(tip.x + (head * cos(right)).toFloat(), tip.y + (head * sin(right)).toFloat())
            }
            drawPath(arrow, color, style = stroke)
        }
    }
}

/** "Chegada 14:32 · 12 min · 8,4 km", com o que o celular mandou; `null` sem nada. */
private fun arrivalLine(route: PanelRoute.Route): String? {
    val parts = mutableListOf<String>()
    route.remainingSeconds?.let { seconds ->
        val arrival = Calendar.getInstance().apply { add(Calendar.SECOND, seconds.toInt()) }
        parts += "Chegada %02d:%02d".format(arrival.get(Calendar.HOUR_OF_DAY), arrival.get(Calendar.MINUTE))
        val minutes = (seconds + 59) / 60
        parts += if (minutes >= 60) "${minutes / 60} h %02d min".format(minutes % 60) else "$minutes min"
    }
    route.remainingMeters?.let { parts += DistanceFormatter.format(it.toInt(), unitPref = com.leaplink.app.cluster.ClusterNavigationState.distanceUnits) }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

/** O quadrado do painel cabe umas oito faixas no tamanho de cima. */
private const val MAX_LANES = 8
