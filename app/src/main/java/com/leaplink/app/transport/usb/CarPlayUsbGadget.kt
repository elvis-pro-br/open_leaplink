package com.leaplink.app.transport.usb

/**
 * Identidade e ritual USB do iPhone para CarPlay com fio.
 *
 * Aqui ficam só as constantes e a ordem das etapas; o motor não existe na
 * 0.3.7 e `FeatureFlags.PROTOCOL_CARPLAY` está desligado.
 *
 * ## O ritual, na ordem (fluxo real, lido do xcertplay/DiPlay)
 *
 * Atenção: a versão antiga deste comentário ("0x52 → config 6 → iAP2 → vídeo")
 * estava **errada no meio**. O CarPlay com fio não entrega vídeo por iAP2; por
 * baixo ele é **AirPlay tunelado por IP-sobre-USB**. A sequência de verdade,
 * documentada em `docs/PORTING-CARPLAY.md` seção 3:
 *
 * 1. O iPhone enumera como dispositivo Apple comum ([APPLE_VENDOR_ID]).
 * 2. A central manda um pedido de fornecedor
 *    ([VENDOR_REQUEST_CARPLAY] = 0x52, valor 0, índice
 *    [VENDOR_INDEX_CARPLAY] = 4) com direção device-in.
 * 3. O iPhone **reenumera** na configuração CarPlay. A conexão anterior morre;
 *    não existe no Android primitiva síncrona de reenumeração nem o controle de
 *    configuração do sysfs do Linux, então o caminho é fechar, esperar o novo
 *    `ACTION_USB_DEVICE_ATTACHED`, pedir permissão outra vez e seguir com o
 *    `UsbDevice` novo.
 * 4. Na conexão nova, **descobre a configuração pelos descritores de
 *    interface**, não por número fixo (USBMUX classe 0xFF/sub 0xFE/proto 0x02
 *    + a função NCM/Ethernet da Apple), e reivindica o par bulk do
 *    multiplexador [MUX_ENDPOINT_OUT]/[MUX_ENDPOINT_IN]. ([CARPLAY_CONFIGURATION]
 *    abaixo é só o palpite inicial; quem manda é o descritor.)
 * 5. **USBMUX v2** sobre o par bulk — um multiplexador tipo-TCP.
 * 6. **Lockdown + TLS** sobre uma conexão USBMUX (emparelhamento iOS).
 * 7. **NCM** sobe um link **IP sobre o cabo**; é por ele que a mídia trafega.
 * 8. **iAP2/CSM** faz a identificação e carrega a prova **MFi**.
 * 9. **AirPlay** sobre o link IP: pair-setup/verify (SRP), `/auth-setup`
 *    (MFiSAP), canal cifrado, e então vídeo H.264 + áudio + toque.
 *
 * A autenticação MFi (8–9) é o portão. O LeapLink a resolve pelo caminho (b)
 * do roteiro — a identidade **VMFI.LeapLink**, carregada em runtime de um
 * diretório de assets externo (ver [com.leaplink.app.transport.usb.carplay.vmfi.VmfiInstaller]),
 * nunca commitada. Sem ela, cai na identidade sintética, que o iPhone recusa.
 *
 * ## O que isto **não** é
 *
 * Não é o caminho por adaptador. Com um adaptador no cabo, a autenticação é
 * dele e o transporte é [CarlinkitUsbGadget] — não há pedido 0x52 nem
 * multiplexador.
 */
object CarPlayUsbGadget {

    /** Fabricante USB da Apple. Vale para iPhone, iPad e iPod. */
    const val APPLE_VENDOR_ID = 0x05AC

    /** `bmRequestType` do pedido de fornecedor: device-to-host, vendor, device. */
    const val USB_VENDOR_DEVICE_IN = 0xC0

    /** `bRequest` que faz o iPhone oferecer a configuração CarPlay. */
    const val VENDOR_REQUEST_CARPLAY = 0x52

    /**
     * Pergunta o modo USB atual do iPhone (o GET_MODE do `usbmuxd`). A resposta
     * tem 4 bytes: `3:3:3:0` no modo inicial, `5:3:3:0` depois de trocado. O
     * [VENDOR_REQUEST_CARPLAY] é o SET_MODE correspondente, com o modo no índice.
     * Só para diagnóstico: diz se o iPhone guardou o pedido de troca.
     */
    const val VENDOR_REQUEST_GET_MODE = 0x45

    /** Tamanho da resposta do [VENDOR_REQUEST_GET_MODE]. */
    const val GET_MODE_RESPONSE_LENGTH = 4

    /** `wIndex` do mesmo pedido. */
    const val VENDOR_INDEX_CARPLAY = 0x0004

    /** O pedido devolve um byte. Transferência menor que isso é falha. */
    const val VENDOR_RESPONSE_LENGTH = 1

    /** Timeout dos pedidos de controle, em ms. */
    const val CONTROL_TRANSFER_TIMEOUT_MS = 1_000

    /**
     * Configuração a selecionar depois da reenumeração.
     *
     * É a configuração **6** na numeração do descritor, não o índice 6 da
     * lista do Android — `UsbDevice` expõe `getConfiguration(index)`, então a
     * seleção tem de casar `UsbConfiguration.getId()`, e não a posição.
     */
    const val CARPLAY_CONFIGURATION = 6

    /** Endpoint bulk OUT do multiplexador (central → iPhone). */
    const val MUX_ENDPOINT_OUT = 0x04

    /** Endpoint bulk IN do multiplexador (iPhone → central). */
    const val MUX_ENDPOINT_IN = 0x85

    /** Casa qualquer dispositivo Apple. Ver o comentário em [UsbGadgetCatalog]. */
    fun isApple(vendorId: Int): Boolean = vendorId == APPLE_VENDOR_ID

    /**
     * O que falta para a aba CarPlay conectar pelo iPhone direto.
     *
     * Texto único, usado na aba e no diagnóstico, para não divergirem.
     *
     * O desafio-resposta em si está modelado em
     * `transport/usb/carplay/` ([com.leaplink.app.transport.usb.carplay.CarPlayHandshake]
     * e [com.leaplink.app.transport.usb.carplay.CarPlayAuthIdentity]). A
     * identidade autorizada entra pelo **VMFI.LeapLink**
     * ([com.leaplink.app.transport.usb.carplay.vmfi.VmfiInstaller]): um par
     * chave+certificado colocado num diretório de assets externo, injetado só
     * no build de release e **nunca** no Git. Sem ele, cai na identidade
     * sintética, que só serve para observar até onde o iPhone vai.
     */
    const val BLOCKER =
        "O iPhone direto exige a identidade de acessório MFi. Com o VMFI.LeapLink " +
            "provisionado, o handshake fecha; sem ele, a identidade sintética " +
            "para antes do vídeo."
}
