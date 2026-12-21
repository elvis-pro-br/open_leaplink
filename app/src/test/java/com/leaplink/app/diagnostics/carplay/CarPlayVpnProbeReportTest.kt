package com.leaplink.app.diagnostics.carplay

import org.junit.Assert.*
import org.junit.Test

class CarPlayVpnProbeReportTest {

    private fun backend(answers: Map<CarPlayVpnProbeId, CarPlayVpnProbeCheck>) =
        object : CarPlayVpnProbeBackend {
            override fun check(id: CarPlayVpnProbeId): CarPlayVpnProbeCheck =
                answers[id] ?: throw IllegalStateException("passo sem resposta no teste")
        }

    private fun probeCheck(
        id: CarPlayVpnProbeId,
        status: CarPlayVpnProbeStatus,
        detail: String = "",
    ) = CarPlayVpnProbeCheck(id, status, detail = detail)

    private fun run(
        answers: Map<CarPlayVpnProbeId, CarPlayVpnProbeCheck>,
        ids: List<CarPlayVpnProbeId> = CarPlayVpnProbeRunner.FULL_IDS,
    ): CarPlayVpnProbeReport = CarPlayVpnProbeRunner.run(backend(answers), ids) {}

    private fun answers(
        consentUi: CarPlayVpnProbeStatus = CarPlayVpnProbeStatus.PASS,
        consentUiDetail: String = "com.android.vpndialogs",
        activeVpn: CarPlayVpnProbeStatus = CarPlayVpnProbeStatus.PASS,
        consentGranted: CarPlayVpnProbeStatus = CarPlayVpnProbeStatus.PASS,
        consentDetail: String = "GRANTED",
        ipv6: CarPlayVpnProbeStatus = CarPlayVpnProbeStatus.PASS,
        ipv4: CarPlayVpnProbeStatus = CarPlayVpnProbeStatus.SKIP,
    ) = mapOf(
        CarPlayVpnProbeId.CONSENT_ACTIVITY to probeCheck(CarPlayVpnProbeId.CONSENT_ACTIVITY, consentUi, consentUiDetail),
        CarPlayVpnProbeId.ACTIVE_VPN to probeCheck(CarPlayVpnProbeId.ACTIVE_VPN, activeVpn, "NONE"),
        CarPlayVpnProbeId.CONSENT_GRANTED to probeCheck(CarPlayVpnProbeId.CONSENT_GRANTED, consentGranted, consentDetail),
        CarPlayVpnProbeId.TUN_IPV6_LINK_LOCAL to probeCheck(CarPlayVpnProbeId.TUN_IPV6_LINK_LOCAL, ipv6, "ESTABLISHED"),
        CarPlayVpnProbeId.TUN_IPV4_FALLBACK to probeCheck(CarPlayVpnProbeId.TUN_IPV4_FALLBACK, ipv4, "ESTABLISHED"),
    )

    @Test fun tunnelUpIsTheOnlyReadyVerdict() {
        val report = run(answers())
        assertEquals(CarPlayVpnVerdict.READY, report.verdict)
        assertTrue(report.logLine().contains("phase3b_viable=true"))
        assertTrue(report.uiLine().startsWith("READY"))
    }

    @Test fun ipv6RefusedIsNotTheSameAsVpnBlocked() {
        val refused = run(
            answers(ipv6 = CarPlayVpnProbeStatus.FAIL, ipv4 = CarPlayVpnProbeStatus.PASS),
        )
        assertEquals(CarPlayVpnVerdict.IPV6_REJECTED, refused.verdict)

        val blocked = run(
            answers(ipv6 = CarPlayVpnProbeStatus.FAIL, ipv4 = CarPlayVpnProbeStatus.FAIL),
        )
        assertEquals(CarPlayVpnVerdict.VPN_BLOCKED, blocked.verdict)
        assertTrue(blocked.logLine().contains("phase3b_viable=false"))
    }

