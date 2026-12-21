package com.leaplink.app.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.leaplink.app.diagnostics.OalLog

/**
 * Apaga o instalador depois que o app foi substituído por ele.
 *
 * A primeira das duas redes de segurança da limpeza. O caminho normal é o
 * instalador apagar o APK assim que a escrita na sessão termina; o problema é
 * que nesta atualização o app substitui **a si mesmo**, e no instante da
 * substituição o processo morre. Se a limpeza não tinha acontecido até ali,
 * não acontece mais — não por estar errada, mas por não sobrar processo.
 *
 * `ACTION_MY_PACKAGE_REPLACED` é entregue ao próprio app que acabou de ser
 * atualizado, e é isento das restrições de broadcast implícito do Android 8+,
 * então um receiver declarado no manifesto funciona. É a primeira coisa que
 * roda na versão nova: antes de qualquer tela, com o APK ainda no disco.
 *
 * Sem confirmação e sem permissão: o arquivo está em armazenamento privado do
 * app. Ver [UpdateApkStore] para por que ele nunca vai para a Downloads
 * compartilhada.
 *
 * A segunda rede é a varredura de início de processo, em `OalApplication` —
 * esta cobre a substituição, aquela cobre o download que morreu antes de
 * chegar a instalar.
 */
class UpdateCleanupReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        // Receiver de manifesto: `onReceive` roda na thread principal e tem
        // ~10 s de orçamento. Apagar um punhado de arquivos num diretório
        // privado cabe de sobra, e um `goAsync()` aqui só adiciria a chance de
        // o processo ser morto no meio.
        val removed = runCatching { UpdateApkStore.sweep(context.cacheDir) }
            .onFailure { OalLog.w(TAG, "Post-update sweep failed: ${it.message}") }
            .getOrDefault(0)
        OalLog.i(TAG, "Package replaced — swept $removed staged installer(s)")
    }

    private companion object {
        const val TAG = "UpdateCleanupReceiver"
    }
}
