package com.leaplink.app.transport.usb.carplay

import android.content.Context
import android.content.SharedPreferences
import android.hardware.usb.UsbManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

class CarPlayAudioReconnectTest {
    private class Fixture : AutoCloseable {
        val context = mockk<Context>()
        val preferences = mockk<SharedPreferences>()
        var bluetoothAudio = true
        val owner = mockk<CarPlaySessionCoordinator>(relaxed = true)
        val wireless = mockk<CarPlayWirelessStack>(relaxed = true)
        val controller: CarPlayController
        init {
            every { context.applicationContext } returns context
            every { context.getSystemService(Context.USB_SERVICE) } returns mockk<UsbManager>()
            every { context.getSharedPreferences("carplay_wireless", Context.MODE_PRIVATE) } returns preferences
            every { preferences.getBoolean("bt_audio3", true) } answers { bluetoothAudio }
            every { owner.isRunning } returns true
            every { wireless.bluetoothAudio } returns false
            every { wireless.selectedPhoneAddress } returns "12:34:56:78:9A:BC"
            controller = CarPlayController(context, { null }, { null }, { false }, { Triple(2560, 1440, 160) }, {})
            set("coordinator", owner)
            set("wirelessStack", wireless)
        }
        fun set(name: String, value: Any?) {
            CarPlayController::class.java.getDeclaredField(name).apply { isAccessible = true }.set(controller, value)
        }
        fun field(name: String): Any? = CarPlayController::class.java.getDeclaredField(name).apply {
            isAccessible = true
        }.get(controller)
        override fun close() {
            controller.stop()
            for (name in listOf("restartExecutor", "commandExecutor")) {
                (field(name) as ExecutorService).shutdownNow()
            }
        }
    }

    @Test fun unchangedPreferenceDoesNotRestartCurrentSession() {
        Fixture().use { f ->
            f.bluetoothAudio = false
            assertFalse(f.controller.applyWirelessAudioPreference())
            verify(exactly = 0) { f.owner.stop() }
        }
    }

    @Test fun audioToggleCannotRestartWiredSession() {
        Fixture().use { f ->
            f.set("wirelessStack", null)
            assertFalse(f.controller.applyWirelessAudioPreference())
            verify(exactly = 0) { f.owner.stop() }
        }
    }

    @Test fun teardownTimeoutDoesNotStartReplacementAndLeavesActionableStatus() {
        Fixture().use { f ->
            every { f.owner.awaitStopped(8_000) } returns false
            assertTrue(f.controller.applyWirelessAudioPreference())
            val worker = f.field("restartExecutor") as ExecutorService
            worker.submit {}.get(3, TimeUnit.SECONDS)
            assertNull(f.field("pendingWirelessRestart"))
            assertTrue(f.controller.wirelessAudioStatus.value.contains("ainda não encerrou"))
            verify(exactly = 1) { f.owner.stop() }
        }
    }

    @Test fun stopCancelsRapidToggleRequestsEvenWhileOldOwnerIsClosing() {
        Fixture().use { f ->
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            every { f.owner.awaitStopped(8_000) } answers {
                entered.countDown()
                release.await(3, TimeUnit.SECONDS)
                true
            }
            assertTrue(f.controller.applyWirelessAudioPreference())
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            f.bluetoothAudio = false
            assertTrue(f.controller.applyWirelessAudioPreference())
            f.bluetoothAudio = true
            assertTrue(f.controller.applyWirelessAudioPreference())
            f.controller.stop()
            release.countDown()
            (f.field("restartExecutor") as ExecutorService).submit {}.get(4, TimeUnit.SECONDS)
            assertNull(f.field("pendingWirelessRestart"))
            assertSame(f.owner, f.field("coordinator"))
            // The first worker and explicit Stop act on the old owner; stale queued toggles do not.
            verify(exactly = 2) { f.owner.stop() }
        }
    }
}
