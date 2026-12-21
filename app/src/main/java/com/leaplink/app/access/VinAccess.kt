package com.leaplink.app.access

import android.content.Context
import com.leaplink.app.activation.ActivationManager

/**
 * Fachada do portão de acesso. Antes decidia por uma **lista de VINs embutida** no
 * APK (`access.bin`); agora delega tudo à [ActivationManager], que ativa e revalida
 * a licença contra o servidor `leapativa`. Mantida com este nome e esta API para os
 * muitos pontos do app que só precisam saber se o acesso está liberado.
 */
internal object VinAccess {
    fun initialize(context: Context) = ActivationManager.initialize(context)

    fun retry() = ActivationManager.retry()

    /** O acesso está liberado (licença ativa e dentro da validade)? */
    val allowed: Boolean get() = ActivationManager.allowed

    /** VIN do veículo, para a telemetria. */
    val vehicleIdentifier: String? get() = ActivationManager.vehicleIdentifier
}