    /** Sem tela de consentimento a fase 3b não existe, venha isso do prepare ou do lançamento. */
    @Test fun missingConsentUiWinsOverEveryOtherVerdict() {
        val unresolved = run(
            answers(consentUi = CarPlayVpnProbeStatus.FAIL, consentUiDetail = "ACTIVITY_NOT_FOUND"),
        )
        assertEquals(CarPlayVpnVerdict.NO_CONSENT_UI, unresolved.verdict)

        val launchFailed = run(
            answers(
                consentGranted = CarPlayVpnProbeStatus.FAIL,
                consentDetail = CarPlayVpnProbeReport.ACTIVITY_NOT_FOUND,
                ipv6 = CarPlayVpnProbeStatus.SKIP,
            ),
        )
        assertEquals(CarPlayVpnVerdict.NO_CONSENT_UI, launchFailed.verdict)
    }

    @Test fun refusalByThePersonIsNotAFailureOfTheHeadUnit() {
        val report = run(
            answers(
                consentGranted = CarPlayVpnProbeStatus.FAIL,
                consentDetail = "DENIED",
                ipv6 = CarPlayVpnProbeStatus.SKIP,
            ),
        )
        assertEquals(CarPlayVpnVerdict.CONSENT_DENIED, report.verdict)
    }

    @Test fun silentPhaseNeverClaimsMoreThanItMeasured() {
        val report = run(answers(), CarPlayVpnProbeRunner.SILENT_IDS)
        assertEquals(CarPlayVpnVerdict.CONSENT_UNTESTED, report.verdict)
        assertEquals(2, report.checks.size)
        assertTrue(report.logLine().contains("tun_ipv6=null"))
        assertTrue(report.logLine().contains("phase3b_viable=false"))
    }

    @Test fun activeVpnIsReportedWithoutHidingTheTunnelResult() {
        val report = run(answers(activeVpn = CarPlayVpnProbeStatus.FAIL))
        assertTrue(report.activeVpnPresent)
        assertEquals(CarPlayVpnVerdict.READY, report.verdict)
        assertTrue(report.logLine().contains("active_vpn=true"))
    }

    @Test fun oneFailingStepNeitherStopsTheRunNorLeaksItsMessage() {
        val emitted = mutableListOf<CarPlayVpnProbeCheck>()
        val answers = answers().toMutableMap()
        answers.remove(CarPlayVpnProbeId.ACTIVE_VPN) // o backend lança neste passo
        val report = CarPlayVpnProbeRunner.run(backend(answers), CarPlayVpnProbeRunner.FULL_IDS, emitted::add)

        assertEquals(5, report.checks.size)
        assertEquals(5, emitted.size)
        val failed = report.checks.single { it.id == CarPlayVpnProbeId.ACTIVE_VPN }
        assertEquals(CarPlayVpnProbeStatus.FAIL, failed.status)
        assertEquals("IllegalStateException", failed.detail)
        assertFalse(failed.logLine().contains("passo sem resposta"))
        assertEquals(CarPlayVpnVerdict.READY, report.verdict)
    }

    /**
     * O detalhe é um código escolhido por quem sonda — a higiene aqui é de formato:
     * um só token, sem espaço nem dois-pontos para não quebrar o parser do log, e
     * com teto, para uma mensagem de exceção vazada não virar um log de 4 KB.
     */
    @Test fun logLineKeepsOneBoundedToken() {
        val noisy = probeCheck(
            CarPlayVpnProbeId.CONSENT_ACTIVITY,
            CarPlayVpnProbeStatus.FAIL,
            "falhou: fe80::1 porta 7000 " + "x".repeat(128),
        )
        val line = noisy.logLine()
        val detail = line.substringAfter("detail=")
        assertFalse(detail.contains(" "))
        assertFalse(detail.contains(":"))
        assertEquals(64, detail.length)
        assertTrue(line.startsWith("probe_version=1 event=check id=CONSENT_ACTIVITY status=FAIL"))
    }

    @Test fun eachStepIsTimedByTheRunner() {
        val slow = object : CarPlayVpnProbeBackend {
            override fun check(id: CarPlayVpnProbeId): CarPlayVpnProbeCheck {
                Thread.sleep(2)
                return probeCheck(id, CarPlayVpnProbeStatus.PASS)
            }
        }
        val report = CarPlayVpnProbeRunner.run(slow, CarPlayVpnProbeRunner.SILENT_IDS) {}
        assertTrue(report.checks.all { it.elapsedMs >= 1 })
    }
}
