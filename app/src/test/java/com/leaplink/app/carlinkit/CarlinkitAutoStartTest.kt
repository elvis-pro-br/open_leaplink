package com.leaplink.app.carlinkit

import com.leaplink.app.session.ProjectionArbiter.Owner
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarlinkitAutoStartTest {

    private fun allowed(
        now: Long = 100_000,
        chosen: Boolean = false,
        failedAt: Long = 0,
        nativeSeenAt: Long = 0,
        holder: Owner? = null,
    ) = CarlinkitAutoStart.allowed(now, chosen, failedAt, nativeSeenAt, holder)

    @Test fun `an idle bus lets the dongle start`() {
        assertTrue(allowed())
    }

    @Test fun `the phone vanishing during the aoa switch does not wake the dongle`() {
        // Celular visto no cabo 1 s atrás: está trocando para modo acessório.
        assertFalse(allowed(nativeSeenAt = 99_000))
        assertTrue(allowed(nativeSeenAt = 100_000 - CarlinkitAutoStart.NATIVE_GRACE_MS))
    }

    @Test fun `another protocol projecting keeps the dongle screen away`() {
        assertFalse(allowed(holder = Owner.ANDROID_AUTO))
        assertFalse(allowed(holder = Owner.CARPLAY))
        assertTrue(allowed(holder = Owner.CARLINKIT))
    }

    @Test fun `a user choice overrides the native priority but not the failure backoff`() {
        assertTrue(allowed(chosen = true, nativeSeenAt = 99_000, holder = Owner.ANDROID_AUTO))
        assertFalse(allowed(chosen = true, failedAt = 98_000))
    }
}
