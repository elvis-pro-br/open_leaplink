package com.leaplink.app.ui.projection

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun WirelessPhonesPanel(viewModel: ProjectionViewModel, enabled: Boolean) {
    val saved by viewModel.savedWirelessPhones.collectAsStateWithLifecycle()
    val nearby by viewModel.nearbyBluetoothPhones.collectAsStateWithLifecycle()
    val message by viewModel.wirelessMessage.collectAsStateWithLifecycle()
    // Conexão ou encerramento em andamento: nenhum aparelho pode ser tocado; só o "x"
    // cancela a tentativa. Depois que termina, a lista volta a valer.
    val inProgress by viewModel.connectionInProgress.collectAsStateWithLifecycle()
    val cancelable by viewModel.connectionCancelable.collectAsStateWithLifecycle()
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (viewModel.wirelessPermissions().isEmpty()) pendingAction?.invoke()
        pendingAction = null
    }
    fun permitted(action: () -> Unit) {
        val missing = viewModel.wirelessPermissions()
        if (missing.isEmpty()) action() else { pendingAction = action; permission.launch(missing) }
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Conexões recentes", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        Button(onClick = { permitted(viewModel::showWirelessPicker) }, enabled = enabled && !inProgress,
            modifier = Modifier.heightIn(min = 56.dp).testTag("connectNewBluetoothPhone")) {
            Text("Conectar novo telefone via Bluetooth")
        }
    }
    // O aparelho que está conectando, em destaque: o ícone grande do protocolo e o nome,
    // como no painel do motorista. Sem fio desde o Bluetooth; pelo cabo, até a imagem.
    val connecting by com.leaplink.app.cluster.panel.ClusterStatus.connecting.collectAsStateWithLifecycle()
    val active by viewModel.activeProjection.collectAsStateWithLifecycle()
    val ending by com.leaplink.app.cluster.panel.ClusterStatus.ending.collectAsStateWithLifecycle()
    val hero = connecting?.let { it.name to it.protocol } ?: active?.takeIf { !it.streaming }?.let { it.name to it.projects }
    val heroEnding = connecting == null && ending
    if (hero != null) {
        Surface(Modifier.fillMaxWidth().padding(vertical = 8.dp).testTag("connectingDevice"),
            shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                com.leaplink.app.ui.protocol.ProtocolIcon(protocol = hero.second, contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(96.dp).alpha(if (heroEnding) 0.45f else 1f))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(hero.first, style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text(if (heroEnding) "Encerrando a conexão…" else if (inProgress) message ?: "Conectando…" else "Conectando…",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (inProgress && cancelable && !heroEnding) {
                    IconButton(onClick = viewModel::cancelConnectionAttempt, modifier = Modifier.size(56.dp)
                        .testTag("cancelConnectionAttempt")) {
                        Icon(Icons.Filled.Close, contentDescription = "Cancelar a tentativa de conexão",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    } else if (inProgress) {
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp).testTag("connectionInProgress"),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 3.dp)
            Text(message ?: if (cancelable) "Conectando…" else "Encerrando a conexão anterior…",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f))
            if (cancelable) {
                IconButton(onClick = viewModel::cancelConnectionAttempt, modifier = Modifier.size(56.dp)
                    .testTag("cancelConnectionAttempt")) {
                    Icon(Icons.Filled.Close, contentDescription = "Cancelar a tentativa de conexão",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    } else message?.let { Text(it, style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 8.dp)) }
    // Conexões recentes: cabo, sem fio e adaptador numa lista só, da mais
    // recente para a mais antiga. O toque conecta pela mesma rota.
    val cable by viewModel.knownUsbPhones.collectAsStateWithLifecycle()
    val sources by com.leaplink.app.devices.ExternalDeviceRegistry.sources.collectAsStateWithLifecycle()
    val adapter = sources.flatMap { source ->
        val list by source.devices.collectAsStateWithLifecycle()
        list.map { source to it }
    }
    val sourceOf = adapter.associate { (source, device) -> device.id to source }
    val recent = RecentConnections.merge(cable, saved, adapter.map { it.second })
    var confirmForget by remember { mutableStateOf<String?>(null) }
    fun connect(item: RecentConnection) = when (item.route) {
        RecentRoute.CABLE -> com.leaplink.app.transport.usb.UsbConnectionManager.connectSaved(item.id)
        RecentRoute.WIRELESS -> permitted { viewModel.connectWirelessPhone(item.id) }
        RecentRoute.ADAPTER -> sourceOf[item.id]?.select(item.id) ?: Unit
    }
    fun forget(item: RecentConnection) = when (item.route) {
        RecentRoute.CABLE -> viewModel.forgetUsbPhone(item.id)
        RecentRoute.WIRELESS -> viewModel.forgetWirelessPhone(item.id)
        RecentRoute.ADAPTER -> sourceOf[item.id]?.forget(item.id) ?: Unit
    }
    if (recent.isNotEmpty()) {
        Column(Modifier.fillMaxWidth().alpha(if (enabled && !inProgress) 1f else 0.5f).testTag("recentConnections"),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            recent.forEach { item ->
                val wireless = item.route == RecentRoute.WIRELESS
                val bluetoothConnected = nearby.any {
                    it.address.equals(item.id, ignoreCase = true) && it.bonded && it.connected
                }
                // Pareado mas fora do Bluetooth do carro também conecta: o toque pede à
                // central a conexão Bluetooth (outro aparelho pode estar no lugar dele).
                val available = item.available
                val tappable = enabled && available && !inProgress
                val bluetoothDetail = if (wireless) {
                    if (bluetoothConnected) " · Bluetooth conectado" else " · Bluetooth desconectado — toque para conectar"
                } else ""
                Surface(
                    modifier = Modifier.fillMaxWidth()
                        .alpha(if (available) 1f else 0.6f)
                        .testTag("recent_${item.key}"),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    border = if (wireless) BorderStroke(2.dp,
                        if (bluetoothConnected) Color(0xFF2196F3) else Color(0xFFE53935)) else null,
                ) {
                Row(
                    Modifier.fillMaxWidth().clickable(enabled = tappable) { connect(item) }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    com.leaplink.app.ui.protocol.ProtocolIcon(
                        protocol = item.projects,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(36.dp),
                    )
                    Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(1f)) {
                        Text(item.name, style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface)
                        Text(item.detail + bluetoothDetail, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (confirmForget == item.key) {
                        TextButton(onClick = { forget(item); confirmForget = null }) { Text("Esquecer?") }
                    } else {
                        IconButton(onClick = { confirmForget = item.key }, enabled = !inProgress,
                            modifier = Modifier.size(56.dp)) {
                            Icon(Icons.Filled.Close, contentDescription = "Esquecer ${item.name}",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                }
            }
        }
    } else Text("Os aparelhos aparecem aqui depois da primeira conexão.",
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 12.dp))
}

@Composable
private fun WirelessPhonePickerDialog(viewModel: ProjectionViewModel) {
    val nearby by viewModel.nearbyBluetoothPhones.collectAsStateWithLifecycle()
    val scanning by viewModel.bluetoothScanning.collectAsStateWithLifecycle()
    val busy by viewModel.wirelessBusy.collectAsStateWithLifecycle()
    val picker by viewModel.wirelessPicker.collectAsStateWithLifecycle()
    if (picker) AlertDialog(onDismissRequest = viewModel::dismissWirelessPicker,
        title = { Text("Conectar um telefone") }, text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 440.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Um telefone já pareado com a central pode usar o mesmo pareamento.")
                if (scanning) LinearProgressIndicator(Modifier.fillMaxWidth())
                nearby.forEach { phone ->
                    Surface(Modifier.fillMaxWidth().clickable {
                        viewModel.connectWirelessPhone(phone.address)
                    }.testTag("bluetoothPhone_${phone.address}"),
                        shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceVariant) {
                        Column(Modifier.padding(16.dp)) {
                            Text(phone.name, style = MaterialTheme.typography.bodyLarge)
                            Text(when { phone.connected -> "Conectado ao Bluetooth da central"
                                phone.bonded -> "Já pareado com a central"
                                else -> "Disponível para parear" }, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                if (nearby.isEmpty()) Text(if (scanning) "Procurando telefones…"
                    else "Nenhum telefone encontrado. Deixe o Bluetooth do telefone visível e busque novamente.")
            }
        }, confirmButton = { TextButton(onClick = viewModel::showWirelessPicker, enabled = !busy && !scanning) { Text("Buscar novamente") } },
        dismissButton = { TextButton(onClick = viewModel::dismissWirelessPicker) { Text("Fechar") } })
}

@Composable
internal fun WirelessPhonesDialog(viewModel: ProjectionViewModel) {
    WirelessPhonePickerDialog(viewModel)
    val visible by viewModel.wirelessHistoryPicker.collectAsStateWithLifecycle()
    if (visible) AlertDialog(onDismissRequest = viewModel::dismissWirelessHistory,
        title = { Text("Telefones") },
        text = { Column(Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState())) {
            WirelessPhonesPanel(viewModel, enabled = true)
        } },
        confirmButton = { TextButton(onClick = viewModel::dismissWirelessHistory) { Text("Fechar") } })
}
