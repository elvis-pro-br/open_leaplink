package com.leaplink.app.ui.protocol

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import com.leaplink.app.R
import com.leaplink.app.protocol.ProtocolKind

/**
 * O ícone de cada protocolo: as marcas coloridas do Android Auto e do CarPlay (as
 * mesmas do painel do motorista, vindas do AutoPlay) e o pendrive para o adaptador.
 *
 * Numa lista única, ordenada por última conexão, o ícone é o que separa os três; as
 * marcas guardam as próprias cores, então [tint] só vale para o pendrive.
 */
@Composable
fun ProtocolIcon(
    protocol: ProtocolKind,
    contentDescription: String?,
    tint: Color,
    modifier: Modifier = Modifier,
) {
    when (protocol) {
        ProtocolKind.ANDROID_AUTO -> Icon(
            painter = painterResource(R.drawable.ic_android_auto),
            contentDescription = contentDescription,
            tint = Color.Unspecified,
            modifier = modifier,
        )
        ProtocolKind.CARPLAY -> Icon(
            painter = painterResource(R.drawable.ic_carplay),
            contentDescription = contentDescription,
            tint = Color.Unspecified,
            modifier = modifier,
        )
        ProtocolKind.CARLINKIT -> Icon(
            imageVector = Icons.Filled.Usb,
            contentDescription = contentDescription,
            tint = tint,
            modifier = modifier,
        )
    }
}
