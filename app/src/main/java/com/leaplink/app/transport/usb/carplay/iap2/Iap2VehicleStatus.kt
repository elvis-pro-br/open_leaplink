package com.leaplink.app.transport.usb.carplay.iap2

import kotlin.math.min
import kotlin.math.roundToLong

/** Uma leitura de autonomia e carga de um elétrico, como o VehicleStatusUpdate do CarPlay leva. */
data class VehicleStatusSnapshot(
    val rangeKm: Int,
    val rangeWarning: Boolean,
    val batteryPercent: Double,
    val currentChargeWh: Long?,
    val maxChargeWh: Long?,
    val maxRangeKm: Int,
    val charging: Boolean = false,
)

/** Fornece o estado do veículo ao CarPlay; `null` enquanto não há leitura. */
fun interface VehicleStatusProvider {
    fun snapshot(): VehicleStatusSnapshot?
}

/** As entradas de recarga que o carro declara, nos valores SupportedChargingConnectors do iAP2. */
enum class EvChargingConnectors(internal vararg val wireValues: Int) {
    CCS2_TYPE2(1, 4), // CCS2 (DC) and Mennekes / Type 2 (AC), as on European BYD models
    GB_T(5, 6), // GB/T DC and AC, as on Chinese-market models
    CCS1_J1772(0, 2), // CCS1 (DC) and J1772 (AC)
}

/**
 * A identificação a mandar: o veículo elétrico só é declarado enquanto o
 * [provider] tiver leitura de bateria, para o iPhone nunca ouvir falar de um
 * elétrico cujo estado a central não consegue informar. Lê o valor em cache do
 * provedor; nunca bloqueia.
 *
 * No LeapLink ainda não há provedor (os dados do veículo estão desligados na
 * v1), então nada de elétrico é declarado — mas o C10 é elétrico, e é aqui que
 * a autonomia entra no Maps do iPhone quando houver.
 */
fun Iap2IdentificationConfig.withVehicleStatusFrom(provider: VehicleStatusProvider?): Iap2IdentificationConfig =
    if (vehicleStatusEnabled && provider?.snapshot() == null) copy(vehicleStatusEnabled = false) else this

/**
 * O plano de veículo do iAP2 para carro elétrico: a identificação declara o
 * veículo (tipo de motor, conectores de recarga) e quais campos de estado ele
 * informa; o iPhone então assina com StartVehicleStatusUpdates (`0xA100`) e a
 * central responde com VehicleStatusUpdate (`0xA101`). Os ids de parâmetro
 * seguem o catálogo de mensagens do iAP2.
 *
 * Portado do xcertplay (`transport/Iap2VehicleStatus.kt`, GPL-3.0).
 */
object Iap2VehicleStatus {
    const val START_VEHICLE_STATUS_UPDATES = 0xA100
    const val VEHICLE_STATUS_UPDATE = 0xA101
    const val STOP_VEHICLE_STATUS_UPDATES = 0xA102
    const val UPDATE_INTERVAL_MILLIS = 30_000L

    private const val ENGINE_TYPE_ELECTRIC = 2

    /** Parâmetros 20 (VehicleInformation) e 21 (VehicleStatus) do IdentificationInformation. */
    fun Iap2BodyBuilder.electricVehicleComponents(name: String, connectors: EvChargingConnectors) {
        group(20) {
            u16(0, 3) // Identifier
            string(1, name) // Name
            u8(2, ENGINE_TYPE_ELECTRIC) // EngineType
            string(6, name) // DisplayName
            string(8, name) // MapsDisplayName
            for (connector in connectors.wireValues) u8(11, connector) // SupportedChargingConnectors
        }
        group(21) {
            u16(0, 4) // Identifier
            string(1, name) // Name
            void(3) // Range
            void(6) // RangeWarning
            void(11) // RangeElectric
            void(15) // RangeWarningElectric
            void(21) // ElectricChargeInfo
            void(30) // MaxRangeInfo
        }
    }

    fun update(status: VehicleStatusSnapshot): Iap2Frame = Iap2Messages.buildRaw(VEHICLE_STATUS_UPDATE) {
        u16(3, status.rangeKm.coerceIn(0, 0xffff)) // Range, km
        bool(6, status.rangeWarning) // RangeWarning
        u16(11, status.rangeKm.coerceIn(0, 0xffff)) // RangeElectric, km
        bool(15, status.rangeWarning) // RangeWarningElectric
        // Energia desconhecida é omitida; nunca vira bateria vazia nem capacidade zero.
        if (status.currentChargeWh != null || status.maxChargeWh != null) u32(21, 0L) // MinBatteryCharge, Wh
        status.currentChargeWh?.let { u32(22, it.coerceAtLeast(0)) } // CurrentBatteryCharge, Wh
        status.maxChargeWh?.let { u32(23, it.coerceAtLeast(0)) } // MaxBatteryCharge, Wh
        u32(24, (status.batteryPercent.coerceIn(0.0, 100.0) * 1000).roundToLong()) // DisplayedBatteryPercentage, % x 1000
        bool(25, status.charging) // isCharging
        u16(30, status.maxRangeKm.coerceIn(0, 0xffff)) // MaxRangeElectric, km
    }
}

/** Atende a assinatura de estado do veículo dentro do laço de controle do iAP2. */
internal class Iap2VehicleStatusReporter(
    private val provider: VehicleStatusProvider?,
    private val onProgress: (String) -> Unit,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private var active = false
    private var lastSentNanos = 0L

    /** Trata `0xA100`/`0xA102`; `false` para qualquer outra mensagem. */
    fun handle(frame: Iap2Frame, send: (Iap2Frame) -> Unit): Boolean = when (frame.messageId) {
        Iap2VehicleStatus.START_VEHICLE_STATUS_UPDATES -> {
            active = provider != null
            onProgress("iap2 rx=0xa100 start-vehicle-status provider=${provider != null}")
            if (active) sendNow(send)
            true
        }
        Iap2VehicleStatus.STOP_VEHICLE_STATUS_UPDATES -> {
            active = false
            onProgress("iap2 rx=0xa102 stop-vehicle-status")
            true
        }
        else -> false
    }

    /** Manda a atualização periódica quando vence. */
    fun tick(send: (Iap2Frame) -> Unit) {
        if (active && nanoTime() - lastSentNanos >= Iap2VehicleStatus.UPDATE_INTERVAL_MILLIS * 1_000_000) sendNow(send)
    }

    fun pollTimeout(remainingMillis: Long): Long =
        if (active) min(remainingMillis, Iap2VehicleStatus.UPDATE_INTERVAL_MILLIS) else remainingMillis

    private fun sendNow(send: (Iap2Frame) -> Unit) {
        val status = provider?.snapshot() ?: return
        send(Iap2VehicleStatus.update(status))
        lastSentNanos = nanoTime()
        onProgress("iap2 tx=0xa101 vehicle-status range=${status.rangeKm}km battery=${status.batteryPercent}% " +
            "warning=${status.rangeWarning}")
    }
}
