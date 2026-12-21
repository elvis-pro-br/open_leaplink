package com.leaplink.app.transport.usb.carplay.airplay

import org.junit.Assert.*
import org.junit.Test

class AirPlayAudioRouteTest {
    private fun resource(bluetooth: Boolean): Map<*, *> {
        // Exercise the binary plist used on the event channel, not just the map.
        val wire = BplistCodec.decode(BplistCodec.encode(AirPlayAudioRoute.command(bluetooth))) as Map<*, *>
        assertEquals(setOf("type", "params"), wire.keys)
        assertEquals("changeModes", wire["type"])
        val params = wire["params"] as Map<*, *>
        assertEquals(setOf("resources"), params.keys)
        val resources = params["resources"] as List<*>
        assertEquals(1, resources.size)
        return resources.single() as Map<*, *>
    }

    @Test fun wifiReturnsMainAudioWithoutTakingDisplayOrSiriResources() {
        val resource = resource(false)
        assertEquals(setOf("resourceID", "transferType"), resource.keys)
        assertEquals(2, (resource["resourceID"] as Number).toInt())
        assertEquals(2, (resource["transferType"] as Number).toInt())
    }

    @Test fun bluetoothRequestsOnlyMainAudioAtInterruptiblePriority() {
        val resource = resource(true)
        assertEquals(2, (resource["resourceID"] as Number).toInt())
        assertEquals(1, (resource["transferType"] as Number).toInt())
        for (key in listOf("transferPriority", "takeConstraint", "borrowConstraint", "unborrowConstraint")) {
            assertEquals(key, 100, (resource[key] as Number).toInt())
        }
    }

    @Test fun alternatingRequestsDoNotKeepBluetoothConstraintsInWifiCommand() {
        resource(true)
        assertEquals(setOf("resourceID", "transferType"), resource(false).keys)
    }

    private fun modes(audioEntity: Int) = mapOf<String, Any?>(
        "appStates" to listOf(mapOf("entity" to 0L, "appStateID" to 2L)),
        "resources" to listOf(
            mapOf("resourceID" to 2L, "entity" to audioEntity.toLong(), "permanentEntity" to audioEntity.toLong()),
            mapOf("resourceID" to 1L, "entity" to 2L, "permanentEntity" to 2L),
        ),
    )

    @Test fun readsWhoOwnsMainAudioFromModesChanged() {
        // Como no teste103: a central (2) ao conectar, o iPhone (1) depois do play na tela.
        assertEquals(AirPlayAudioRoute.ENTITY_ACCESSORY, AirPlayAudioRoute.mainAudioEntity(modes(2)))
        assertEquals(AirPlayAudioRoute.ENTITY_CONTROLLER, AirPlayAudioRoute.mainAudioEntity(modes(1)))
    }

    @Test fun modesChangedWithoutMainAudioIsUnknown() {
        assertNull(AirPlayAudioRoute.mainAudioEntity(emptyMap()))
        assertNull(AirPlayAudioRoute.mainAudioEntity(mapOf("resources" to listOf(mapOf("resourceID" to 1L, "entity" to 2L)))))
    }
}
