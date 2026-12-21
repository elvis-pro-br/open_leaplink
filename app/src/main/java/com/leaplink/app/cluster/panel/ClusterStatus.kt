package com.leaplink.app.cluster.panel

import com.leaplink.app.protocol.ProtocolKind
import com.leaplink.app.ui.projection.ActiveProjectionInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * O que a tela do painel mostra, publicado pela tela de projeção ([com.leaplink.app.ui.projection.ProjectionViewModel]):
 * a projeção de agora, a tentativa em andamento e os aparelhos recentes.
 */
object ClusterStatus {
    /** Um aparelho na lista simplificada do painel. */
    data class Device(val name: String, val protocol: ProtocolKind)

    /** Uma conexão em andamento antes de haver sessão (Bluetooth, rede sem fio). */
    data class Connecting(val name: String, val protocol: ProtocolKind)

    private val activeMutable = MutableStateFlow<ActiveProjectionInfo?>(null)
    val active: StateFlow<ActiveProjectionInfo?> = activeMutable.asStateFlow()

    private val connectingMutable = MutableStateFlow<Connecting?>(null)
    val connecting: StateFlow<Connecting?> = connectingMutable.asStateFlow()

    private val devicesMutable = MutableStateFlow<List<Device>>(emptyList())
    val devices: StateFlow<List<Device>> = devicesMutable.asStateFlow()

    private val endingMutable = MutableStateFlow(false)
    /**
     * A projeção de agora já teve imagem e perdeu: está encerrando, não conectando.
     * Sem isso, ao desconectar o painel voltava para "Conectando…" (teste75).
     */
    val ending: StateFlow<Boolean> = endingMutable.asStateFlow()
    private var streamedKey: String? = null

    @Synchronized fun publishActive(info: ActiveProjectionInfo?) {
        val key = info?.let { "${it.projects}|${it.route}" }
        when {
            info == null -> { streamedKey = null; endingMutable.value = false }
            info.streaming -> { streamedKey = key; endingMutable.value = false }
            else -> endingMutable.value = streamedKey == key
        }
        activeMutable.value = info
    }
    fun publishConnecting(info: Connecting?) { connectingMutable.value = info }
    fun publishDevices(list: List<Device>) { devicesMutable.value = list }
}
