package com.leaplink.app.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

class DonationClientTest {
    private class FakeConnection(url: URL, private val code: Int, private val body: String) :
        HttpURLConnection(url) {
        val sent = ByteArrayOutputStream()
        override fun getResponseCode() = code
        override fun getInputStream(): InputStream = ByteArrayInputStream(body.toByteArray())
        override fun getOutputStream(): OutputStream = sent
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
    }

    private fun client(code: Int, body: String, seen: MutableList<FakeConnection> = mutableListOf()) =
        DonationClient("https://leapbrasil.club/doacao/") { url ->
            FakeConnection(url, code, body).also { seen += it }
        }

    @Test
    fun createsChargeForAllowedAmount() {
        val seen = mutableListOf<FakeConnection>()
        val charge = client(201, """{"id":"ORD01HRYFWNYRE1MR1E60MW3X0T2P","valor":20,"beneficiario":"JailLeap",
            "qr_code":"000201pix","qr_code_base64":"iVBO","status":"pendente"}""", seen)
            .create(20).getOrThrow()
        assertEquals(DonationCharge("ORD01HRYFWNYRE1MR1E60MW3X0T2P", 20, "000201pix", "iVBO"), charge)
        assertEquals("https://leapbrasil.club/doacao/pix", seen.single().url.toString())
        assertEquals("POST", seen.single().requestMethod)
        assertEquals("""{"valor":20}""", seen.single().sent.toString())
    }

    @Test
    fun offersExactlyTheFourAmounts() {
        assertEquals(listOf(10, 20, 50, 100), DONATION_AMOUNTS)
        val seen = mutableListOf<FakeConnection>()
        assertTrue(client(201, "{}", seen).create(15).isFailure)
        assertTrue(seen.isEmpty())
    }

    @Test
    fun mapsServerStatus() {
        assertEquals(DonationStatus.APPROVED, client(200, """{"status":"aprovado"}""").status("ORD01HRYFWNYRE1MR1E60MW3X0T2P").getOrThrow())
        assertEquals(DonationStatus.PENDING, client(200, """{"status":"pendente"}""").status("ORD01HRYFWNYRE1MR1E60MW3X0T2P").getOrThrow())
        assertEquals(DonationStatus.EXPIRED, client(200, """{"status":"expirado"}""").status("ORD01HRYFWNYRE1MR1E60MW3X0T2P").getOrThrow())
        assertEquals(DonationStatus.FAILED, client(200, """{"status":"recusado"}""").status("ORD01HRYFWNYRE1MR1E60MW3X0T2P").getOrThrow())
    }

    @Test
    fun rejectsMalformedIdWithoutNetwork() {
        val seen = mutableListOf<FakeConnection>()
        assertTrue(client(200, "{}", seen).status("../x").isFailure)
        assertTrue(client(200, "{}", seen).status("ord01").isFailure)
        assertTrue(seen.isEmpty())
    }

    @Test
    fun httpErrorKeepsCodeForTheMessage() {
        val error = client(429, "{}").create(10).exceptionOrNull()
        assertEquals(429, (error as DonationHttpException).code)
        assertTrue(failureMessage(error).contains("Aguarde"))
    }

    @Test
    fun refusesCleartextEndpoint() {
        val seen = mutableListOf<FakeConnection>()
        val plain = DonationClient("http://leapbrasil.club/doacao") { FakeConnection(it, 201, "{}").also { c -> seen += c } }
        assertTrue(plain.create(10).isFailure)
        assertTrue(seen.isEmpty())
    }

    @Test
    fun incompleteChargeIsFailure() {
        assertTrue(client(201, """{"id":"ORD01HRYFWNYRE1MR1E60MW3X0T2P"}""").create(10).isFailure)
    }

    @Test
    fun thankYouNamesAmountAndPurpose() {
        val text = thankYouMessage(20)
        assertTrue(text.contains("R$ 20,00"))
        assertTrue(text.contains("bancar e acelerar"))
    }

    @Test
    fun formatsReais() {
        assertEquals("R$ 50,00", formatReais(50))
    }
}
