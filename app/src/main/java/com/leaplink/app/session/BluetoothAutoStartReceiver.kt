package com.leaplink.app.session

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.leaplink.app.access.VinGateActivity
import com.leaplink.app.diagnostics.OalLog

/**
 * Um telefone pareado ligou o Bluetooth com a central: abre o LeapLink e acorda
 * a seleção sem fio ([AutoConnect]), mesmo com o app fechado.
 *
 * `ACL_CONNECTED` é uma das exceções do Android 8+ para receiver de manifesto. Abrir a
 * Activity do segundo plano é barrado no Android 10+, exceto se o app tem um serviço
 * ligado pelo sistema (a acessibilidade do LeapLink, se ativa) ou "sobrepor a outros
 * apps". Sem nenhum dos dois, o pedido de abertura é ignorado em silêncio; o log diz
 * qual era o caso.
 */
class BluetoothAutoStartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != BluetoothDevice.ACTION_ACL_CONNECTED) return
        @Suppress("DEPRECATION")
        val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
        if (!AutoConnect.isCarPlayCandidate(context, device)) return
        val processAlive = SessionManager.instanceOrNull() != null
        val overlay = runCatching { android.provider.Settings.canDrawOverlays(context) }.getOrDefault(false)
        val a11y = runCatching {
            android.provider.Settings.Secure.getString(
                context.contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ).orEmpty().contains(context.packageName)
        }.getOrDefault(false)
        OalLog.i(TAG, "telefone ${device?.address} ligou o Bluetooth; app aberto=$processAlive " +
            "acessibilidade=$a11y sobreposição=$overlay")
        runCatching {
            context.startActivity(
                Intent(context, VinGateActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    .putExtra(AutoConnect.EXTRA_REASON, "bt-acl"),
            )
        }.onFailure { OalLog.w(TAG, "não abriu a tela: ${it.message}") }
        // Com o processo vivo, tenta já; numa partida a frio a MainActivity chama.
        if (processAlive) AutoConnect.tryWireless(context, "bt-acl")
    }

    private companion object {
        const val TAG = "BtAutoStart"
    }
}
