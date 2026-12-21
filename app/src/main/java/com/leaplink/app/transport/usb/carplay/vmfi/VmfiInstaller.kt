package com.leaplink.app.transport.usb.carplay.vmfi

import android.content.Context
import com.leaplink.app.activation.ActivationManager
import com.leaplink.app.transport.usb.carplay.CarPlayAuthIdentity

/**
 * Fonte da identidade MFi do CarPlay. Antes carregava um par chave+certificado
 * **embutido** no APK (`assets/offline-mfi/`); agora a identidade vem da
 * ativação: a chave vive no Keystore (importada do servidor `leapativa`) e o
 * certificado é o do acessório guardado na ativação.
 *
 * Sem ativação válida, devolve a identidade **sintética**, que o iPhone recusa —
 * o CarPlay só funciona depois de ativar a licença.
 */
object VmfiInstaller {
    /** O provedor que o CarPlay usa. Carrega fresco a cada chamada, como o DiPlay. */
    fun provider(context: Context): CarPlayAuthIdentity.Provider = CarPlayAuthIdentity.Provider {
        ActivationManager.carPlayIdentity() ?: CarPlayAuthIdentity.SYNTHETIC.identity()
    }
}
