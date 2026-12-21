package com.leaplink.app.ui.projection

import com.leaplink.app.data.KnownUsbPhone
import com.leaplink.app.data.WirelessPhone
import com.leaplink.app.devices.ExternalDevice
import com.leaplink.app.protocol.ProtocolKind
import java.util.Locale

/** Por onde um aparelho da lista conectou, e por onde o toque conecta de novo. */
internal enum class RecentRoute { CABLE, WIRELESS, ADAPTER }

/** Uma linha de "Conexões recentes". */
internal data class RecentConnection(
    /** Chave estável na lista inteira (a rota entra nela: o mesmo celular pode vir por duas). */
    val key: String,
    /** O id na fonte: série USB, MAC Bluetooth ou o id do aparelho no dongle. */
    val id: String,
    val name: String,
    /** O que ele projeta, para o ícone. */
    val projects: ProtocolKind,
    val route: RecentRoute,
    val lastConnectedMs: Long?,
    val detail: String,
    /** Conectável agora — o aparelho do adaptador só com o dongle no cabo. */
    val available: Boolean,
)

/**
 * Uma lista só com o histórico das três rotas — cabo, sem fio e adaptador —,
 * da conexão mais recente para a mais antiga. Antes cada rota tinha a sua
 * seção, e a 0.3.9p deixou o celular do cabo sem nenhuma: ele só aparecia
 * enquanto estava plugado.
 */
internal object RecentConnections {

    fun merge(
        cable: List<KnownUsbPhone>,
        wireless: List<WirelessPhone>,
        adapter: List<ExternalDevice>,
        locale: Locale = Locale.forLanguageTag("pt-BR"),
    ): List<RecentConnection> {
        val fromCable = cable
            // O dongle aparece pela fonte dele, com os celulares pareados.
            .filter { it.protocol != ProtocolKind.CARLINKIT }
            .map {
                RecentConnection(
                    key = "cable:${it.phoneId}",
                    id = it.phoneId,
                    // O modelo que o Android Auto informa ("Galaxy A54 5G") diz mais
                    // que o nome cru do descritor USB.
                    name = it.modelLabel.ifBlank { it.friendlyName },
                    projects = it.protocol,
                    route = RecentRoute.CABLE,
                    lastConnectedMs = it.lastConnectedMs,
                    detail = "${it.protocol.label} pelo cabo · ${UsbHomeText.lastUsed(it.lastConnectedMs, locale)}",
                    available = true,
                )
            }
        val fromWireless = wireless.map {
            RecentConnection(
                key = "wireless:${it.address}",
                id = it.address,
                name = it.name,
                projects = it.protocol,
                route = RecentRoute.WIRELESS,
                lastConnectedMs = it.lastConnectedMs,
                detail = "${it.protocol.label} sem fio · ${UsbHomeText.lastUsed(it.lastConnectedMs, locale)}",
                available = true,
            )
        }
        val fromAdapter = adapter.map {
            RecentConnection(
                key = "adapter:${it.id}",
                id = it.id,
                name = it.name,
                projects = it.projects,
                route = RecentRoute.ADAPTER,
                lastConnectedMs = it.lastConnectedMs,
                detail = UsbHomeText.externalDetail(it, locale),
                available = it.online,
            )
        }
        // Sem data (o dongle nem sempre informa) vai para o fim, na ordem da fonte.
        return (fromCable + fromWireless + fromAdapter)
            .sortedByDescending { it.lastConnectedMs ?: Long.MIN_VALUE }
    }
}
