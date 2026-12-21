package com.leaplink.app.carlinkit

import android.content.Context
import com.leaplink.app.devices.ExternalDevice
import com.leaplink.app.devices.ExternalDeviceSource
import com.leaplink.app.protocol.ProtocolKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/**
 * Os celulares pareados com o dongle, no formato que a tela inicial entende.
 *
 * A tela não sabe que é o AutoKit: lê [devices] pelo `ExternalDeviceRegistry`,
 * desenha o selo e devolve o toque por [select].
 */
class CarlinkitDevices private constructor(private val appContext: Context) : ExternalDeviceSource {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override val devices: StateFlow<List<ExternalDevice>> =
        combine(CarlinkitDeviceStore.get(appContext).phones, CarlinkitEntry.donglePresent) { phones, present ->
            phones.map { it.toExternal(present) }
        }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    override fun select(id: String) = CarlinkitEntry.connectTo(appContext, id)

    override fun forget(id: String) = CarlinkitEntry.forget(appContext, id)

    companion object {
        const val BADGE = "Pareado com o AutoKit"

        @Volatile private var instance: CarlinkitDevices? = null

        fun get(context: Context): CarlinkitDevices = instance ?: synchronized(this) {
            instance ?: CarlinkitDevices(context.applicationContext).also { instance = it }
        }

        internal fun KnownDonglePhone.toExternal(donglePresent: Boolean) = ExternalDevice(
            id = mac,
            name = name,
            projects = when (carPlay) {
                true -> ProtocolKind.CARPLAY
                false -> ProtocolKind.ANDROID_AUTO
                null -> ProtocolKind.CARLINKIT
            },
            via = ProtocolKind.CARLINKIT,
            badge = BADGE,
            lastConnectedMs = lastConnectedMs.takeIf { it > 0 },
            online = donglePresent,
        )
    }
}
