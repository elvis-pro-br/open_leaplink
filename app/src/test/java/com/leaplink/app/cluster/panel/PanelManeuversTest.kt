package com.leaplink.app.cluster.panel

import org.junit.Assert.assertEquals
import org.junit.Test

class PanelManeuversTest {
    @Test fun `apple turns become Neusoft turn codes`() {
        assertEquals(1, PanelManeuvers.neusoftTurn(1, 0))   // esquerda
        assertEquals(2, PanelManeuvers.neusoftTurn(2, 0))   // direita
        assertEquals(8, PanelManeuvers.neusoftTurn(3, 0))   // em frente
        assertEquals(7, PanelManeuvers.neusoftTurn(4, 0))   // retorno
        assertEquals(12, PanelManeuvers.neusoftTurn(12, 0)) // destino
        assertEquals(72, PanelManeuvers.neusoftTurn(24, 0)) // destino à esquerda
        assertEquals(3, PanelManeuvers.neusoftTurn(49, 0))  // leve à esquerda
        assertEquals(6, PanelManeuvers.neusoftTurn(48, 0))  // curva fechada à direita
    }

    @Test fun `roundabouts follow the driving side`() {
        assertEquals(75, PanelManeuvers.neusoftTurn(6, 0))
        assertEquals(75, PanelManeuvers.neusoftTurn(30, 0))
        assertEquals(76, PanelManeuvers.neusoftTurn(6, 1))
    }

    @Test fun `distances read like the panel showed them`() {
        assertEquals("120" to "m", PanelManeuvers.distanceParts(123))
        assertEquals("0" to "m", PanelManeuvers.distanceParts(4))
        assertEquals("1,3" to "km", PanelManeuvers.distanceParts(1_340))
    }

    @Test fun `remaining time rounds up to minutes`() {
        assertEquals("3 min", PanelManeuvers.timeText(125))
        assertEquals("1 h 5 min", PanelManeuvers.timeText(3_900))
    }
}
