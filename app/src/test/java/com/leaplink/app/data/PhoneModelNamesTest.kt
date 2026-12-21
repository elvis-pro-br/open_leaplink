package com.leaplink.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhoneModelNamesTest {

    @Test fun `known code becomes the commercial name`() {
        // Exatamente o que o Galaxy A54 mandou no emulador e no carro.
        assertEquals("Galaxy A54 5G", PhoneModelNames.modelLabel("samsung SM-A546E", "SAMSUNG_Android"))
    }

    @Test fun `every regional variant of a known code is translated`() {
        for (code in listOf("SM-A546B", "SM-A546U1", "SM-A5460", "sm-a546e")) {
            assertEquals(code, "Galaxy A54 5G", PhoneModelNames.commercialName(code))
        }
    }

    @Test fun `unknown model does not repeat a manufacturer the first line already shows`() {
        assertEquals("SM-X999Z", PhoneModelNames.modelLabel("samsung SM-X999Z", "SAMSUNG_Android"))
    }

    @Test fun `unknown model keeps the manufacturer when the first line lacks it`() {
        assertEquals("Motorola moto g84 5G", PhoneModelNames.modelLabel("motorola moto g84 5G", "Android"))
    }

    @Test fun `model that already starts with the manufacturer is not doubled`() {
        assertEquals("Xiaomi 13T", PhoneModelNames.modelLabel("Xiaomi Xiaomi 13T", "Android"))
        // Primeira linha sem o fabricante: ele entra na segunda.
        assertEquals("Google Pixel 8", PhoneModelNames.modelLabel("Google Pixel 8", "Pixel 8"))
    }

    @Test fun `blank or single-word names`() {
        assertNull(PhoneModelNames.modelLabel(null, "SAMSUNG_Android"))
        assertNull(PhoneModelNames.modelLabel("   ", "SAMSUNG_Android"))
        // So o codigo, sem fabricante: ainda e traduzido quando conhecido.
        assertEquals("Galaxy A54 5G", PhoneModelNames.modelLabel("SM-A546E", null))
        assertEquals("SM-X999Z", PhoneModelNames.modelLabel("SM-X999Z", null))
    }
}
