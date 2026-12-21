package com.leaplink.app.transport.usb

import org.junit.Assert.assertEquals
import org.junit.Test

class UsbDeviceNamingTest {

    @Test fun `a product that repeats the manufacturer is not doubled`() {
        // Visto em campo no C10: manufacturer="SAMSUNG", product="SAMSUNG_Android"
        // aparecia como "SAMSUNG SAMSUNG_Android" na lista.
        assertEquals(
            "SAMSUNG_Android",
            UsbDeviceNaming.friendlyName("SAMSUNG", "SAMSUNG_Android", 0x04E8, 0x6860),
        )
    }

    @Test fun `case does not matter for the repetition`() {
        assertEquals("samsung_Android", UsbDeviceNaming.friendlyName("SAMSUNG", "samsung_Android", 1, 2))
    }

    @Test fun `a distinct product keeps the manufacturer`() {
        assertEquals("Google Pixel 8", UsbDeviceNaming.friendlyName("Google", "Pixel 8", 0x18D1, 0x4EE1))
    }

    @Test fun `a shared prefix inside a word is not a repetition`() {
        // "Pixel" não deve engolir o fabricante de um "Pixelbook".
        assertEquals("Google Pixelbook", UsbDeviceNaming.friendlyName("Google", "Pixelbook", 1, 2))
    }

    @Test fun `either descriptor alone is enough`() {
        assertEquals("Pixel 8", UsbDeviceNaming.friendlyName(null, "Pixel 8", 1, 2))
        assertEquals("Google", UsbDeviceNaming.friendlyName("Google", "   ", 1, 2))
    }

    @Test fun `unreadable descriptors fall back to the identifiers`() {
        assertEquals(
            "Dispositivo USB 04E8:6860",
            UsbDeviceNaming.friendlyName(null, null, 0x04E8, 0x6860),
        )
    }
}
