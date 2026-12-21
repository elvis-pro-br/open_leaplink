// Portado do núcleo shared do DiPlay/xcertplay (GPL-3.0).
// Origem: network/P2pOwnership.kt; ver docs/PORTING-CARPLAY.md.
package com.leaplink.app.transport.usb.carplay.wireless

import java.io.IOException
import java.security.MessageDigest

/** Reinstall-stable namespace; never treats a generic DIRECT-* name as ours. */
internal object P2pOwnership {
    fun prefix(packageName: String, scopedId: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$packageName:$scopedId".toByteArray(Charsets.UTF_8))
        return "DIRECT-dp" + digest.take(6).joinToString("") { "%02x".format(it.toInt() and 255) } + "-"
    }

    fun canReclaim(isOwner: Boolean, ssid: String?, recorded: String?, prefix: String): Boolean =
        reason(isOwner, ssid, recorded, prefix) != null

    /**
     * Por que o grupo [ssid] é nosso, ou `null` se não dá para provar.
     *
     * O LeapLink cria grupos com o nome de [WirelessBootstrapPolicy.networkName]
     * (`DIRECT-xx-LeapLink Direct Wi-Fi?`), não com o prefixo do DiPlay. Só o nome
     * gravado reconhecia um grupo nosso; uma atualização do app no meio de uma
     * sessão deixava o grupo vivo, e as 55 tentativas seguintes falharam (carro,
     * 16/10 15:05). O nome é nosso: nenhum outro app cria esse.
     */
    fun reason(isOwner: Boolean, ssid: String?, recorded: String?, prefix: String): String? = when {
        !isOwner || ssid.isNullOrBlank() -> null
        ssid == recorded -> "recorded"
        ssid.startsWith(prefix) && ssid.removePrefix(prefix).matches(Regex("[A-Za-z0-9]{4}")) -> "prefix"
        LEAPLINK_NAME.matches(ssid) -> "leaplink_name"
        else -> null
    }

    private val LEAPLINK_NAME = Regex("DIRECT-[A-Za-z0-9]{2}-LeapLink Direct Wi-Fi[A-Za-z0-9]")
}

class P2pResetRequiredException : IOException("An existing Wi-Fi Direct connection needs a reset")
