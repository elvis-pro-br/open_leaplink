package com.leaplink.app

/**
 * Recursos do LeapLink. Na v040, Android Auto por USB e por WPP/Wi-Fi Direct.
 *
 * Recursos herdados do OpenAutoLink que ficam fora da v1 são desligados aqui
 * em vez de apagados, para poderem voltar depois. São `const` para o
 * compilador/R8 descartar os ramos desligados.
 */
object FeatureFlags {
    /** Interface técnica original, preservada para futuras fases do port. */
    const val LEGACY_SETTINGS = false

    /**
     * Transportes sem fio: hotspot/TCP, WPP (Android Auto Wireless via
     * Bluetooth). Na v040, WAA_DIRECT limita a entrada a uma seleção de telefone
     * com grupo P2P vivo. Descoberta do companion GM e HFP fictício ficam fora
     * desse caminho; o C10 mantém seus próprios perfis de áudio Bluetooth.
     */
    const val WIRELESS = true

    /** C10: telefone conecta diretamente ao grupo local; não usa o proxy GM. */
    const val WAA_DIRECT = true

    /** Coleta/contribuição de telemetria EV herdada do OpenAutoLink (GM). */
    const val EV_TELEMETRY = false

    // ── Protocolos de projeção ────────────────────────────────────────────
    //
    // A 0.3.7 introduziu as abas de protocolo e o quadro de projeção comum.
    // As abas aparecem mesmo com o protocolo desligado — é o lugar onde o
    // usuário vê que existem e por que ainda não funcionam.

    /**
     * Android Auto por cabo (AOA v2). O caminho que está em produção.
     *
     * Não há interruptor para desligá-lo: sem ele o app não tem função.
     */
    const val PROTOCOL_ANDROID_AUTO = true

    /**
     * CarPlay com iPhone — **em desenvolvimento**.
     *
     * Só o **iPhone direto no cabo**. CarPlay pelo dongle é a aba
     * [PROTOCOL_CARLINKIT].
     *
     * 1. **iPhone direto** (o que está sendo portado, ver
     *    `docs/PORTING-CARPLAY.md`): a central é host USB, faz o iPhone trocar
     *    para o modo CarPlay e fala lockdown, carkit e iAP2 pelo multiplexador.
     *    Portado, testado em JVM e integrado ao app: USB, lockdown, iAP2, VPN/NCM,
     *    AirPlay (pareamento, MFiSAP), mídia, toque, teclas, modo noturno, o
     *    `CarPlayController` no `SessionManager` e a tela de projeção. Falta a
     *    bancada no C10 (ver `docs/PORTING-CARPLAY.md`, Fase 6). Com a flag ligada,
     *    a sondagem ([CARPLAY_HANDSHAKE_PROBE]) dá lugar à sessão de verdade.
     *
     * Com a flag ligada, o iPhone no cabo deixa de ir para a sondagem e vira
     * sessão (`CarPlayController`): consentimento de VPN na primeira vez, o
     * "Confiar" no iPhone, e a projeção. O Android Auto e o CarPlay nunca rodam
     * juntos — um bloqueia o outro nos dois sentidos.
     */
    const val PROTOCOL_CARPLAY = true

    /**
     * Sondagem do CarPlay com fio — diagnóstico, **sem projeção**.
     *
     * Com um iPhone no cabo, o app percorre USB, multiplexador, lockdown
     * ("Confiar neste computador?" no iPhone), carkit e iAP2, e grava na
     * telemetria até onde o iPhone foi (`CarPlayHandshake`). Com a identidade
     * de teste o fim esperado é o iPhone recusar a prova MFi do iAP2 — e chegar
     * lá já valida todas as camadas portadas. Mesmo espírito do diagnóstico sem
     * fio da 0.3.6: medir no carro antes de ligar o protocolo.
     *
     * Independe de [PROTOCOL_CARPLAY]: a aba continua dizendo o que falta.
     */
    const val CARPLAY_HANDSHAKE_PROBE = true

    /**
     * Dongle Carlinkit — **em desenvolvimento**, roteiro em
     * `docs/PORTING-CARLINKIT.md`.
     *
     * O dongle executa CarPlay e Android Auto, com e sem fio, e entrega vídeo e
     * áudio prontos pelo protocolo dele. Todo o código mora no pacote
     * `carlinkit/`, isolado do Android Auto e do CarPlay nativos
     * (`CarlinkitIsolationContractTest`).
     *
     * Ligado (fase 2): plugar o dongle abre a tela própria do Carlinkit e
     * projeta com imagem e toque; o áudio é a fase 3. Desligado, nada do pacote
     * roda além da sondagem ([CARLINKIT_PROBE]) e o dongle aparece na lista com o
     * motivo de ainda não projetar.
     *
     * Prioridade: com o celular no cabo da central, o AA ou o CarPlay nativos
     * conectam; o dongle só assume quando o usuário toca nele
     * (`ProjectionArbiter.chooseByUser`).
     */
    const val PROTOCOL_CARLINKIT = true

    /**
     * Sondagem do dongle Carlinkit — diagnóstico, **sem projeção**.
     *
     * Com o dongle no cabo e nenhum celular no cabo da central, o app abre o
     * dongle, inicializa, espera um celular pareado conectar e grava na
     * telemetria até onde chegou (`CarlinkitHandshake`). Tocar no dongle na
     * lista roda de novo. Mesmo espírito de [CARPLAY_HANDSHAKE_PROBE]: medir no
     * carro antes de ligar o protocolo.
     *
     * Só roda com [PROTOCOL_CARLINKIT] desligado: com ele ligado, quem abre o
     * dongle é a sessão de projeção.
     */
    const val CARLINKIT_PROBE = true
}
