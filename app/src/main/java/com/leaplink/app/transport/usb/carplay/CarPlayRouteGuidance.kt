package com.leaplink.app.transport.usb.carplay

import com.leaplink.app.transport.usb.carplay.iap2.Iap2Frame
import com.leaplink.app.transport.usb.carplay.iap2.Iap2RouteGuidance
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

// REVERSIVEL(cartao-navegacao-painel): arquivo novo, apagar para reverter.

/**
 * A próxima manobra do CarPlay direto (cabo ou sem fio), no molde de
 * [CarPlayNowPlaying]: os clientes iAP2 entregam os quadros de rota aqui e o cartão
 * de navegação do painel ([com.leaplink.app.media.PanelNavigation]) lê [current].
 */
object CarPlayRouteGuidance {
    private val parser = Iap2RouteGuidance()

    private val _current = MutableStateFlow<Iap2RouteGuidance.Snapshot?>(null)
    val current: StateFlow<Iap2RouteGuidance.Snapshot?> = _current.asStateFlow()

    private val _lanes = MutableStateFlow<List<Iap2RouteGuidance.Lane>>(emptyList())
    /** As faixas da manobra atual (iAP2 0x5204), para a tela "Navegação" do painel. */
    val lanes: StateFlow<List<Iap2RouteGuidance.Lane>> = _lanes.asStateFlow()

    /** Para os canais iAP2: ignora o que não é rota. */
    fun observe(frame: Iap2Frame) {
        if (frame.messageId != Iap2RouteGuidance.ROUTE_GUIDANCE_UPDATE &&
            frame.messageId != Iap2RouteGuidance.ROUTE_GUIDANCE_MANEUVER_UPDATE &&
            frame.messageId != Iap2RouteGuidance.LANE_GUIDANCE_INFORMATION) return
        synchronized(this) {
            val result = parser.observe(frame) ?: return
            _current.value = result.snapshot
            _lanes.value = parser.lanes()
        }
    }

    fun clear() {
        synchronized(this) {
            parser.clear()
            _current.value = null
            _lanes.value = emptyList()
        }
    }
}
