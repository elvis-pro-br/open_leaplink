package com.leaplink.app.carlinkit.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.leaplink.app.carlinkit.CarlinkitDongleInfo
import com.leaplink.app.carlinkit.CarlinkitEntry
import com.leaplink.app.carlinkit.CarlinkitSettings
import com.leaplink.app.carlinkit.protocol.CarlinkitDongleName

/**
 * O conteúdo da aba "AutoKit" nas configurações.
 *
 * Mora no pacote do dongle: a tela de configurações só a coloca na aba. As
 * escolhas valem na próxima conexão e, o que o firmware aceita com a sessão de
 * pé (áudio, microfone, banda), na hora.
 */
@Composable
fun CarlinkitSettingsSection(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val options by CarlinkitSettings.get(context).options.collectAsStateWithLifecycle()
    val dongle by CarlinkitSettings.get(context).dongle.collectAsStateWithLifecycle()
    val dongleName = CarlinkitEntry.dongleName() ?: dongle.bluetoothName

    Column(modifier = modifier.fillMaxWidth().testTag("carlinkitSettings"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val pairingInfo = "O celular pareia com o AutoKit, não com o carro: no Bluetooth do celular, " +
            "procure ${dongleName?.let { "\"$it\"" } ?: "o adaptador"} e conecte. Depois disso ele conecta " +
            "sozinho, sem fio."
        NetworkInfo(dongle, pairingInfo)
        SwitchRow(
            title = "Conectar automaticamente",
            description = "O AutoKit chama o último celular pareado assim que é ligado.",
            checked = options.autoConnect,
            tag = "carlinkitAutoConnect",
        ) { on -> CarlinkitEntry.updateOptions(context) { it.copy(autoConnect = on) } }
        ChoiceRow(
            title = "Áudio",
            options = listOf("Pelo AutoKit" to false, "Pelo Bluetooth do carro" to true),
            selected = options.audioViaBluetooth,
            tag = "carlinkitAudio",
        ) { bt -> CarlinkitEntry.updateOptions(context) { it.copy(audioViaBluetooth = bt) } }
        ChoiceRow(
            title = "Microfone",
            options = listOf("Da central" to false, "Do celular" to true),
            selected = options.phoneMic,
            tag = "carlinkitMic",
        ) { phone -> CarlinkitEntry.updateOptions(context) { it.copy(phoneMic = phone) } }
        ChoiceRow(
            title = "Wi-Fi do AutoKit",
            options = listOf("5 GHz" to false, "2,4 GHz" to true),
            selected = options.wifi24GHz,
            tag = "carlinkitWifi",
        ) { band24 -> CarlinkitEntry.updateOptions(context) { it.copy(wifi24GHz = band24) } }
        ChoiceRow(
            title = "Quadros por segundo",
            options = listOf("60" to 60, "30" to 30),
            selected = options.fps,
            tag = "carlinkitFps",
            note = "Vale na próxima conexão.",
        ) { fps -> CarlinkitEntry.updateOptions(context) { it.copy(fps = fps) } }
    }
}

/**
 * Rede, Bluetooth e senha do AutoKit, só para leitura. A senha só aparece aqui:
 * o celular a recebe do dongle pelo Bluetooth, ninguém precisa digitar.
 */
@Composable
private fun NetworkInfo(dongle: CarlinkitDongleInfo, pairingInfo: String) {
    val pending = dongle.renamedTo
    val note = if (pending != null) " (passa a valer quando o AutoKit reiniciar)" else ""
    Column(Modifier.fillMaxWidth().testTag("carlinkitNetwork"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        com.leaplink.app.ui.settings.SettingTitle("Rede do AutoKit", pairingInfo)
        InfoLine("Rede Wi-Fi", (pending ?: dongle.wifiName)?.plus(note) ?: "aparece quando o AutoKit conectar")
        InfoLine("Bluetooth", (pending ?: dongle.bluetoothName)?.plus(note) ?: "aparece quando o AutoKit conectar")
        InfoLine("Senha do Wi-Fi", CarlinkitDongleName.DEFAULT_WIFI_PASSWORD)
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Text("$label: $value", style = MaterialTheme.typography.bodyLarge)
}

@Composable
private fun SwitchRow(title: String, description: String, checked: Boolean, tag: String, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        com.leaplink.app.ui.settings.SettingTitle(title, description, Modifier.weight(1f))
        Spacer(Modifier.width(16.dp))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun <T> ChoiceRow(
    title: String,
    options: List<Pair<String, T>>,
    selected: T,
    tag: String,
    note: String? = null,
    onSelect: (T) -> Unit,
) {
    Column(Modifier.fillMaxWidth().testTag(tag)) {
        com.leaplink.app.ui.settings.SettingTitle(title, note)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(top = 8.dp)) {
            for ((label, value) in options) {
                FilterChip(
                    selected = value == selected,
                    onClick = { if (value != selected) onSelect(value) },
                    label = { Text(label, style = MaterialTheme.typography.bodyLarge) },
                    modifier = Modifier.heightIn(min = 48.dp),
                )
            }
        }
    }
}
