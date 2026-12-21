package com.leaplink.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * As permissões que o app pede ao abrir e que Configurações > Geral > Permissões
 * pede de novo.
 *
 * A abertura pede cada uma só uma vez por instalação. No carro (16/10), o microfone
 * concedido "só desta vez" sumiu na sessão seguinte, e as ligações levadas ao
 * CarPlay pelo dongle ficaram mudas: o botão da aba Geral é o jeito de pedir de novo.
 */
object AppPermissions {
    fun required(): Array<String> = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
        // O CarPlay sem fio fala com o iPhone pelo Bluetooth (RFCOMM) e sobe o hotspot
        // local: precisa das duas permissões mesmo com o AA sem fio desligado.
        if ((FeatureFlags.WIRELESS || FeatureFlags.PROTOCOL_CARPLAY) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if ((FeatureFlags.WIRELESS || FeatureFlags.PROTOCOL_CARPLAY) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.NEARBY_WIFI_DEVICES)
        }
        // Até o Android 12 o hotspot local só liga com localização (C10, 26/10: o
        // CarPlay sem fio falhou sem ela). É só para isso: o app não lê posição.
        if ((FeatureFlags.WIRELESS || FeatureFlags.PROTOCOL_CARPLAY) && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
    }.toTypedArray()

    /**
     * BLUETOOTH_CONNECT só existe a partir do Android 12. No C10 (Android 11) a
     * checagem direta sempre dá "negada" e o servidor RFCOMM do Android Auto sem fio
     * nunca subia (teste44, 19/10): o celular não recebia a rede e ficava em
     * "Aguardando Android Auto no telefone". Abaixo do 12 vale a permissão BLUETOOTH
     * do manifesto.
     */
    fun bluetoothConnectGranted(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    fun missing(context: Context): List<String> = required().filter {
        context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
    }

    /** O nome que a tela mostra; a localização aproximada e a precisa viram uma só. */
    fun label(permission: String): String = when (permission) {
        Manifest.permission.RECORD_AUDIO -> "Microfone"
        Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION -> "Localização"
        Manifest.permission.POST_NOTIFICATIONS -> "Notificações"
        Manifest.permission.BLUETOOTH_CONNECT -> "Bluetooth"
        Manifest.permission.NEARBY_WIFI_DEVICES -> "Wi-Fi por perto"
        else -> permission.substringAfterLast('.')
    }

    /** Para que serve cada uma, na linha de ajuda da tela. */
    const val PURPOSE = "Microfone: ligações pelo CarPlay, Siri e Assistente. Localização: só para o hotspot do sem fio."
}
