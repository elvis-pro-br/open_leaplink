package com.leaplink.app.diagnostics.carplay

/**
 * Resultado da sondagem de VPN do CarPlay com fio.
 *
 * O CarPlay por cabo só vira rede no Android por um túnel `VpnService` (ver
 * `transport/usb/carplay/network/CarPlayVpnService`): é o TUN que dá ao socket
 * AirPlay um caminho até o fe80:: do iPhone que chega pelo NCM. Se a LeapOS não
 * tiver a tela de consentimento de VPN, ou recusar um túnel IPv6 link-local, a
 * fase 3b inteira não existe naquele aparelho — e isso precisa aparecer na
 * telemetria antes de a mídia ser portada em cima dela.
 *
 * Só códigos controlados entram no log: nada de mensagem de exceção, nome de
 * rede, endereço do telefone ou identificador de aparelho.
 */
internal enum class CarPlayVpnProbeId {
    /** `VpnService.prepare` e, havendo Intent, se existe atividade que a atenda. */
    CONSENT_ACTIVITY,

    /** Outra VPN já ativa: ela e a nossa não convivem no mesmo aparelho. */
    ACTIVE_VPN,

    /** O usuário concedeu? Só a execução interativa sabe; a silenciosa pula. */
    CONSENT_GRANTED,

    /** `establish()` com o mesmo fe80::/64, MTU e allowlist que a sessão usa. */
    TUN_IPV6_LINK_LOCAL,

    /** O mesmo túnel em IPv4 privado: separa "VPN barrada" de "IPv6 recusado". */
    TUN_IPV4_FALLBACK,
}

internal enum class CarPlayVpnProbeStatus { PASS, FAIL, SKIP }

/** O que a sondagem conclui sobre a viabilidade da fase 3b neste aparelho. */
internal enum class CarPlayVpnVerdict {
    /** Consentimento e túnel IPv6 de pé: a fase 3b é viável aqui. */
    READY,

    /** A VPN sobe, mas não com fe80::/64 — precisaria de outro desenho de endereço. */
    IPV6_REJECTED,

    /** Nenhum túnel sobe, mesmo com consentimento: a fase 3b não passa por VpnService. */
    VPN_BLOCKED,

    /** Não há tela de consentimento neste sistema. Bloqueio de plataforma. */
    NO_CONSENT_UI,

    /** O usuário recusou. Diz respeito à pessoa, não ao aparelho. */
    CONSENT_DENIED,

    /** A fase interativa não rodou; a silenciosa só sabe o que não precisa de UI. */
    CONSENT_UNTESTED,

    UNKNOWN,
}

internal data class CarPlayVpnProbeCheck(
    val id: CarPlayVpnProbeId,
    val status: CarPlayVpnProbeStatus,
    val elapsedMs: Long = 0,
    val detail: String = "",
) {
    fun logLine(): String = "probe_version=1 event=check id=$id status=$status " +
        "elapsed_ms=$elapsedMs detail=${sanitizeProbeDetail(detail)}"
}

/** Mantém pontos (nomes de pacote do sistema) e troca todo o resto; teto de 64. */
internal fun sanitizeProbeDetail(detail: String): String =
    detail.replace(Regex("[^A-Za-z0-9_.]"), "_").take(64)

internal data class CarPlayVpnProbeReport(val checks: List<CarPlayVpnProbeCheck>) {
    private fun status(id: CarPlayVpnProbeId) = checks.lastOrNull { it.id == id }?.status
    private fun detail(id: CarPlayVpnProbeId) = checks.lastOrNull { it.id == id }?.detail ?: ""

    val activeVpnPresent: Boolean get() = status(CarPlayVpnProbeId.ACTIVE_VPN) == CarPlayVpnProbeStatus.FAIL

