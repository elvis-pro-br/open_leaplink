package com.leaplink.app.transport.usb

/** USB identities positively known to be head-unit infrastructure, not phones. */
internal object UsbDevicePolicy {
    private val knownNonPhoneDevices = setOf(
        0x0424 to 0x4911, // Microchip USB2517 hub observed on GM AAOS
        0x0424 to 0x49A0, // Microchip USB2 Controller Hub observed on Equinox AAOS
        // Ponte interna do C10 (LeapOS). Passou tres vezes pelo filtro de
        // "cara de celular" no teste de campo de 07/10/2026 — a cada vez o
        // AOA respondia GET_PROTOCOL -1 e o transporte recuava 15s, somando
        // 36s perdidos antes de o celular de verdade ser sequer tentado.
        0x2996 to 0x0105, // Aptiv H2H Bridge, hardware fixo do carro
    )

    /**
     * Fabricantes que só fazem hardware de carro: nenhum PID deles é celular. A
     * Aptiv tem mais de uma função no C10 — além da ponte 0105, a 0120 foi sondada
     * (e pediu permissão USB) a cada abertura do app em 10/10/2026.
     */
    private val knownNonPhoneVendors = setOf(
        0x2996, // Aptiv
        // Foryou (Huizhou), eletrônica de carro: o "DR Receiver" 2E88:4755 do C10 foi
        // sondado como celular e pediu permissão USB ao abrir o app (carro, 17/10).
        0x2E88, // Foryou General Electronics
    )

    fun isKnownNonPhoneDevice(vendorId: Int, productId: Int): Boolean =
        vendorId in knownNonPhoneVendors || vendorId to productId in knownNonPhoneDevices

    /**
     * Fabricantes de celular Android, pelo VID USB. É a lista de "prováveis":
     * a sondagem AOA começa por eles e para no primeiro que responder, sem
     * tocar no hardware da central. Ficar fora daqui não exclui ninguém — só
     * põe no fim da fila.
     */
    private val phoneVendorIds = setOf(
        0x04E8, // Samsung
        0x18D1, // Google (Pixel e modo acessório)
        0x22B8, // Motorola
        0x2717, // Xiaomi / Redmi / POCO
        0x12D1, // Huawei
        0x339B, // Honor
        0x2A70, // OnePlus
        0x22D9, // OPPO / realme
        0x2D95, // vivo
        0x1004, // LG
        0x0FCE, // Sony
        0x0BB4, // HTC
        0x19D2, // ZTE
        0x0B05, // ASUS
        0x17EF, // Lenovo
        0x2E04, // HMD / Nokia
        0x1BBB, // TCL / Alcatel
        0x2A45, // Meizu
        0x29A9, // Nothing
        0x0E8D, // MediaTek (genéricos, Infinix/Tecno/Positivo)
        0x05C6, // Qualcomm (genéricos)
    )

    fun isKnownPhoneVendor(vendorId: Int): Boolean = vendorId in phoneVendorIds
}
