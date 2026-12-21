package com.leaplink.app.transport.usb.carplay

/** Observations, never a promise that the car speakers actually played sound. */
enum class WirelessAudioRouteEvent {
    MEDIA_SESSION_STARTED,
    SETUP_OPENED,
    FIRST_PACKET,
    WAITING_FOR_AUDIO,
}
