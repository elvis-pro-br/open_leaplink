package com.leaplink.app.input

import android.view.KeyEvent
import com.leaplink.app.diagnostics.OalLog
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class KeyCaptureBusTest {
    private val learned = mutableListOf<Int>()

    @Before fun setup() {
        mockkObject(OalLog)
        every { OalLog.i(any(), any()) } returns Unit
        KeyCaptureBus.listener = { learned += it }
    }

    @After fun teardown() {
        KeyCaptureBus.listener = null
        unmockkObject(OalLog)
    }

    private fun key(actionValue: Int, code: Int = 87, repeats: Int = 0): KeyEvent = mockk<KeyEvent> {
        every { keyCode } returns code
        every { action } returns actionValue
        every { repeatCount } returns repeats
    }

    @Test fun `learning outside projection observes without consuming either edge or repeats`() {
        assertFalse(KeyCaptureBus.handle(key(KeyEvent.ACTION_DOWN)))
        assertFalse(KeyCaptureBus.handle(key(KeyEvent.ACTION_DOWN, repeats = 3)))
        assertFalse(KeyCaptureBus.handle(key(KeyEvent.ACTION_UP)))
        assertEquals(listOf(87), learned)
    }

    @Test fun `learning inside projection can suppress forwarding to the phone`() {
        assertTrue(KeyCaptureBus.handle(key(KeyEvent.ACTION_DOWN), consume = true))
        assertTrue(KeyCaptureBus.handle(key(KeyEvent.ACTION_UP), consume = true))
        assertEquals(listOf(87), learned)
    }

    @Test fun `volume remains native even while learning during projection`() {
        for (code in listOf(24, 25, 164)) {
            assertFalse(KeyCaptureBus.handle(key(KeyEvent.ACTION_DOWN, code), consume = true))
            assertFalse(KeyCaptureBus.handle(key(KeyEvent.ACTION_UP, code), consume = true))
        }
        assertTrue(learned.isEmpty())
    }

    @Test fun `clearing learning never consumes a key even with projection enabled`() {
        KeyCaptureBus.listener = null
        assertFalse(KeyCaptureBus.handle(key(KeyEvent.ACTION_DOWN), consume = true))
    }
}
