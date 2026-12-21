package com.leaplink.app.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolKindTest {

    @Test fun `the three protocols project in this version`() {
        assertEquals(
            listOf(ProtocolKind.ANDROID_AUTO, ProtocolKind.CARPLAY, ProtocolKind.CARLINKIT),
            ProtocolKind.enabledKinds(),
        )
        assertEquals(ProtocolKind.ANDROID_AUTO, ProtocolKind.DEFAULT)
    }

    @Test fun `the three tabs exist even with two of them off`() {
        // Esconder o desligado faria o app parecer que so tem Android Auto.
        assertEquals(
            listOf(ProtocolKind.ANDROID_AUTO, ProtocolKind.CARPLAY, ProtocolKind.CARLINKIT),
            ProtocolKind.TABS,
        )
    }

    @Test fun `a disabled protocol says what is missing, not when`() {
        for (kind in ProtocolKind.entries.filterNot { it.enabled }) {
            assertTrue(kind.pendingReason.isNotBlank())
            assertFalse(
                "o motivo nao pode ser uma promessa de prazo",
                kind.pendingReason.contains("breve", ignoreCase = true),
            )
        }
    }

    @Test fun `an enabled protocol has nothing pending to explain`() {
        assertEquals("", ProtocolKind.ANDROID_AUTO.pendingReason)
        for (kind in ProtocolKind.entries.filter { it.enabled }) {
            assertEquals("", kind.pendingReason)
        }
    }

    @Test fun `a preference pointing at a disabled protocol falls back`() {
        // Abrir numa aba que nao conecta pareceria um app travado.
        val carlinkit = if (ProtocolKind.CARLINKIT.enabled) ProtocolKind.CARLINKIT else ProtocolKind.DEFAULT
        assertEquals(carlinkit, ProtocolKind.fromPreference("CARLINKIT"))
        assertEquals(ProtocolKind.CARPLAY, ProtocolKind.fromPreference("CARPLAY"))
        assertEquals(ProtocolKind.DEFAULT, ProtocolKind.fromPreference("lixo"))
        assertEquals(ProtocolKind.DEFAULT, ProtocolKind.fromPreference(null))
        assertEquals(ProtocolKind.ANDROID_AUTO, ProtocolKind.fromPreference("android_auto"))
    }

    @Test fun `a stored memory keeps its protocol even while it is disabled`() {
        // A diferenca que importa em relacao a fromPreference: a memoria de um
        // iPhone continua sendo CarPlay, senao a lista mentiria e a proxima
        // plugada mandaria o iPhone para a sondagem AOA.
        assertEquals(ProtocolKind.CARPLAY, ProtocolKind.fromStoredName("CARPLAY"))
        assertEquals(ProtocolKind.CARLINKIT, ProtocolKind.fromStoredName("carlinkit"))
    }

    @Test fun `the old autokit name reads as carlinkit`() {
        // Nome do protocolo do dongle até a 0.3.8.
        assertEquals(ProtocolKind.CARLINKIT, ProtocolKind.fromStoredName("AUTOKIT"))
        assertEquals(ProtocolKind.CARLINKIT, ProtocolKind.fromStoredName("autokit"))
    }

    @Test fun `carlinkit is labeled carlinkit`() {
        assertEquals("AutoKit", ProtocolKind.CARLINKIT.label)
    }

    @Test fun `an unknown stored name does not discard the memory`() {
        // Gravado por uma versao mais nova: cai no padrao em vez de virar null.
        assertEquals(ProtocolKind.DEFAULT, ProtocolKind.fromStoredName("HICAR"))
        assertEquals(ProtocolKind.DEFAULT, ProtocolKind.fromStoredName(""))
        assertEquals(ProtocolKind.DEFAULT, ProtocolKind.fromStoredName(null))
    }
}
