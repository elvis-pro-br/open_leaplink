package com.leaplink.app.video

import com.leaplink.app.protocol.ProtocolKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectionGeometryTest {

    // Painel do C10 medido em campo e o codec 1080p que o celular escolhe.
    private val panelW = 2914
    private val panelH = 1134

    @Test fun `android auto anchors top-left and covers the frame`() {
        // O telefone ignora UiConfig.margins e alinha a UI no topo-esquerda;
        // centralizar cortaria o topo e revelaria a faixa de margem de baixo.
        assertEquals(
            ProjectionGeometry.Anchor.TOP_LEFT,
            ProjectionGeometry.anchorFor(ProtocolKind.ANDROID_AUTO),
        )
        assertEquals(
            ProjectionGeometry.Fit.COVER,
            ProjectionGeometry.fitFor(ProtocolKind.ANDROID_AUTO),
        )
    }

    @Test fun `carplay and carlinkit center the frame and fit it whole`() {
        // Recortar e destrutivo: o CarPlay poe o dock numa borda e o Carlinkit
        // desenha a propria barra.
        for (kind in listOf(ProtocolKind.CARPLAY, ProtocolKind.CARLINKIT)) {
            assertEquals(ProjectionGeometry.Anchor.CENTER, ProjectionGeometry.anchorFor(kind))
            assertEquals(ProjectionGeometry.Fit.CONTAIN, ProjectionGeometry.fitFor(kind))
        }
    }

    @Test fun `only android auto has frame margins`() {
        for (kind in listOf(ProtocolKind.CARPLAY, ProtocolKind.CARLINKIT)) {
            assertEquals(
                0 to 0,
                ProjectionGeometry.margins(kind, 1920, 1080, panelW, panelH, true, 0, 0),
            )
        }
        val (wm, hm) = ProjectionGeometry.margins(
            ProtocolKind.ANDROID_AUTO, 1920, 1080, panelW, panelH, true, 0, 0,
        )
        // Painel largo (2.57:1) com codec 16:9: a margem sai na altura.
        assertEquals(0, wm)
        assertTrue("esperava margem de altura, veio $hm", hm > 0)
    }

    @Test fun `the android auto inner rect matches the panel aspect`() {
        val layout = ProjectionGeometry.layout(
            ProtocolKind.ANDROID_AUTO, 1920, 1080, panelW, panelH,
        )
        val innerAspect = layout.innerWidth.toDouble() / layout.innerHeight
        val panelAspect = panelW.toDouble() / panelH
        assertTrue(
            "interior $innerAspect vs painel $panelAspect",
            kotlin.math.abs(innerAspect - panelAspect) / panelAspect < 0.01,
        )
    }

    @Test fun `the android auto surface overflows so the margin band leaves the screen`() {
        val layout = ProjectionGeometry.layout(
            ProtocolKind.ANDROID_AUTO, 1920, 1080, panelW, panelH,
        )
        // A superficie recebe o frame inteiro escalado, entao ela e MAIOR que
        // o quadro — a parte de margem transborda e e recortada.
        assertTrue(layout.surfaceHeight > panelH)
        assertEquals(0, layout.offsetX)
        assertEquals(0, layout.offsetY)
    }

    @Test fun `a matching aspect needs no margin and no overflow`() {
        val layout = ProjectionGeometry.layout(
            ProtocolKind.ANDROID_AUTO, 1920, 1080, 1920, 1080,
        )
        assertEquals(0, layout.widthMargin)
        assertEquals(0, layout.heightMargin)
        assertEquals(1920, layout.surfaceWidth)
        assertEquals(1080, layout.surfaceHeight)
    }

    @Test fun `a carplay frame of the requested size fills the rect exactly`() {
        // E a central que pede a resolucao, entao o caso normal e casar.
        val layout = ProjectionGeometry.layout(
            ProtocolKind.CARPLAY, panelW, panelH, panelW, panelH,
        )
        assertEquals(panelW, layout.surfaceWidth)
        assertEquals(panelH, layout.surfaceHeight)
        assertEquals(0, layout.offsetX)
        assertEquals(0, layout.offsetY)
    }

    @Test fun `an adapter that fixes its own mode is letterboxed, never cropped`() {
        // 1920x720 e um modo tipico de adaptador; num painel 2914x1134 ele
        // cabe inteiro, com barra preta, em vez de perder o dock no recorte.
        val layout = ProjectionGeometry.layout(
            ProtocolKind.CARLINKIT, 1920, 720, panelW, panelH,
        )
        assertTrue(layout.surfaceWidth <= panelW)
        assertTrue(layout.surfaceHeight <= panelH)
        assertTrue("devia sobrar barra na vertical", layout.offsetY > 0)
    }

    @Test fun `manual margins are used literally when auto is off`() {
        val layout = ProjectionGeometry.layout(
            ProtocolKind.ANDROID_AUTO, 1920, 1080, panelW, panelH,
            autoMargins = false, userWidthMargin = 100, userHeightMargin = 200,
        )
        assertEquals(100, layout.widthMargin)
        assertEquals(200, layout.heightMargin)
        assertEquals(1820, layout.innerWidth)
        assertEquals(880, layout.innerHeight)
    }

    @Test fun `an absurd manual margin cannot eat the whole frame`() {
        // Interior de 1px faria a escala explodir.
        val layout = ProjectionGeometry.layout(
            ProtocolKind.ANDROID_AUTO, 1920, 1080, panelW, panelH,
            autoMargins = false, userWidthMargin = 99_999, userHeightMargin = 99_999,
        )
        assertTrue(layout.innerWidth >= 1)
        assertTrue(layout.innerHeight >= 1)
        assertTrue(layout.surfaceWidth >= 1)
        assertTrue(layout.surfaceHeight >= 1)
    }

    @Test fun `no frame and no rect means no layout`() {
        assertTrue(ProjectionGeometry.layout(ProtocolKind.ANDROID_AUTO, 0, 0, panelW, panelH).isEmpty)
        assertTrue(ProjectionGeometry.layout(ProtocolKind.ANDROID_AUTO, 1920, 1080, 0, 0).isEmpty)
    }

    @Test fun `the android auto touch target is the whole rect`() {
        val layout = ProjectionGeometry.layout(
            ProtocolKind.ANDROID_AUTO, 1920, 1080, panelW, panelH,
        )
        val target = ProjectionGeometry.touchTarget(layout, panelW, panelH)
        assertEquals(panelW, target[0])
        assertEquals(panelH, target[1])
        assertEquals(0, target[2])
        assertEquals(0, target[3])
    }

    @Test fun `the black bars of a letterboxed frame are not touchable`() {
        // Um toque na barra nao tem para onde ir no espaco do protocolo, e
        // mapeado sobre o quadro inteiro viraria um toque errado na borda.
        val layout = ProjectionGeometry.layout(
            ProtocolKind.CARLINKIT, 1920, 720, panelW, panelH,
        )
        val target = ProjectionGeometry.touchTarget(layout, panelW, panelH)
        assertTrue(target[1] < panelH)
        assertEquals(layout.offsetY, target[3])
    }

    @Test fun `an empty layout still reports the rect as the touch target`() {
        val target = ProjectionGeometry.touchTarget(ProjectionGeometry.EMPTY, panelW, panelH)
        assertEquals(panelW, target[0])
        assertEquals(panelH, target[1])
    }
}
