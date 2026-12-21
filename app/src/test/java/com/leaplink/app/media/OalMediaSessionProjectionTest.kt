package com.leaplink.app.media

import android.content.Context
import android.support.v4.media.session.MediaSessionCompat
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OalMediaSessionProjectionTest {
    private lateinit var manager: OalMediaSessionManager
    private lateinit var session: MediaSessionCompat
    private lateinit var token: MediaSessionCompat.Token
    private var projecting = false
    private var nativeActive = false

    @Before fun setup() {
        val constructor = OalMediaSessionManager::class.java.getDeclaredConstructor(Context::class.java)
        constructor.isAccessible = true
        manager = constructor.newInstance(mockk<Context>(relaxed = true))
        session = mockk(relaxed = true)
        token = mockk()
        every { session.sessionToken } returns token
        every { session.setActive(any()) } answers { nativeActive = firstArg(); Unit }
        OalMediaSessionManager::class.java.getDeclaredField("mediaSession").apply {
            isAccessible = true
            set(manager, session)
        }
        projecting = false
        nativeActive = false
        manager.projectionInputActive = { projecting }
    }

    @Test fun `native media priority is acquired for projection and released on disconnect`() {
        projecting = true
        manager.setProjectionActive(true)
        assertTrue(nativeActive)
        projecting = false
        manager.setProjectionActive(false)
        assertFalse(nativeActive)
        projecting = true
        manager.setProjectionActive(true)
        assertTrue(nativeActive)
    }

    @Test fun `stale activation after failure cannot reclaim native media priority`() {
        projecting = false
        manager.setProjectionActive(true)
        assertFalse(nativeActive)
    }

    @Test fun `releasing media keys preserves the cluster token across sessions`() {
        projecting = true
        manager.setProjectionActive(true)
        assertSame(token, manager.getSessionToken())
        projecting = false
        manager.setProjectionActive(false)
        assertFalse(nativeActive)
        assertSame(token, manager.getSessionToken())
        projecting = true
        manager.setProjectionActive(true)
        assertSame(token, manager.getSessionToken())
    }
}
