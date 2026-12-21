package com.leaplink.app.transport.usb.carplay

import org.junit.Assert.*
import org.junit.Test

class IphoneDeviceInfoTest {

    private val elvis = IphoneDeviceInfo(
        deviceName = "iPhone de Elvis",
        productType = "iPhone17,1",
        productVersion = "18.4",
    )

    @Test fun screenGetsTheNameAndTheTranslatedModel() {
        assertEquals("iPhone de Elvis • iPhone 16 Pro • iOS 18.4", elvis.uiLabel())
    }

    /** A regra que não pode ser quebrada por conveniência: nome não vai ao log. */
    @Test fun telemetryGetsModelAndIosButNeverTheName() {
        val line = elvis.logLine()
        assertEquals("iphone model=iPhone17,1 ios=18.4 name_chars=15", line)
        assertFalse(line.contains("Elvis"))
        assertFalse(line.contains("iPhone de"))
    }

    /** O log carrega o identificador cru para a tabela não poder corromper o dado. */
    @Test fun unknownModelShowsRawOnScreenAndRawInTheLog() {
        val future = elvis.copy(productType = "iPhone18,4")
        assertEquals("iPhone de Elvis • iPhone18,4 • iOS 18.4", future.uiLabel())
        assertTrue(future.logLine().contains("model=iPhone18,4"))
    }

    @Test fun missingPiecesDegradeInsteadOfBreaking() {
        val nameOnly = IphoneDeviceInfo(deviceName = "iPhone de Elvis")
        assertEquals("iPhone de Elvis", nameOnly.uiLabel())
        assertEquals("iphone model=? ios=? name_chars=15", nameOnly.logLine())

        val modelOnly = IphoneDeviceInfo(productType = "iPhone14,5")
        assertEquals("iPhone 13", modelOnly.uiLabel())
        assertEquals("iphone model=iPhone14,5 ios=? name_chars=0", modelOnly.logLine())
    }

    @Test fun totalFailureSaysSoWithTheClassOnly() {
        val failed = IphoneDeviceInfo(failureClass = "CarPlayUsbException")
        assertTrue(failed.isEmpty)
        assertEquals("iPhone", failed.uiLabel())
        assertEquals("iphone identification_failed failureClass=CarPlayUsbException", failed.logLine())
    }

    @Test fun partialFailureKeepsWhatItRead() {
        val partial = elvis.copy(productVersion = null, failureClass = "RemoteError")
        val line = partial.logLine()
        assertTrue(line.contains("model=iPhone17,1"))
        assertTrue(line.contains("ios=?"))
        assertTrue(line.contains("partial failureClass=RemoteError"))
    }

    /** Um valor estranho do telefone não pode quebrar o parser do receptor de log. */
    @Test fun oneTokenPerValueNoMatterWhatThePhoneAnswers() {
        val hostile = IphoneDeviceInfo(
            deviceName = "x",
            productType = "iPhone 17 Pro\nMax status=OK",
            productVersion = "18.4 ".repeat(20),
        )
        val fields = hostile.logLine().removePrefix("iphone ").split(" ")
        assertEquals(3, fields.size)
        assertTrue(fields.all { it.count { char -> char == '=' } == 1 })
        assertEquals("model=iPhone_17_Pro_Max_status_OK", fields[0])
        assertTrue(fields[1].length <= "ios=".length + 32)
    }

    @Test fun theTableOnlyClaimsWhatItKnows() {
        // iPhone18,x (família do iPhone 17) fica fora até a telemetria confirmar.
        assertTrue(IphoneDeviceInfo.MARKETING_NAMES.keys.none { it.startsWith("iPhone18,") })
        assertTrue(IphoneDeviceInfo.MARKETING_NAMES.values.all { it.startsWith("iPhone ") })
        assertEquals(
            IphoneDeviceInfo.MARKETING_NAMES.size,
            IphoneDeviceInfo.MARKETING_NAMES.keys.distinct().size,
        )
    }
}
