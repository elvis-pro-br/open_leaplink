package com.leaplink.app.ui.projection

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.leaplink.app.ui.protocol.ProtocolIcon
import kotlinx.coroutines.delay

/** Por quanto tempo o aviso fica na tela. */
private const val NOTICE_MS = 10_000L

/**
 * Aviso curto de que um celular entrou no cabo com outra projeção no ar.
 *
 * Não bloqueia nada nem pergunta: some sozinho. Quem quiser trocar toca nele;
 * quem só plugou para carregar não perde a projeção. Aparece uma vez por
 * celular plugado — o mesmo aparelho no cabo não volta a avisar.
 */
@Composable
internal fun CableWaitingNotice(
    waiting: CableWaitingPhone?,
    onSwitch: (CableWaitingPhone) -> Unit,
    modifier: Modifier = Modifier,
) {
    var shownFor by remember { mutableStateOf<String?>(null) }
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(waiting?.deviceName) {
        val key = waiting?.deviceName
        if (key == null) {
            visible = false
            shownFor = null
            return@LaunchedEffect
        }
        if (key == shownFor) return@LaunchedEffect
        shownFor = key
        visible = true
        delay(NOTICE_MS)
        visible = false
    }
    AnimatedVisibility(
        visible = visible && waiting != null,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier,
    ) {
        val phone = waiting ?: return@AnimatedVisibility
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
            contentColor = MaterialTheme.colorScheme.onSurface,
            shadowElevation = 6.dp,
            modifier = Modifier
                .clickable {
                    visible = false
                    onSwitch(phone)
                }
                .testTag("cableWaitingNotice"),
        ) {
            Row(
                Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ProtocolIcon(
                    protocol = phone.projects,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(24.dp),
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    "${phone.name} conectado no cabo · toque para projetar",
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
        }
    }
}
