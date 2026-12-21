package com.leaplink.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class KnownUsbPhoneIdentityTest {
    @Test fun serialNumberIsThePreferredIdentity() {
        assertEquals("usb:R5CT12345", KnownUsbPhone.idFor(" R5CT12345 ", "samsung", "SM-S911B"))
    }

    @Test fun fallsBackToManufacturerAndModelWithoutSerial() {
        assertEquals("usb-model:Google Pixel 8", KnownUsbPhone.idFor(null, "Google", "Pixel 8"))
        assertEquals("usb-model:Pixel 8", KnownUsbPhone.idFor("  ", null, "Pixel 8"))
    }

    @Test fun unreadableDescriptorsHaveNoIdentity() {
        assertNull(KnownUsbPhone.idFor(null, null, null))
        assertNull(KnownUsbPhone.idFor("", " ", ""))
    }
}