    val verdict: CarPlayVpnVerdict
        get() = when {
            // Lançar a tela é a prova; um prepare() que não resolve é só indício, então
            // a ausência real de UI pode chegar por qualquer um dos dois caminhos.
            status(CarPlayVpnProbeId.CONSENT_ACTIVITY) == CarPlayVpnProbeStatus.FAIL ||
                detail(CarPlayVpnProbeId.CONSENT_GRANTED) == ACTIVITY_NOT_FOUND -> CarPlayVpnVerdict.NO_CONSENT_UI
            status(CarPlayVpnProbeId.TUN_IPV6_LINK_LOCAL) == CarPlayVpnProbeStatus.PASS -> CarPlayVpnVerdict.READY
            status(CarPlayVpnProbeId.TUN_IPV6_LINK_LOCAL) == CarPlayVpnProbeStatus.FAIL &&
                status(CarPlayVpnProbeId.TUN_IPV4_FALLBACK) == CarPlayVpnProbeStatus.PASS ->
                CarPlayVpnVerdict.IPV6_REJECTED
            status(CarPlayVpnProbeId.TUN_IPV6_LINK_LOCAL) == CarPlayVpnProbeStatus.FAIL &&
                status(CarPlayVpnProbeId.TUN_IPV4_FALLBACK) == CarPlayVpnProbeStatus.FAIL ->
                CarPlayVpnVerdict.VPN_BLOCKED
            status(CarPlayVpnProbeId.CONSENT_GRANTED) == CarPlayVpnProbeStatus.FAIL -> CarPlayVpnVerdict.CONSENT_DENIED
            status(CarPlayVpnProbeId.CONSENT_GRANTED).let {
                it == null || it == CarPlayVpnProbeStatus.SKIP
            } -> CarPlayVpnVerdict.CONSENT_UNTESTED
            else -> CarPlayVpnVerdict.UNKNOWN
        }

    fun logLine(): String = "probe_version=1 event=summary verdict=$verdict " +
        "consent_ui=${status(CarPlayVpnProbeId.CONSENT_ACTIVITY)} " +
        "consent_granted=${status(CarPlayVpnProbeId.CONSENT_GRANTED)} " +
        "tun_ipv6=${status(CarPlayVpnProbeId.TUN_IPV6_LINK_LOCAL)} " +
        "tun_ipv4=${status(CarPlayVpnProbeId.TUN_IPV4_FALLBACK)} " +
        "active_vpn=$activeVpnPresent " +
        "consent_handler=${sanitizeProbeDetail(detail(CarPlayVpnProbeId.CONSENT_ACTIVITY))} " +
        "phase3b_viable=${verdict == CarPlayVpnVerdict.READY}"

    /** Uma linha curta para a tela de diagnóstico; o log continua sendo a fonte. */
    fun uiLine(): String = buildString {
        append(verdict.name)
        for (check in checks) {
            append(" • ").append(check.id.name.lowercase()).append('=').append(check.status.name)
            if (check.detail.isNotEmpty()) append('(').append(sanitizeProbeDetail(check.detail)).append(')')
        }
    }

    internal companion object {
        /** Detalhe reservado: o sistema não tem atividade de consentimento de VPN. */
        const val ACTIVITY_NOT_FOUND = "ACTIVITY_NOT_FOUND"
    }
}

internal interface CarPlayVpnProbeBackend {
    fun check(id: CarPlayVpnProbeId): CarPlayVpnProbeCheck
}

/**
 * Roda os passos pedidos em ordem. Falha de um não esconde os outros nem interrompe
 * a sequência, cada passo é cronometrado, e uma exceção vira FAIL com a classe —
 * nunca com a mensagem. Sem Android, para ser testável na JVM.
 */
internal object CarPlayVpnProbeRunner {
    fun run(
        backend: CarPlayVpnProbeBackend,
        ids: List<CarPlayVpnProbeId>,
        emit: (CarPlayVpnProbeCheck) -> Unit,
    ): CarPlayVpnProbeReport {
        val checks = mutableListOf<CarPlayVpnProbeCheck>()
        for (id in ids) {
            val started = System.nanoTime()
            val check = try {
                backend.check(id).also { require(it.id == id) { "passo respondeu por outro id" } }
            } catch (failure: Exception) {
                CarPlayVpnProbeCheck(id, CarPlayVpnProbeStatus.FAIL, detail = failure.javaClass.simpleName)
            }.copy(elapsedMs = (System.nanoTime() - started) / 1_000_000)
            checks += check
            runCatching { emit(check) }
        }
        return CarPlayVpnProbeReport(checks.toList())
    }

    /** O que roda sem UI e sem subir túnel: pode ir no caminho normal de log. */
    val SILENT_IDS = listOf(CarPlayVpnProbeId.CONSENT_ACTIVITY, CarPlayVpnProbeId.ACTIVE_VPN)

    /** A sequência completa, que exige consentimento e sobe (e derruba) o túnel. */
    val FULL_IDS = listOf(
        CarPlayVpnProbeId.CONSENT_ACTIVITY,
        CarPlayVpnProbeId.ACTIVE_VPN,
        CarPlayVpnProbeId.CONSENT_GRANTED,
        CarPlayVpnProbeId.TUN_IPV6_LINK_LOCAL,
        CarPlayVpnProbeId.TUN_IPV4_FALLBACK,
    )
}
