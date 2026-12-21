package com.leaplink.app.transport.usb.carplay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * O codec plist virou testável quando saiu do `android.util.Xml` para o
 * `javax.xml` — e é justamente aqui que as proteções estruturais precisam de
 * prova, incluindo a do DOCTYPE da Apple não virar busca na rede.
 */
class LockdownPlistCodecTest {

    private fun plist(body: String) =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
            "<plist version=\"1.0\">$body</plist>"

    @Test fun `round trips the value types lockdown actually uses`() {
        val original = LockdownPlistValue.Dictionary(
            linkedMapOf(
                "Request" to LockdownPlistValue.Text("Pair"),
                "Port" to LockdownPlistValue.Integer(62078),
                "EnableSessionSSL" to LockdownPlistValue.Boolean(true),
                "Off" to LockdownPlistValue.Boolean(false),
                "Blob" to LockdownPlistValue.Data(byteArrayOf(1, 2, 3, 0, 127, -128)),
            ),
        )

        val decoded = LockdownPlistCodec.decode(LockdownPlistCodec.encode(original))

        assertEquals(LockdownPlistValue.Text("Pair"), decoded.entries["Request"])
        assertEquals(LockdownPlistValue.Integer(62078), decoded.entries["Port"])
        assertEquals(LockdownPlistValue.Boolean(true), decoded.entries["EnableSessionSSL"])
        assertEquals(LockdownPlistValue.Boolean(false), decoded.entries["Off"])
        assertArrayEquals(
            byteArrayOf(1, 2, 3, 0, 127, -128),
            (decoded.entries["Blob"] as LockdownPlistValue.Data).bytes,
        )
    }

    @Test fun `accepts the apple doctype without fetching it`() {
        // O encode emite o DOCTYPE da Apple; decodificar o próprio encode prova
        // que ele é aceito. Se a resolução externa estivesse ligada, este teste
        // tentaria sair para a rede (e falharia ou penduraria).
        val message = LockdownPlistValue.Dictionary(
            linkedMapOf("Request" to LockdownPlistValue.Text("QueryType")),
        )
        val xml = LockdownPlistCodec.encode(message)
        assertTrue("o encode traz o DOCTYPE", xml.contains("Apple//DTD PLIST 1.0"))

        val decoded = LockdownPlistCodec.decode(xml)
        assertEquals(LockdownPlistValue.Text("QueryType"), decoded.entries["Request"])
    }

    @Test fun `refuses an external entity`() {
        val hostile = "<?xml version=\"1.0\"?>" +
            "<!DOCTYPE plist [<!ENTITY x SYSTEM \"file:///etc/passwd\">]>" +
            "<plist version=\"1.0\"><dict><key>a</key><string>&x;</string></dict></plist>"

        // Ou falha, ou devolve a entidade vazia — o que não pode é vazar arquivo.
        val outcome = runCatching { LockdownPlistCodec.decode(hostile) }
        outcome.onSuccess { decoded ->
            val value = (decoded.entries["a"] as LockdownPlistValue.Text).value
            assertTrue("nada de conteúdo externo", value.isBlank())
        }
    }

    @Test fun `nested dictionaries decode, as the Pair request needs`() {
        val decoded = LockdownPlistCodec.decode(
            plist(
                "<dict><key>PairRecord</key><dict>" +
                    "<key>HostID</key><string>abc</string>" +
                    "</dict></dict>",
            ),
        )
        val inner = decoded.entries["PairRecord"] as LockdownPlistValue.Dictionary
        assertEquals(LockdownPlistValue.Text("abc"), inner.entries["HostID"])
    }

    @Test fun `rejects a duplicate key`() {
        assertThrows(CarPlayUsbException.Protocol::class.java) {
            LockdownPlistCodec.decode(
                plist("<dict><key>a</key><string>1</string><key>a</key><string>2</string></dict>"),
            )
        }
    }

    @Test fun `rejects a key without a value`() {
        assertThrows(CarPlayUsbException.Protocol::class.java) {
            LockdownPlistCodec.decode(plist("<dict><key>a</key></dict>"))
        }
    }

    @Test fun `rejects a root that is not a dict`() {
        assertThrows(CarPlayUsbException.Protocol::class.java) {
            LockdownPlistCodec.decode(plist("<string>nope</string>"))
        }
    }

    @Test fun `rejects a root element that is not plist`() {
        assertThrows(CarPlayUsbException.Protocol::class.java) {
            LockdownPlistCodec.decode("<notplist><dict/></notplist>")
        }
    }

    @Test fun `rejects an unsupported value element`() {
        assertThrows(CarPlayUsbException.Protocol::class.java) {
            LockdownPlistCodec.decode(
                plist("<dict><key>a</key><array><string>x</string></array></dict>"),
            )
        }
    }

    @Test fun `rejects a non numeric integer`() {
        assertThrows(CarPlayUsbException.Protocol::class.java) {
            LockdownPlistCodec.decode(plist("<dict><key>a</key><integer>abc</integer></dict>"))
        }
    }

    @Test fun `rejects invalid base64 data`() {
        assertThrows(CarPlayUsbException.Protocol::class.java) {
            LockdownPlistCodec.decode(plist("<dict><key>a</key><data>!!!!</data></dict>"))
        }
    }

    @Test fun `rejects a non empty boolean element`() {
        assertThrows(CarPlayUsbException.Protocol::class.java) {
            LockdownPlistCodec.decode(plist("<dict><key>a</key><true>x</true></dict>"))
        }
    }

    @Test fun `tolerates whitespace between elements and inside data`() {
        val decoded = LockdownPlistCodec.decode(
            plist(
                "<dict>\n  <key>a</key>\n  <data>AQID\n  BAUG</data>\n</dict>",
            ),
        )
        assertArrayEquals(
            byteArrayOf(1, 2, 3, 4, 5, 6),
            (decoded.entries["a"] as LockdownPlistValue.Data).bytes,
        )
    }

    @Test fun `escapes and unescapes xml metacharacters in text`() {
        val original = LockdownPlistValue.Dictionary(
            linkedMapOf("Label" to LockdownPlistValue.Text("Leap & <Link> \"x\" 'y'")),
        )
        val decoded = LockdownPlistCodec.decode(LockdownPlistCodec.encode(original))
        assertEquals(
            LockdownPlistValue.Text("Leap & <Link> \"x\" 'y'"),
            decoded.entries["Label"],
        )
    }

    @Test fun `refuses to encode past the nesting limit`() {
        // Um dicionário encaixado fundo demais é recusado na saída, não só na
        // entrada: senão mandaríamos ao iPhone algo que nós mesmos recusamos.
        var value: LockdownPlistValue = LockdownPlistValue.Text("deep")
        repeat(LockdownPlistCodec.MAXIMUM_NESTING + 2) {
            value = LockdownPlistValue.Dictionary(linkedMapOf("n" to value))
        }
        assertThrows(CarPlayUsbException.Protocol::class.java) {
            LockdownPlistCodec.encode(value as LockdownPlistValue.Dictionary)
        }
    }

    @Test fun `data copies its bytes in and out`() {
        val source = byteArrayOf(9, 9, 9)
        val data = LockdownPlistValue.Data(source)
        source[0] = 0
        assertEquals("mutar a origem não afeta o valor", 9, data.bytes[0].toInt())
        data.bytes[0] = 0
        assertEquals("mutar a cópia não afeta o valor", 9, data.bytes[0].toInt())
    }
}
