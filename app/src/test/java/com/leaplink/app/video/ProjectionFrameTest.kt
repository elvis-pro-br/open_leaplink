package com.leaplink.app.video

import org.junit.Assert.assertEquals
import org.junit.Test

class ProjectionFrameTest {

    private fun insets(t: Int = 0, b: Int = 0, l: Int = 0, r: Int = 0) =
        ProjectionFrame.Insets(t, b, l, r)

    private val status = insets(t = 72)
    private val nav = insets(b = 120)
    private val cutout = insets(t = 40, r = 30)

    private fun frame(mode: String) = ProjectionFrame.insets(mode, status, nav, cutout)

    @Test fun `fullscreen reserves nothing`() {
        // A projecao ocupa o painel inteiro e as barras ficam escondidas.
        assertEquals(ProjectionFrame.Insets(), frame(ProjectionFrame.MODE_FULLSCREEN_IMMERSIVE))
    }

    @Test fun `visible bars reserve both bars and the cutout`() {
        // Cada borda fica com o maior entre as barras e o recorte.
        assertEquals(insets(t = 72, b = 120, r = 30), frame(ProjectionFrame.MODE_SYSTEM_UI_VISIBLE))
    }

    @Test fun `hiding the status bar keeps the navigation bar reserved`() {
        // A barra de baixo continua a mostra e nao pode cobrir a projecao.
        assertEquals(nav, frame(ProjectionFrame.MODE_STATUS_BAR_HIDDEN))
    }

    @Test fun `hiding the navigation bar keeps the status bar reserved`() {
        assertEquals(status, frame(ProjectionFrame.MODE_NAV_BAR_HIDDEN))
    }

    @Test fun `side bars are reserved on their own edge`() {
        // Paineis com a barra de navegacao na lateral.
        val result = ProjectionFrame.insets(
            ProjectionFrame.MODE_SYSTEM_UI_VISIBLE,
            statusBars = insets(t = 50),
            navigationBars = insets(l = 96),
            displayCutout = insets(),
        )
        assertEquals(insets(t = 50, l = 96), result)
    }

    @Test fun `an unknown display mode reserves nothing`() {
        assertEquals(ProjectionFrame.Insets(), frame("qualquer_coisa"))
    }

    @Test fun `the rect is the panel minus the reserves`() {
        val rect = ProjectionFrame.rect(2914, 1134, insets(t = 56, b = 90, l = 0, r = 24))
        assertEquals(2890 to 988, rect)
    }

    @Test fun `an unmeasured panel has no rect`() {
        assertEquals(0 to 0, ProjectionFrame.rect(0, 1134, insets()))
        assertEquals(0 to 0, ProjectionFrame.rect(2914, 0, insets()))
    }

    @Test fun `reserves bigger than the panel still leave a rect`() {
        // Sem isto a projecao ficaria sem area e sem forma de o usuario voltar
        // atras olhando a tela.
        val rect = ProjectionFrame.rect(800, 480, insets(t = 900, b = 900, l = 900, r = 900))
        assertEquals(1 to 1, rect)
    }
}
