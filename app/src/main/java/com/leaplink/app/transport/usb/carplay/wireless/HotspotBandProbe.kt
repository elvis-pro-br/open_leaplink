package com.leaplink.app.transport.usb.carplay.wireless

import android.content.Context
import android.content.pm.PackageManager
import java.security.MessageDigest

/**
 * Só leitura: o que decide a faixa do hotspot local no Android 11.
 *
 * No Android 11 (`WifiServiceImpl.startForFirstRequestLocked`) o hotspot local sobe
 * em 2,4 GHz, e só em 5 GHz num aparelho automotivo cujo firmware ligue
 * `config_wifi_local_only_hotspot_5ghz`. Escolher faixa ou canal exige ser o app de
 * configurações (`NETWORK_SETTINGS`, chave de plataforma). No teste38 (carro, 17/10) o
 * C10 deu 2,4 GHz com e sem o Wi-Fi da central. Esta sonda diz se o firmware liga a
 * opção e se a plataforma é assinada com a chave pública de teste do AOSP; nesse caso
 * um APK assinado com ela poderia pedir 5 GHz.
 */
internal object HotspotBandProbe {
    /** SHA-256 do platform.x509.pem público do AOSP (build/target/product/security). */
    const val AOSP_PLATFORM_CERT_SHA256 = "c8a2e9bccf597c2fb6dc66bee293fc13f2fc47ec77bc6b2b0d52c11f51192ab8"
    private val WIFI_RESOURCE_PACKAGES = listOf("com.android.wifi.resources", "com.google.android.wifi.resources")

    fun describe(context: Context): String {
        val pm = context.packageManager
        val platform = runCatching { certificateSha256(pm, "android") }.getOrNull()
        val overlay = WIFI_RESOURCE_PACKAGES.firstNotNullOfOrNull { pkg ->
            runCatching {
                val res = pm.getResourcesForApplication(pkg)
                val id = res.getIdentifier("config_wifi_local_only_hotspot_5ghz", "bool", pkg)
                if (id == 0) null else "$pkg=${res.getBoolean(id)}"
            }.getOrNull()
        } ?: "unreadable"
        val automotive = pm.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE)
        return "LocalOnlyHotspot band probe automotive=$automotive lohs5ghz=$overlay " +
            "platformCert=${platform?.take(16) ?: "unreadable"} aospTestPlatform=${platform == AOSP_PLATFORM_CERT_SHA256}"
    }

    @Suppress("DEPRECATION")
    private fun certificateSha256(pm: PackageManager, pkg: String): String? {
        val signature = pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES).signatures?.firstOrNull() ?: return null
        return MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
