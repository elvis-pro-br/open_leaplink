package com.leaplink.app.devices

import com.leaplink.app.protocol.ProtocolKind
import kotlinx.coroutines.flow.StateFlow

/**
 * Aparelhos que outro motor conhece e que a tela inicial mostra junto dos que
 * o LeapLink memorizou.
 *
 * É a costura que deixa a lista de "últimos aparelhos" exibir os celulares
 * pareados com o dongle Carlinkit sem a tela conhecer o protocolo dele: a tela
 * lê [devices], desenha cada linha com o [ExternalDevice.badge] e devolve o
 * toque por [select]. Quem implementa é o pacote `carlinkit/` (fase 4 de
 * `docs/PORTING-CARLINKIT.md`); sem implementação, a lista fica como sempre foi.
 */
interface ExternalDeviceSource {

    /** Os aparelhos, do mais recente para o mais antigo. */
    val devices: StateFlow<List<ExternalDevice>>

    /** O usuário tocou no aparelho: conectar por este motor. */
    fun select(id: String)

    /** O usuário pediu para esquecer o aparelho. */
    fun forget(id: String)
}

/** Uma linha da lista vinda de um [ExternalDeviceSource]. */
data class ExternalDevice(
    /** Chave estável dentro da fonte (no Carlinkit, o MAC Bluetooth). */
    val id: String,
    /** Nome que o celular informa. */
    val name: String,
    /** O que o celular projeta: [ProtocolKind.CARPLAY] ou [ProtocolKind.ANDROID_AUTO]. */
    val projects: ProtocolKind,
    /** Por onde conecta. Para o dongle, [ProtocolKind.CARLINKIT]. */
    val via: ProtocolKind,
    /** Selo da linha, por exemplo "Pareado com o Carlinkit". */
    val badge: String,
    /** Última conexão, em epoch ms; `null` se a fonte não sabe. */
    val lastConnectedMs: Long? = null,
    /** Conectável agora (o dongle está no cabo e enxerga o celular). */
    val online: Boolean = false,
)
