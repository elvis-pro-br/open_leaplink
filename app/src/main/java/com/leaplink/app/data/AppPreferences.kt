package com.leaplink.app.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.leaplink.app.transport.aasdk.GalProtocolPolicy
import com.leaplink.app.video.SeedIdrPolicy
import com.leaplink.app.video.SeedIdrThresholds
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(
    name = "settings",
    produceMigrations = { listOf(C10PreferencesMigration) },
)

/**
 * App preferences backed by DataStore.
 */
class AppPreferences private constructor(private val dataStore: DataStore<Preferences>) {

    // Live P2P credentials belong to one attempt, never to persistent settings.
    // A killed process must return to USB, without resurrecting a dead group.
    private val wirelessNetwork = MutableStateFlow<WirelessNetworkSnapshot?>(null)

    /**
     * Volta as configurações ao padrão ("Limpar configurações", aba Geral). Fica o que não é
     * escolha: aparelhos salvos, a rede do hotspot que os celulares já lembram, o envio de
     * telemetria (destino, credencial e rótulo), consentimento e o aprendido do EV, as listas
     * de USB que respondem e a versão da migração do C10 (senão ela rodaria de novo).
     */
    suspend fun resetSettings() {
        dataStore.edit { prefs ->
            prefs.asMap().keys.filter { it.name !in RESET_RETAINED }.forEach { prefs.remove(it) }
        }
    }

    companion object {
        @Volatile
        private var instance: AppPreferences? = null

        private val RESET_RETAINED = setOf(
            "hotspot_ssid", "hotspot_password", "wpp_bssid", "wpp_ap_interface", "wpp_channel_mhz",
            "known_phone_ips", "default_phone_name", "default_phone_id", "known_phones_json",
            "known_usb_phones_json", "known_usb_phones_backup_json", "usb_aoa_responders",
            "usb_aoa_non_responders", "log_upload_url", "log_upload_token", "log_upload_device_label",
            "ev_contribution_consent_v1", "ev_contribution_binding_v2", "ev_learned_rates_json",
            "ev_profiles_last_update_ms", "ev_profiles_update_url", "c10_simple_profile_version",
        )

        fun getInstance(context: Context): AppPreferences {
            return instance ?: synchronized(this) {
                instance ?: AppPreferences(context.applicationContext.dataStore).also {
                    instance = it
                }
            }
        }

        val VIDEO_AUTO_NEGOTIATE = booleanPreferencesKey("video_auto_negotiate")
        val VIDEO_CODEC = stringPreferencesKey("video_codec")
        val VIDEO_SEED_THRESHOLD_H264 = intPreferencesKey("video_seed_threshold_h264")
        val VIDEO_SEED_THRESHOLD_H265 = intPreferencesKey("video_seed_threshold_h265")
        val VIDEO_SEED_THRESHOLD_VP9 = intPreferencesKey("video_seed_threshold_vp9")
        val VIDEO_FPS = intPreferencesKey("video_fps")
        // v2 deliberately starts every existing install on verified GAL 6.0.
        // Choices made after this migration persist normally under the new key.
        val GAL_VERSION = stringPreferencesKey("gal_version_v2")
        /** Retained only to remove the former Boolean toggle on the next write. */
        val EXPERIMENTAL_GAL6 = booleanPreferencesKey("experimental_gal6")
        val DISPLAY_MODE = stringPreferencesKey("display_mode")
        val MIC_SOURCE = stringPreferencesKey("mic_source")
        // Manual override for the head unit's Bluetooth MAC, advertised in
        // the AA ServiceDiscoveryResponse's bluetooth_service.car_address.
        // Some AAOS builds return empty / 02:00:00:00:00:00 / "None" from
        // both Settings.Secure["bluetooth_address"] and BluetoothAdapter
        // .getAddress(), and a few phones won't enter wireless AA pairing
        // without a valid car MAC. Users can read the real MAC from
        // AAOS Settings → About → Bluetooth address and paste it here.
        // Does NOT affect call audio routing — calls always follow the
        // phone's BT pairing settings, regardless of what's in the SDR.
        val BT_MAC_OVERRIDE = stringPreferencesKey("bt_mac_override")
        val SYNC_AA_THEME = booleanPreferencesKey("sync_aa_theme")
        val HIDE_AA_CLOCK = booleanPreferencesKey("hide_aa_clock")
        val HIDE_PHONE_SIGNAL = booleanPreferencesKey("hide_phone_signal")
        val HIDE_BATTERY_LEVEL = booleanPreferencesKey("hide_battery_level")
        val SEND_IMU_SENSORS = booleanPreferencesKey("send_imu_sensors")
        val DISTANCE_UNITS = stringPreferencesKey("distance_units") // "auto", "metric", or "imperial"
        val VIDEO_SCALING_MODE = stringPreferencesKey("video_scaling_mode")
        val HOTSPOT_SSID = stringPreferencesKey("hotspot_ssid")
        val HOTSPOT_PASSWORD = stringPreferencesKey("hotspot_password")

        /**
         * BSSID of the access point the phone should join for WPP.
         *
         * Auto-config receives the scanned AP BSSID from the companion over
         * the WPP config side channel. Manual entry remains available.
         * Gearhead hard-rejects empty, zero and broadcast MACs
         * (WIFI_INVALID_BSSID) before it will attempt projection.
         */
        val WPP_BSSID = stringPreferencesKey("wpp_bssid")

        /**
         * Network interface whose address is advertised to the phone.
         *
         * Defaults to [DEFAULT_WPP_AP_INTERFACE], the bridged SoftAP on AAOS.
         * Configurable because the name is OEM-specific, and picking the wrong
         * interface is silent: the phone joins the AP fine and then cannot reach
         * the head unit.
         */
        val WPP_AP_INTERFACE = stringPreferencesKey("wpp_ap_interface")

        /**
         * Exact frequency (MHz) of the car's hotspot, e.g. 5805. 0 = auto.
         *
         * The phone rejects the connection outright when our advertised channel
         * list does not overlap its own scan, so a precise value here is the
         * difference between working and NO_COMPATIBLE_WIFI_CHANNEL_FOUND.
         */
        val WPP_CHANNEL_MHZ = intPreferencesKey("wpp_channel_mhz")
        val DIRECT_TRANSPORT = stringPreferencesKey("direct_transport")
        val MANUAL_IP_ENABLED = booleanPreferencesKey("manual_ip_enabled")
        val MANUAL_IP_ADDRESS = stringPreferencesKey("manual_ip_address")
        val AA_RESOLUTION = stringPreferencesKey("aa_resolution")
        val AA_DPI = intPreferencesKey("aa_dpi")
        val UI_DENSITY_DPI = intPreferencesKey("ui_density_dpi")
        // Cor principal do tema (ver ThemeAccent): matiz OKLCH e escala de
        // croma. Ausente é o verde original.
        val THEME_ACCENT_HUE = androidx.datastore.preferences.core.floatPreferencesKey("theme_accent_hue")
        val THEME_ACCENT_CHROMA = androidx.datastore.preferences.core.floatPreferencesKey("theme_accent_chroma")
        // When true (default), ignore AA_DPI and compute density at
        // session start from the live render rect so AA UI ends up at the
        // same physical size as native AAOS apps on the same panel.
        // Formula mirrors GM's getScaledDensity:
        //   fWidth = renderRectWidthPx / (codecW - widthMargin)
        //   density = round(panelDpi / fWidth)
        // The render rect is full panel in fullscreen_immersive mode and
        // the inset-shrunk rect in system_ui_visible mode — so this
        // automatically tracks the user's display-mode choice.
        val AA_AUTO_DPI = booleanPreferencesKey("aa_auto_dpi")
        val AA_WIDTH_MARGIN = intPreferencesKey("aa_width_margin")
        val AA_HEIGHT_MARGIN = intPreferencesKey("aa_height_margin")
        val AA_AUTO_MARGINS = booleanPreferencesKey("aa_auto_margins")
        val AA_PIXEL_ASPECT = intPreferencesKey("aa_pixel_aspect")
        val AA_TARGET_LAYOUT_WIDTH_DP = intPreferencesKey("aa_target_layout_width_dp")
        val AA_VIEWING_DISTANCE_MM = intPreferencesKey("aa_viewing_distance_mm")
        val AA_DECODER_ADDITIONAL_DEPTH = intPreferencesKey("aa_decoder_additional_depth")

        // App-side settings
        val DRIVE_SIDE = stringPreferencesKey("drive_side")
        // Force the phone to always see the car as parked. Off by default, in
        // which case the real VHAL gear/driving state is forwarded as-is.
        // Intended for bench/diagnostic use and for head units whose VHAL never
        // reports a usable gear. See issue #61.
        val ALWAYS_IN_PARK = booleanPreferencesKey("always_in_park")
        val CLUSTER_NAVIGATION = booleanPreferencesKey("cluster_navigation")
        val OVERLAY_STATS_BUTTON = booleanPreferencesKey("overlay_stats_button")
        val OVERLAY_PHONE_SWITCH_BUTTON = booleanPreferencesKey("overlay_phone_switch_button")
        val OVERLAY_RECONNECT_BUTTON = booleanPreferencesKey("overlay_reconnect_button")
        val FILE_LOGGING_ENABLED = booleanPreferencesKey("file_logging_enabled")
        val FILE_LOGGING_AUTOSTART_USB = booleanPreferencesKey("file_logging_autostart_usb")
        val LOGCAT_CAPTURE_ENABLED = booleanPreferencesKey("logcat_capture_enabled")
        // Maintainer "always log" mode (car app). When enabled, file logging
        // starts automatically whenever the projection screen comes up, so a
        // drive is captured without the user remembering to toggle it on. The
        // car app's logging is already connection-independent (it survives
        // disconnects/reconnects; it's only torn down in onCleared at app exit),
        // so this just removes the manual step. Persisted, default off.
        val LOG_PERSIST_ENABLED = booleanPreferencesKey("log_persist_enabled")

        // Maintainer-only diagnostic log upload. OFF by default. When enabled,
        // the user supplies their own endpoint URL + bearer token + a device
        // label; the floating Upload button on the projection screen zips the
        // recent log files and POSTs them. Never imposed on other users — the
        // button and the feature are entirely gated behind LOG_UPLOAD_ENABLED.
        val LOG_UPLOAD_ENABLED = booleanPreferencesKey("log_upload_enabled")
        // Separate, explicit consent for compact EV-only automatic contributions.
        // Existing upload credentials and LOG_UPLOAD_ENABLED never migrate into consent.
        val EV_CONTRIBUTION_CONSENT = booleanPreferencesKey("ev_contribution_consent_v1")
        val EV_CONTRIBUTION_BINDING = stringPreferencesKey("ev_contribution_binding_v2")

        // Floating "simulate ignition cycle" button. OFF by default, maintainer
        // tool. Reproduces the shutdown -> Bluetooth loss -> republish ->
        // reconnect path in the driveway, so that sequence can be exercised in
        // seconds instead of needing a real ignition cycle per attempt.
        val SIMULATE_IGNITION_BUTTON = booleanPreferencesKey("simulate_ignition_button")

        // Addresses the companion has answered on, most recent first.
        //
        // An optimisation, never a requirement. On the development phone the
        // address was identical across 29 sessions and four days, including 20h+
        // parks — but only because that phone is set to use its real MAC for
        // this network. Android randomises the MAC per network BY DEFAULT, and a
        // new MAC means a new DHCP lease, so for most users these addresses will
        // often be stale.
        //
        // So: try them first because a hit costs one fast probe against a ~5s
        // subnet scan, but never depend on them. The scan and the background
        // retry remain the paths that have to work.
        val KNOWN_PHONE_IPS = stringPreferencesKey("known_phone_ips")
        val LOG_UPLOAD_URL = stringPreferencesKey("log_upload_url")
        val LOG_UPLOAD_TOKEN = stringPreferencesKey("log_upload_token")
        val LOG_UPLOAD_DEVICE_LABEL = stringPreferencesKey("log_upload_device_label")

        // AA safe area (stable) insets — maps render, UI stays inside
        val SAFE_AREA_TOP = intPreferencesKey("safe_area_top")
        val SAFE_AREA_BOTTOM = intPreferencesKey("safe_area_bottom")
        val SAFE_AREA_LEFT = intPreferencesKey("safe_area_left")
        val SAFE_AREA_RIGHT = intPreferencesKey("safe_area_right")

        // Custom viewport
        val CUSTOM_VIEWPORT_WIDTH = intPreferencesKey("custom_viewport_width")
        val CUSTOM_VIEWPORT_HEIGHT = intPreferencesKey("custom_viewport_height")
        val VIEWPORT_ASPECT_RATIO_LOCKED = booleanPreferencesKey("viewport_aspect_ratio_locked")

        // Key remapping — JSON string: {"androidKeycode": aaKeycode, ...}
        // e.g. {"131":88,"137":87} means F6→MEDIA_PREVIOUS, F7→MEDIA_NEXT
        val KEY_REMAP = stringPreferencesKey("key_remap")
        val LEAPOS_WHEEL_BINDER = booleanPreferencesKey("leapos_wheel_binder")

        // Per-purpose volume offsets (-100 to +100, applied as gain multiplier)
        // 0 = default, +50 = 1.5x, -50 = 0.5x
        val VOLUME_OFFSET_MEDIA = intPreferencesKey("volume_offset_media")
        val VOLUME_OFFSET_NAVIGATION = intPreferencesKey("volume_offset_navigation")
        val VOLUME_OFFSET_ASSISTANT = intPreferencesKey("volume_offset_assistant")

        // Multi-phone: default phone to auto-connect to
        val DEFAULT_PHONE_NAME = stringPreferencesKey("default_phone_name")

        // Multi-phone (Car Hotspot mode):
        // - CONNECTION_MODE: "phone_hotspot" (default, current single-phone flow)
        //                    or "car_hotspot" (multi-phone over car AP).
        // - DEFAULT_PHONE_ID: stable phone_id (UUID published by companion in
        //   mDNS TXT) the car prefers when multiple phones are reachable.
        // - KNOWN_PHONES_JSON: JSON array of `{phone_id, friendly_name,
        //   last_seen_ms}` — the persistent list shown in the chooser even
        //   when the phone isn't currently advertising.
        // - ALWAYS_ASK_PHONE: when true, the car never auto-connects to the
        //   default phone; the chooser is shown on every connect. (Behavior 2.)
        // - CAR_HOTSPOT_AUTO_INTERFACE: when true (default), the discovery
        //   sweep prefers known AP-bridge interfaces (e.g. ap_br_swlan0 on
        //   GM AAOS) and falls back to other real interfaces. When false,
        //   only [CAR_HOTSPOT_INTERFACE_NAME] is scanned.
        // - CAR_HOTSPOT_INTERFACE_NAME: the explicit interface name to use
        //   when auto-detection is disabled. Empty = first real iface.
        val CONNECTION_MODE = stringPreferencesKey("connection_mode")
        val DEFAULT_PHONE_ID = stringPreferencesKey("default_phone_id")
        val KNOWN_PHONES_JSON = stringPreferencesKey("known_phones_json")
        /** Celulares que já conectaram pelo cabo (LeapLink v1). Ver [KnownUsbPhonesStore]. */
        val KNOWN_USB_PHONES_JSON = stringPreferencesKey("known_usb_phones_json")
        /** Cópia da lista anterior à limpeza única da 0.3.1.1. Ver [C10PreferencesMigration]. */
        val KNOWN_USB_PHONES_BACKUP_JSON = stringPreferencesKey("known_usb_phones_backup_json")
        /** Quem já respondeu / já recusou o GET_PROTOCOL do AOA. Ver UsbAoaProbeMemory. */
        val USB_AOA_RESPONDERS = stringPreferencesKey("usb_aoa_responders")
        val USB_AOA_NON_RESPONDERS = stringPreferencesKey("usb_aoa_non_responders")
        /**
         * Conectar e projetar sozinho assim que um celular conhecido aparece
         * no cabo. Ligado por padrão: é o comportamento de uma central de
         * fábrica, e foi o primeiro pedido do teste de campo.
         *
         * Desligado, o app continua detectando e memorizando o celular que
         * aceitar a conexão, mas só transmite quando o usuário toca.
         */
        val USB_AUTO_CONNECT = booleanPreferencesKey("usb_auto_connect")
        val ALWAYS_ASK_PHONE = booleanPreferencesKey("always_ask_phone")
        val CAR_HOTSPOT_AUTO_INTERFACE = booleanPreferencesKey("car_hotspot_auto_interface")
        val CAR_HOTSPOT_INTERFACE_NAME = stringPreferencesKey("car_hotspot_interface_name")

        // EV energy model tuning — see docs/ev-energy-model-tuning-plan.md.
        // EV_TUNING_ENABLED is the master toggle; when false, all overrides
        // are ignored and we send today's hardcoded VEM values.
        // EV_DRIVING_MODE: "derived" | "manual" | "multiplier"
        val EV_TUNING_ENABLED = booleanPreferencesKey("ev_tuning_enabled")
        val EV_DRIVING_MODE = stringPreferencesKey("ev_driving_mode")
        val EV_DRIVING_WH_PER_KM = intPreferencesKey("ev_driving_wh_per_km")
        val EV_DRIVING_MULTIPLIER_PCT = intPreferencesKey("ev_driving_multiplier_pct")
        val EV_AUX_WH_PER_KM_X10 = intPreferencesKey("ev_aux_wh_per_km_x10")
        val EV_AERO_COEF_X100 = intPreferencesKey("ev_aero_coef_x100")
        val EV_RESERVE_PCT = intPreferencesKey("ev_reserve_pct")
        val EV_MAX_CHARGE_KW = intPreferencesKey("ev_max_charge_kw")
        val EV_MAX_DISCHARGE_KW = intPreferencesKey("ev_max_discharge_kw")

        // Phase 2 — EPA / community-curated prefill profiles.
        // EV_USE_EPA_BASELINE: when true, baseline driving rate falls back to
        //   the bundled per-vehicle Wh/km when the auto-derived value isn't
        //   available or when the master tuning toggle is off.
        // EV_PROFILES_LAST_UPDATE_MS / EV_PROFILES_OVERLAY_PATH: track the
        //   user-fetched profile DB (Phase 2b). Empty path = use bundled JSON.
        // EV_PROFILES_UPDATE_URL: source of truth for refreshes; defaults to
        //   the OAL repo's bundled file. User-editable for forks.
        val EV_USE_EPA_BASELINE = booleanPreferencesKey("ev_use_epa_baseline")
        val EV_PROFILES_LAST_UPDATE_MS = androidx.datastore.preferences.core.longPreferencesKey("ev_profiles_last_update_ms")
        val EV_PROFILES_UPDATE_URL = stringPreferencesKey("ev_profiles_update_url")

        // Phase 3' — learned driving rate (per-vehicle JSON map). Stored as
        // a single JSON blob keyed by "Make|Model|Year". See
        // [EvLearnedRateEstimator].
        val EV_LEARNED_RATES_JSON = stringPreferencesKey("ev_learned_rates_json")

        const val DEFAULT_VIDEO_AUTO_NEGOTIATE = true
        const val DEFAULT_VIDEO_CODEC = "h264"
        const val DEFAULT_VIDEO_SEED_THRESHOLD_H264 = SeedIdrThresholds.DEFAULT_H264_BYTES
        const val DEFAULT_VIDEO_SEED_THRESHOLD_H265 = SeedIdrThresholds.DEFAULT_H265_BYTES
        const val DEFAULT_VIDEO_SEED_THRESHOLD_VP9 = SeedIdrThresholds.DEFAULT_VP9_BYTES
        const val DEFAULT_VIDEO_FPS = 60
        const val DEFAULT_GAL_VERSION = "6.0"
        /**
         * Nasce com as barras da central a mostra ("Tela cheia" desligado).
         *
         * Era `fullscreen_immersive`, herdado do Blazer. Na LeapOS comecar
         * escondendo e depois mostrar passava pela transicao em que a barra
         * nao volta; o carlink do lvalen91 escolhe SYSTEM_UI_VISIBLE fora da
         * GM pelo mesmo motivo. Ver [com.leaplink.app.video.ProjectionFrame].
         */
        const val DEFAULT_DISPLAY_MODE = com.leaplink.app.video.ProjectionFrame.MODE_SYSTEM_UI_VISIBLE
        const val DEFAULT_MIC_SOURCE = "car"
        const val DEFAULT_BT_MAC_OVERRIDE = ""
        const val DEFAULT_SYNC_AA_THEME = true
        const val DEFAULT_HIDE_AA_CLOCK = false
        const val DEFAULT_HIDE_PHONE_SIGNAL = false
        const val DEFAULT_HIDE_BATTERY_LEVEL = false
        const val DEFAULT_SEND_IMU_SENSORS = true
        const val DEFAULT_DISTANCE_UNITS = "auto" // "auto" = locale-based, "metric", "imperial"
        const val DEFAULT_VIDEO_SCALING_MODE = "crop" // "letterbox" or "crop"
        const val DEFAULT_HOTSPOT_SSID = ""
        const val DEFAULT_HOTSPOT_PASSWORD = ""
        const val DIRECT_TRANSPORT_HOTSPOT = "hotspot"
        const val DIRECT_TRANSPORT_USB = "usb"

        /**
         * Google WiFi Projection Protocol — the phone connects TO the head unit
         * after a Bluetooth handshake, rather than the head unit dialling out.
         *
         * This is the transport real OEM head units use, and the only one that
         * still works on Android Auto 17.4, which disabled the broadcast/intent
         * route every third-party app relied on. Requires the AA Wireless BT
         * advertiser to be running so the phone learns our {ip, port}.
         */
        const val DIRECT_TRANSPORT_WPP = "wpp"

        /**
         * Bridged SoftAP interface on AAOS head units — the one the phone
         * associates to. Confirmed constant on a 2024 Blazer EV across restarts,
         * even though the subnet it serves is reassigned on every boot.
         */
        const val DEFAULT_WPP_AP_INTERFACE = "ap_br_swlan0"
        // USB standby. A selected live Wi-Fi Direct group temporarily installs WPP.
        const val DEFAULT_DIRECT_TRANSPORT: String = "usb"
        const val DEFAULT_MANUAL_IP_ENABLED = false
        const val DEFAULT_MANUAL_IP_ADDRESS = ""
        const val DEFAULT_AA_RESOLUTION = "1080p" // "480p", "720p", "1080p", "1440p", "4k"
        // Perfil C10: o tamanho da interface é uma escolha explícita no slider,
        // não uma medição. O auto-DPI herdado do GM lê o `panelDensityDpi` da
        // central e na LeapOS isso dá ~130 ppp — ilegível. Ele continua sendo o
        // padrão na interface técnica antiga, onde existe o controle para desligá-lo.
        // 180 (21/10/2026): 240 deixava tudo grande demais em 1280×720, a resolução
        // do sem fio pelo hotspot; o recomendado por resolução está em
        // [com.leaplink.app.video.AndroidAutoResolution.recommendedDpi].
        const val DEFAULT_AA_DPI = 180

        /**
         * Densidade das telas do proprio LeapLink, em ppp.
         *
         * Nao confundir com [DEFAULT_AA_DPI], que descreve a tela ao celular e
         * so afeta a projecao. Esta vale para as nossas telas: a LeapOS reporta
         * densidade baixa para um painel de 2560, e com isso todo tamanho
         * padrao do Material fica pequeno no vidro — relatado em campo em
         * 07/10/2026, ja com a projecao em tamanho bom. 240 e o mesmo valor que
         * o testador validou na projecao.
         */
        const val DEFAULT_UI_DENSITY_DPI = com.leaplink.app.ui.theme.AppUiScale.DEFAULT_DPI
        val DEFAULT_AA_AUTO_DPI: Boolean = com.leaplink.app.FeatureFlags.LEGACY_SETTINGS
        const val DEFAULT_AA_WIDTH_MARGIN = 0
        const val DEFAULT_AA_HEIGHT_MARGIN = 0
        // When true, ignore the WIDTH/HEIGHT_MARGIN values and compute
        // per-tier margins so the codec's inner rect matches panel AR.
        // The renderer (Crop mode) uses the same formula on the decoded
        // frame so square pixels arrive on the panel. Disable to send
        // exactly the user-set width/height margin values (or 0 for no
        // margins, letting the panel stretch the full codec frame).
        const val DEFAULT_AA_AUTO_MARGINS = true
        const val DEFAULT_AA_PIXEL_ASPECT = -1  // -1 = auto-compute from display/video AR in crop mode
        const val DEFAULT_AA_TARGET_LAYOUT_WIDTH_DP = 0  // 0 = disabled (use DPI slider directly)
        // Viewing distance from driver eye to display, in millimetres. GM
        // sends this in their VideoConfiguration so the phone can pick text
        // sizes that look correct at the actual seating distance. 700mm is
        // the typical mid-IP-screen distance GM uses; tune per vehicle from
        // a tape measure or VHAL prop if available. 0 = omit field.
        const val DEFAULT_AA_VIEWING_DISTANCE_MM = 700
        // Number of additional decoded frames the car can buffer beyond the
        // codec's reorder requirement. GM hard-codes 1; matching this is
        // safest cross-phone. 0 = omit field.
        const val DEFAULT_AA_DECODER_ADDITIONAL_DEPTH = 1
        const val DEFAULT_DRIVE_SIDE = "left"
        const val DEFAULT_ALWAYS_IN_PARK = false
        // C10 currently projects only to the multimedia screen. Keep the GM
        // instrument-panel integration off, including saved prefs from older builds.
        const val CLUSTER_NAVIGATION_SUPPORTED = false
        const val DEFAULT_CLUSTER_NAVIGATION = false
        const val DEFAULT_OVERLAY_STATS_BUTTON = false
        const val DEFAULT_OVERLAY_PHONE_SWITCH_BUTTON = true
        const val DEFAULT_OVERLAY_RECONNECT_BUTTON = false
        // Telemetria ligada por padrão nos builds de teste (decisão do dono em
        // 10/10/2026): gravar sempre, inclusive na memória interna, e enviar sozinho
        // ao desplugar o cabo depois de uma conexão. Quem já mexeu no interruptor
        // "Enviar diagnóstico" mantém o que escolheu — padrão só vale para o que nunca
        // foi gravado. A retenção (FileLogWriter.pruneOld) impede o acúmulo no disco.
        const val DEFAULT_FILE_LOGGING_ENABLED = true
        const val DEFAULT_FILE_LOGGING_AUTOSTART_USB = true
        // On by default. There is no adb on the head unit, so this capture is
        // the only route to native and framework messages — the ANR evidence in
        // this project came entirely from it, and none of it appears in the
        // app's own log. Runs one `logcat --pid=<us>` process and writes
        // alongside the existing log, so the cost is one file per session.
        const val DEFAULT_LOGCAT_CAPTURE_ENABLED = true
        const val DEFAULT_LOG_PERSIST_ENABLED = true
        const val DEFAULT_LOG_UPLOAD_ENABLED = true
        const val DEFAULT_EV_CONTRIBUTION_CONSENT = false
        const val DEFAULT_SIMULATE_IGNITION_BUTTON = false
        const val DEFAULT_KNOWN_PHONE_IPS = ""
        // Vem do build (ver app/build.gradle.kts). O testador nao precisa
        // digitar endereco nem token na tela da central.
        val DEFAULT_LOG_UPLOAD_URL: String = com.leaplink.app.BuildConfig.LOG_ENDPOINT
        val DEFAULT_LOG_UPLOAD_TOKEN: String = com.leaplink.app.BuildConfig.LOG_TOKEN
        const val DEFAULT_LOG_UPLOAD_DEVICE_LABEL = "" // empty -> Build.MODEL fallback at runtime
        const val DEFAULT_SAFE_AREA_TOP = 0
        const val DEFAULT_SAFE_AREA_BOTTOM = 0
        const val DEFAULT_SAFE_AREA_LEFT = 0
        const val DEFAULT_SAFE_AREA_RIGHT = 0
        const val DEFAULT_CUSTOM_VIEWPORT_WIDTH = 0 // 0 = use full usable width
        const val DEFAULT_CUSTOM_VIEWPORT_HEIGHT = 0 // 0 = use full usable height
        const val DEFAULT_VIEWPORT_ASPECT_RATIO_LOCKED = true
        const val DEFAULT_KEY_REMAP = "" // empty = use built-in defaults
        const val DEFAULT_VOLUME_OFFSET_MEDIA = 0
        const val DEFAULT_VOLUME_OFFSET_NAVIGATION = 0
        const val DEFAULT_VOLUME_OFFSET_ASSISTANT = 0
        const val DEFAULT_DEFAULT_PHONE_NAME = "" // empty = connect to first found

        // Connection-mode constants. Kept as `const val` strings so call sites
        // can `when (mode) { CONNECTION_MODE_PHONE_HOTSPOT -> ... }` cleanly.
        const val CONNECTION_MODE_PHONE_HOTSPOT = "phone_hotspot"
        const val CONNECTION_MODE_CAR_HOTSPOT = "car_hotspot"
        const val DEFAULT_CONNECTION_MODE = CONNECTION_MODE_CAR_HOTSPOT
        const val DEFAULT_DEFAULT_PHONE_ID = ""
        const val DEFAULT_KNOWN_PHONES_JSON = "[]"
        const val DEFAULT_USB_AUTO_CONNECT = true
        const val DEFAULT_ALWAYS_ASK_PHONE = false
        const val DEFAULT_CAR_HOTSPOT_AUTO_INTERFACE = true
        const val DEFAULT_CAR_HOTSPOT_INTERFACE_NAME = ""

        // EV tuning defaults — must reproduce current hardcoded VEM behavior
        // when EV_TUNING_ENABLED=false (see sendEnergyModelSensor in
        // app/src/main/cpp/jni_session.cpp).
        const val EV_DRIVING_MODE_DERIVED = "derived"
        const val EV_DRIVING_MODE_MANUAL = "manual"
        const val EV_DRIVING_MODE_MULTIPLIER = "multiplier"
        const val EV_DRIVING_MODE_LEARNED = "learned"

        const val DEFAULT_EV_TUNING_ENABLED = false
        const val DEFAULT_EV_DRIVING_MODE = EV_DRIVING_MODE_DERIVED
        const val DEFAULT_EV_DRIVING_WH_PER_KM = 160
        const val DEFAULT_EV_DRIVING_MULTIPLIER_PCT = 100
        const val DEFAULT_EV_AUX_WH_PER_KM_X10 = 20      // 2.0
        const val DEFAULT_EV_AERO_COEF_X100 = 36         // 0.36
        const val DEFAULT_EV_RESERVE_PCT = 5
        const val DEFAULT_EV_MAX_CHARGE_KW = 150
        const val DEFAULT_EV_MAX_DISCHARGE_KW = 150

        const val DEFAULT_EV_USE_EPA_BASELINE = false
        const val DEFAULT_EV_PROFILES_LAST_UPDATE_MS = 0L
        const val DEFAULT_EV_PROFILES_UPDATE_URL =
            "https://raw.githubusercontent.com/mossyhub/openautolink/main/app/src/main/assets/ev_profiles.json"

        const val DEFAULT_EV_LEARNED_RATES_JSON = "{}"
    }

    val videoAutoNegotiate: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[VIDEO_AUTO_NEGOTIATE] ?: DEFAULT_VIDEO_AUTO_NEGOTIATE
    }

    val videoCodec: Flow<String> = dataStore.data.map { prefs ->
        prefs[VIDEO_CODEC] ?: DEFAULT_VIDEO_CODEC
    }

    val seedIdrThresholds: Flow<SeedIdrThresholds> = dataStore.data.map { prefs ->
        SeedIdrThresholds(
            h264Bytes = SeedIdrPolicy.sanitizeThreshold(
                prefs[VIDEO_SEED_THRESHOLD_H264] ?: DEFAULT_VIDEO_SEED_THRESHOLD_H264,
            ),
            h265Bytes = SeedIdrPolicy.sanitizeThreshold(
                prefs[VIDEO_SEED_THRESHOLD_H265] ?: DEFAULT_VIDEO_SEED_THRESHOLD_H265,
            ),
            vp9Bytes = SeedIdrPolicy.sanitizeThreshold(
                prefs[VIDEO_SEED_THRESHOLD_VP9] ?: DEFAULT_VIDEO_SEED_THRESHOLD_VP9,
            ),
        )
    }

    val videoFps: Flow<Int> = dataStore.data.map { prefs ->
        prefs[VIDEO_FPS] ?: DEFAULT_VIDEO_FPS
    }

    val galVersion: Flow<String> = dataStore.data.map { prefs ->
        GalProtocolPolicy.resolvePersistedVersion(prefs[GAL_VERSION])
    }

    val displayMode: Flow<String> = dataStore.data.map { prefs ->
        prefs[DISPLAY_MODE] ?: DEFAULT_DISPLAY_MODE
    }

    val micSource: Flow<String> = dataStore.data.map { prefs ->
        prefs[MIC_SOURCE] ?: DEFAULT_MIC_SOURCE
    }

    val btMacOverride: Flow<String> = dataStore.data.map { prefs ->
        prefs[BT_MAC_OVERRIDE] ?: DEFAULT_BT_MAC_OVERRIDE
    }

    val syncAaTheme: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[SYNC_AA_THEME] ?: DEFAULT_SYNC_AA_THEME
    }

    val hideAaClock: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[HIDE_AA_CLOCK] ?: DEFAULT_HIDE_AA_CLOCK
    }

    val hidePhoneSignal: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[HIDE_PHONE_SIGNAL] ?: DEFAULT_HIDE_PHONE_SIGNAL
    }

    val hideBatteryLevel: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[HIDE_BATTERY_LEVEL] ?: DEFAULT_HIDE_BATTERY_LEVEL
    }

    val sendImuSensors: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[SEND_IMU_SENSORS] ?: DEFAULT_SEND_IMU_SENSORS
    }

    val distanceUnits: Flow<String> = dataStore.data.map { prefs ->
        prefs[DISTANCE_UNITS] ?: DEFAULT_DISTANCE_UNITS
    }

    val videoScalingMode: Flow<String> = dataStore.data.map { prefs ->
        prefs[VIDEO_SCALING_MODE] ?: DEFAULT_VIDEO_SCALING_MODE
    }

    val hotspotSsid: Flow<String> = combine(dataStore.data, wirelessNetwork) { prefs, live ->
        live?.ssid ?: prefs[HOTSPOT_SSID] ?: DEFAULT_HOTSPOT_SSID
    }

    val hotspotPassword: Flow<String> = combine(dataStore.data, wirelessNetwork) { prefs, live ->
        live?.password ?: prefs[HOTSPOT_PASSWORD] ?: DEFAULT_HOTSPOT_PASSWORD
    }

    /** AP BSSID advertised to the phone during the WPP handshake. */
    val wppBssid: Flow<String> = combine(dataStore.data, wirelessNetwork) { prefs, live ->
        live?.bssid ?: prefs[WPP_BSSID] ?: ""
    }

    /** Exact AP frequency in MHz advertised to the phone; 0 = use the default set. */
    val wppChannelMhz: Flow<Int> = combine(dataStore.data, wirelessNetwork) { prefs, live ->
        live?.mhz ?: prefs[WPP_CHANNEL_MHZ] ?: 0
    }

    /** Os canais da rede ativa para o `supportedWifiChannels` do Android Auto, se ela os deu. */
    val wppLiveChannelsMhz: Flow<List<Int>> = wirelessNetwork.map { it?.channelsMhz.orEmpty() }

    /** Interface whose IPv4 is advertised to the phone. */
    val wppApInterface: Flow<String> = combine(dataStore.data, wirelessNetwork) { prefs, live ->
        live?.iface ?: prefs[WPP_AP_INTERFACE]
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_WPP_AP_INTERFACE
    }

    val directTransport: Flow<String> = combine(dataStore.data, wirelessNetwork) { prefs, live ->
        if (!com.leaplink.app.FeatureFlags.WIRELESS) return@combine DIRECT_TRANSPORT_USB
        if (live != null) return@combine live.transport
        // On C10 only a selected, live P2P lease may activate WPP. Ignore stale
        // hotspot/companion settings inherited from early OpenAuto ports.
        if (com.leaplink.app.FeatureFlags.WAA_DIRECT) return@combine DIRECT_TRANSPORT_USB
        // Migrate any saved "nearby" preference to "hotspot" — Nearby Connections
        // is no longer used; the companion app speaks TCP over the shared WiFi.
        val raw = prefs[DIRECT_TRANSPORT] ?: DEFAULT_DIRECT_TRANSPORT
        if (raw == "nearby") "hotspot" else raw
    }

    val manualIpEnabled: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[MANUAL_IP_ENABLED] ?: DEFAULT_MANUAL_IP_ENABLED
    }

    val manualIpAddress: Flow<String> = dataStore.data.map { prefs ->
        prefs[MANUAL_IP_ADDRESS] ?: DEFAULT_MANUAL_IP_ADDRESS
    }

    val aaResolution: Flow<String> = dataStore.data.map { prefs ->
        prefs[AA_RESOLUTION] ?: DEFAULT_AA_RESOLUTION
    }

    val uiDensityDpi: Flow<Int> = dataStore.data.map { prefs ->
        prefs[UI_DENSITY_DPI] ?: DEFAULT_UI_DENSITY_DPI
    }

    val themeAccent: Flow<com.leaplink.app.ui.theme.ThemeAccent?> = dataStore.data.map { prefs ->
        prefs[THEME_ACCENT_HUE]?.let { hue ->
            com.leaplink.app.ui.theme.ThemeAccent(hue, prefs[THEME_ACCENT_CHROMA] ?: 1f)
        }
    }

    val aaDpi: Flow<Int> = dataStore.data.map { prefs ->
        prefs[AA_DPI] ?: DEFAULT_AA_DPI
    }

    val aaAutoDpi: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[AA_AUTO_DPI] ?: DEFAULT_AA_AUTO_DPI
    }

    val aaWidthMargin: Flow<Int> = dataStore.data.map { prefs ->
        prefs[AA_WIDTH_MARGIN] ?: DEFAULT_AA_WIDTH_MARGIN
    }

    val aaHeightMargin: Flow<Int> = dataStore.data.map { prefs ->
        prefs[AA_HEIGHT_MARGIN] ?: DEFAULT_AA_HEIGHT_MARGIN
    }

    val aaAutoMargins: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[AA_AUTO_MARGINS] ?: DEFAULT_AA_AUTO_MARGINS
    }

    val aaPixelAspect: Flow<Int> = dataStore.data.map { prefs ->
        prefs[AA_PIXEL_ASPECT] ?: DEFAULT_AA_PIXEL_ASPECT
    }

    val aaTargetLayoutWidthDp: Flow<Int> = dataStore.data.map { prefs ->
        prefs[AA_TARGET_LAYOUT_WIDTH_DP] ?: DEFAULT_AA_TARGET_LAYOUT_WIDTH_DP
    }

    val aaViewingDistanceMm: Flow<Int> = dataStore.data.map { prefs ->
        prefs[AA_VIEWING_DISTANCE_MM] ?: DEFAULT_AA_VIEWING_DISTANCE_MM
    }

    val aaDecoderAdditionalDepth: Flow<Int> = dataStore.data.map { prefs ->
        prefs[AA_DECODER_ADDITIONAL_DEPTH] ?: DEFAULT_AA_DECODER_ADDITIONAL_DEPTH
    }

    val driveSide: Flow<String> = dataStore.data.map { prefs ->
        prefs[DRIVE_SIDE] ?: DEFAULT_DRIVE_SIDE
    }

    val alwaysInPark: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[ALWAYS_IN_PARK] ?: DEFAULT_ALWAYS_IN_PARK
    }

    val clusterNavigation: Flow<Boolean> = dataStore.data.map { prefs ->
        CLUSTER_NAVIGATION_SUPPORTED && (prefs[CLUSTER_NAVIGATION] ?: DEFAULT_CLUSTER_NAVIGATION)
    }

    val overlayStatsButton: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[OVERLAY_STATS_BUTTON] ?: DEFAULT_OVERLAY_STATS_BUTTON
    }

    val overlayPhoneSwitchButton: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[OVERLAY_PHONE_SWITCH_BUTTON] ?: DEFAULT_OVERLAY_PHONE_SWITCH_BUTTON
    }

    val overlayReconnectButton: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[OVERLAY_RECONNECT_BUTTON] ?: DEFAULT_OVERLAY_RECONNECT_BUTTON
    }

    val fileLoggingEnabled: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[FILE_LOGGING_ENABLED] ?: DEFAULT_FILE_LOGGING_ENABLED
    }

    val fileLoggingAutoStartUsb: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[FILE_LOGGING_AUTOSTART_USB] ?: DEFAULT_FILE_LOGGING_AUTOSTART_USB
    }

    val logcatCaptureEnabled: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[LOGCAT_CAPTURE_ENABLED] ?: DEFAULT_LOGCAT_CAPTURE_ENABLED
    }

    val logPersistEnabled: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[LOG_PERSIST_ENABLED] ?: DEFAULT_LOG_PERSIST_ENABLED
    }

    val logUploadEnabled: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[LOG_UPLOAD_ENABLED] ?: DEFAULT_LOG_UPLOAD_ENABLED
    }

    val evContributionConsent: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[EV_CONTRIBUTION_CONSENT] ?: DEFAULT_EV_CONTRIBUTION_CONSENT
    }

    val evContributionBinding: Flow<String> = dataStore.data.map { prefs ->
        prefs[EV_CONTRIBUTION_BINDING] ?: ""
    }

    val simulateIgnitionButton: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[SIMULATE_IGNITION_BUTTON] ?: DEFAULT_SIMULATE_IGNITION_BUTTON
    }

    val knownPhoneIps: Flow<String> = dataStore.data.map { prefs ->
        prefs[KNOWN_PHONE_IPS] ?: DEFAULT_KNOWN_PHONE_IPS
    }

    val logUploadUrl: Flow<String> = dataStore.data.map { prefs ->
        prefs[LOG_UPLOAD_URL] ?: DEFAULT_LOG_UPLOAD_URL
    }

    val logUploadToken: Flow<String> = dataStore.data.map { prefs ->
        prefs[LOG_UPLOAD_TOKEN] ?: DEFAULT_LOG_UPLOAD_TOKEN
    }

    val logUploadDeviceLabel: Flow<String> = dataStore.data.map { prefs ->
        prefs[LOG_UPLOAD_DEVICE_LABEL] ?: DEFAULT_LOG_UPLOAD_DEVICE_LABEL
    }

    val safeAreaTop: Flow<Int> = dataStore.data.map { prefs ->
        prefs[SAFE_AREA_TOP] ?: DEFAULT_SAFE_AREA_TOP
    }

    val safeAreaBottom: Flow<Int> = dataStore.data.map { prefs ->
        prefs[SAFE_AREA_BOTTOM] ?: DEFAULT_SAFE_AREA_BOTTOM
    }

    val safeAreaLeft: Flow<Int> = dataStore.data.map { prefs ->
        prefs[SAFE_AREA_LEFT] ?: DEFAULT_SAFE_AREA_LEFT
    }

    val safeAreaRight: Flow<Int> = dataStore.data.map { prefs ->
        prefs[SAFE_AREA_RIGHT] ?: DEFAULT_SAFE_AREA_RIGHT
    }

    val customViewportWidth: Flow<Int> = dataStore.data.map { prefs ->
        prefs[CUSTOM_VIEWPORT_WIDTH] ?: DEFAULT_CUSTOM_VIEWPORT_WIDTH
    }

    val customViewportHeight: Flow<Int> = dataStore.data.map { prefs ->
        prefs[CUSTOM_VIEWPORT_HEIGHT] ?: DEFAULT_CUSTOM_VIEWPORT_HEIGHT
    }

    val viewportAspectRatioLocked: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[VIEWPORT_ASPECT_RATIO_LOCKED] ?: DEFAULT_VIEWPORT_ASPECT_RATIO_LOCKED
    }

    suspend fun setHotspotSsid(ssid: String) {
        dataStore.edit { it[HOTSPOT_SSID] = ssid }
    }

    /** Store a received network identity as one snapshot; SSIDs are not trimmed. */
    suspend fun setWppConfig(
        ssid: String,
        bssid: String,
        applyIfCurrent: (() -> Unit) -> Boolean,
    ): Boolean {
        var applied = false
        dataStore.edit { prefs ->
            applied = applyIfCurrent {
                prefs[HOTSPOT_SSID] = ssid
                prefs[WPP_BSSID] = bssid.trim()
            }
        }
        return applied
    }

    suspend fun setWppBssid(bssid: String) {
        dataStore.edit { it[WPP_BSSID] = bssid.trim() }
    }

    suspend fun setWppChannelMhz(mhz: Int) {
        dataStore.edit { it[WPP_CHANNEL_MHZ] = mhz }
    }

    suspend fun setWppApInterface(name: String) {
        dataStore.edit {
            it[WPP_AP_INTERFACE] = name.trim().ifEmpty { DEFAULT_WPP_AP_INTERFACE }
        }
    }

    suspend fun setHotspotPassword(password: String) {
        dataStore.edit { it[HOTSPOT_PASSWORD] = password }
    }

    /** [channelsMhz]: a lista que o celular cruza com a dele; vazia, vale o canal [mhz]. */
    data class WirelessNetworkSnapshot(val transport: String, val ssid: String, val password: String,
        val bssid: String, val iface: String, val mhz: Int, val channelsMhz: List<Int> = emptyList())

    suspend fun installWirelessNetwork(ssid: String, password: String, bssid: String, iface: String,
                                      mhz: Int, channelsMhz: List<Int> = emptyList()): WirelessNetworkSnapshot {
        val lease = WirelessNetworkSnapshot(DIRECT_TRANSPORT_WPP, ssid, password, bssid, iface, mhz, channelsMhz)
        check(wirelessNetwork.compareAndSet(null, lease)) { "Outro grupo Wi-Fi já tem a conexão." }
        return lease
    }

    suspend fun restoreWirelessNetwork(lease: WirelessNetworkSnapshot) {
        // Identity protects a replacement group even if Android reused SSID/BSSID.
        synchronized(wirelessNetwork) {
            if (wirelessNetwork.value === lease) wirelessNetwork.value = null
        }
    }

    suspend fun setDirectTransport(transport: String) {
        dataStore.edit { it[DIRECT_TRANSPORT] = transport }
    }

    suspend fun setManualIpEnabled(enabled: Boolean) {
        dataStore.edit { it[MANUAL_IP_ENABLED] = enabled }
    }

    suspend fun setManualIpAddress(address: String) {
        dataStore.edit { it[MANUAL_IP_ADDRESS] = address }
    }

    suspend fun setAaResolution(resolution: String) {
        dataStore.edit { it[AA_RESOLUTION] = resolution }
    }

    suspend fun setAaDpi(dpi: Int) {
        dataStore.edit { it[AA_DPI] = dpi }
    }

    suspend fun setUiDensityDpi(dpi: Int) {
        dataStore.edit { it[UI_DENSITY_DPI] = dpi }
    }

    /** null volta ao verde original. */
    suspend fun setThemeAccent(accent: com.leaplink.app.ui.theme.ThemeAccent?) {
        dataStore.edit {
            if (accent == null) {
                it.remove(THEME_ACCENT_HUE)
                it.remove(THEME_ACCENT_CHROMA)
            } else {
                it[THEME_ACCENT_HUE] = accent.hue
                it[THEME_ACCENT_CHROMA] = accent.chroma
            }
        }
    }

    suspend fun setAaAutoDpi(value: Boolean) {
        dataStore.edit { it[AA_AUTO_DPI] = value }
    }

    suspend fun setAaWidthMargin(margin: Int) {
        dataStore.edit { it[AA_WIDTH_MARGIN] = margin }
    }

    suspend fun setAaHeightMargin(margin: Int) {
        dataStore.edit { it[AA_HEIGHT_MARGIN] = margin }
    }

    suspend fun setAaAutoMargins(value: Boolean) {
        dataStore.edit { it[AA_AUTO_MARGINS] = value }
    }

    suspend fun setAaPixelAspect(value: Int) {
        dataStore.edit { it[AA_PIXEL_ASPECT] = value }
    }

    suspend fun setAaTargetLayoutWidthDp(value: Int) {
        dataStore.edit { it[AA_TARGET_LAYOUT_WIDTH_DP] = value }
    }

    suspend fun setAaViewingDistanceMm(value: Int) {
        dataStore.edit { it[AA_VIEWING_DISTANCE_MM] = value }
    }

    suspend fun setAaDecoderAdditionalDepth(value: Int) {
        dataStore.edit { it[AA_DECODER_ADDITIONAL_DEPTH] = value }
    }

    suspend fun setVideoAutoNegotiate(enabled: Boolean) {
        dataStore.edit { it[VIDEO_AUTO_NEGOTIATE] = enabled }
    }

    suspend fun setLogUploadEnabled(value: Boolean) {
        dataStore.edit { it[LOG_UPLOAD_ENABLED] = value }
    }

    suspend fun setEvContributionConsent(value: Boolean, binding: String? = null) {
        dataStore.edit {
            it[EV_CONTRIBUTION_CONSENT] = value
            if (value && !binding.isNullOrBlank()) it[EV_CONTRIBUTION_BINDING] = binding
            if (!value) it.remove(EV_CONTRIBUTION_BINDING)
        }
    }

    suspend fun setSimulateIgnitionButton(value: Boolean) {
        dataStore.edit { it[SIMULATE_IGNITION_BUTTON] = value }
    }

    suspend fun setKnownPhoneIps(value: String) {
        dataStore.edit { it[KNOWN_PHONE_IPS] = value }
    }

    suspend fun setLogUploadUrl(value: String) {
        dataStore.edit { it[LOG_UPLOAD_URL] = value.trim() }
    }

    suspend fun setLogUploadToken(value: String) {
        dataStore.edit { it[LOG_UPLOAD_TOKEN] = value.trim() }
    }

    suspend fun setLogUploadDeviceLabel(value: String) {
        dataStore.edit { it[LOG_UPLOAD_DEVICE_LABEL] = value.trim() }
    }

    suspend fun setVideoCodec(codec: String) {
        dataStore.edit { it[VIDEO_CODEC] = codec }
    }

    suspend fun setVideoSeedThresholdH264(bytes: Int) {
        dataStore.edit { it[VIDEO_SEED_THRESHOLD_H264] = SeedIdrPolicy.sanitizeThreshold(bytes) }
    }

    suspend fun setVideoSeedThresholdH265(bytes: Int) {
        dataStore.edit { it[VIDEO_SEED_THRESHOLD_H265] = SeedIdrPolicy.sanitizeThreshold(bytes) }
    }

    suspend fun setVideoSeedThresholdVp9(bytes: Int) {
        dataStore.edit { it[VIDEO_SEED_THRESHOLD_VP9] = SeedIdrPolicy.sanitizeThreshold(bytes) }
    }

    suspend fun setVideoFps(fps: Int) {
        dataStore.edit { it[VIDEO_FPS] = fps }
    }

    suspend fun setGalVersion(version: String) {
        val safeVersion = version.takeIf { it in GalProtocolPolicy.supportedVersions }
            ?: DEFAULT_GAL_VERSION
        dataStore.edit {
            it[GAL_VERSION] = safeVersion
            it.remove(EXPERIMENTAL_GAL6)
        }
    }

    suspend fun setDisplayMode(mode: String) {
        dataStore.edit { it[DISPLAY_MODE] = mode }
    }

    suspend fun setMicSource(source: String) {
        dataStore.edit { it[MIC_SOURCE] = source }
    }

    /** Normalise a user-entered MAC: strip whitespace, uppercase, accept blank to clear. */
    suspend fun setBtMacOverride(mac: String) {
        val cleaned = mac.trim().uppercase().replace('-', ':')
        dataStore.edit { it[BT_MAC_OVERRIDE] = cleaned }
    }

    suspend fun setSyncAaTheme(enabled: Boolean) {
        dataStore.edit { it[SYNC_AA_THEME] = enabled }
    }

    suspend fun setHideAaClock(enabled: Boolean) {
        dataStore.edit { it[HIDE_AA_CLOCK] = enabled }
    }

    suspend fun setHidePhoneSignal(enabled: Boolean) {
        dataStore.edit { it[HIDE_PHONE_SIGNAL] = enabled }
    }

    suspend fun setHideBatteryLevel(enabled: Boolean) {
        dataStore.edit { it[HIDE_BATTERY_LEVEL] = enabled }
    }

    suspend fun setSendImuSensors(enabled: Boolean) {
        dataStore.edit { it[SEND_IMU_SENSORS] = enabled }
    }

    suspend fun setDistanceUnits(units: String) {
        dataStore.edit { it[DISTANCE_UNITS] = units }
    }

    suspend fun setVideoScalingMode(mode: String) {
        dataStore.edit { it[VIDEO_SCALING_MODE] = mode }
    }

    suspend fun setDriveSide(side: String) {
        dataStore.edit { it[DRIVE_SIDE] = side }
    }

    suspend fun setAlwaysInPark(enabled: Boolean) {
        dataStore.edit { it[ALWAYS_IN_PARK] = enabled }
    }

    suspend fun setClusterNavigation(enabled: Boolean) {
        dataStore.edit { it[CLUSTER_NAVIGATION] = enabled && CLUSTER_NAVIGATION_SUPPORTED }
    }

    suspend fun setOverlayStatsButton(visible: Boolean) {
        dataStore.edit { it[OVERLAY_STATS_BUTTON] = visible }
    }

    suspend fun setOverlayPhoneSwitchButton(visible: Boolean) {
        dataStore.edit { it[OVERLAY_PHONE_SWITCH_BUTTON] = visible }
    }

    suspend fun setOverlayReconnectButton(visible: Boolean) {
        dataStore.edit { it[OVERLAY_RECONNECT_BUTTON] = visible }
    }

    suspend fun setFileLoggingEnabled(enabled: Boolean) {
        dataStore.edit { it[FILE_LOGGING_ENABLED] = enabled }
    }

    suspend fun setFileLoggingAutoStartUsb(enabled: Boolean) {
        dataStore.edit { it[FILE_LOGGING_AUTOSTART_USB] = enabled }
    }

    suspend fun setLogcatCaptureEnabled(enabled: Boolean) {
        dataStore.edit { it[LOGCAT_CAPTURE_ENABLED] = enabled }
    }

    suspend fun setLogPersistEnabled(enabled: Boolean) {
        dataStore.edit { it[LOG_PERSIST_ENABLED] = enabled }
    }

    suspend fun setSafeAreaTop(value: Int) {
        dataStore.edit { it[SAFE_AREA_TOP] = value }
    }

    suspend fun setSafeAreaBottom(value: Int) {
        dataStore.edit { it[SAFE_AREA_BOTTOM] = value }
    }

    suspend fun setSafeAreaLeft(value: Int) {
        dataStore.edit { it[SAFE_AREA_LEFT] = value }
    }

    suspend fun setSafeAreaRight(value: Int) {
        dataStore.edit { it[SAFE_AREA_RIGHT] = value }
    }

    suspend fun setCustomViewportWidth(width: Int) {
        dataStore.edit { it[CUSTOM_VIEWPORT_WIDTH] = width }
    }

    suspend fun setCustomViewportHeight(height: Int) {
        dataStore.edit { it[CUSTOM_VIEWPORT_HEIGHT] = height }
    }

    suspend fun setViewportAspectRatioLocked(locked: Boolean) {
        dataStore.edit { it[VIEWPORT_ASPECT_RATIO_LOCKED] = locked }
    }

    // Key remapping
    val leapOsWheelBinder: Flow<Boolean> = dataStore.data.map { it[LEAPOS_WHEEL_BINDER] ?: false }
    suspend fun setLeapOsWheelBinder(enabled: Boolean) {
        dataStore.edit { it[LEAPOS_WHEEL_BINDER] = enabled }
    }

    val keyRemap: Flow<String> = dataStore.data.map { prefs ->
        prefs[KEY_REMAP] ?: DEFAULT_KEY_REMAP
    }

    suspend fun setKeyRemap(json: String) {
        dataStore.edit { it[KEY_REMAP] = json }
    }

    // Per-purpose volume offsets
    val volumeOffsetMedia: Flow<Int> = dataStore.data.map { prefs ->
        prefs[VOLUME_OFFSET_MEDIA] ?: DEFAULT_VOLUME_OFFSET_MEDIA
    }
    val volumeOffsetNavigation: Flow<Int> = dataStore.data.map { prefs ->
        prefs[VOLUME_OFFSET_NAVIGATION] ?: DEFAULT_VOLUME_OFFSET_NAVIGATION
    }
    val volumeOffsetAssistant: Flow<Int> = dataStore.data.map { prefs ->
        prefs[VOLUME_OFFSET_ASSISTANT] ?: DEFAULT_VOLUME_OFFSET_ASSISTANT
    }

    suspend fun setVolumeOffsetMedia(offset: Int) {
        dataStore.edit { it[VOLUME_OFFSET_MEDIA] = offset.coerceIn(-100, 100) }
    }
    suspend fun setVolumeOffsetNavigation(offset: Int) {
        dataStore.edit { it[VOLUME_OFFSET_NAVIGATION] = offset.coerceIn(-100, 100) }
    }
    suspend fun setVolumeOffsetAssistant(offset: Int) {
        dataStore.edit { it[VOLUME_OFFSET_ASSISTANT] = offset.coerceIn(-100, 100) }
    }

    // Default phone name for auto-connect
    val defaultPhoneName: Flow<String> = dataStore.data.map { prefs ->
        prefs[DEFAULT_PHONE_NAME] ?: DEFAULT_DEFAULT_PHONE_NAME
    }

    suspend fun setDefaultPhoneName(name: String) {
        dataStore.edit { it[DEFAULT_PHONE_NAME] = name }
    }

    // ── Multi-phone (Car Hotspot mode) ──────────────────────────────

    val connectionMode: Flow<String> = dataStore.data.map { prefs ->
        prefs[CONNECTION_MODE] ?: DEFAULT_CONNECTION_MODE
    }

    suspend fun setConnectionMode(mode: String) {
        // Sanitize unknown values to the default rather than persisting junk.
        val sanitized = when (mode) {
            CONNECTION_MODE_PHONE_HOTSPOT, CONNECTION_MODE_CAR_HOTSPOT -> mode
            else -> DEFAULT_CONNECTION_MODE
        }
        dataStore.edit { it[CONNECTION_MODE] = sanitized }
    }

    val defaultPhoneId: Flow<String> = dataStore.data.map { prefs ->
        prefs[DEFAULT_PHONE_ID] ?: DEFAULT_DEFAULT_PHONE_ID
    }

    suspend fun setDefaultPhoneId(id: String) {
        dataStore.edit { it[DEFAULT_PHONE_ID] = id }
    }

    val knownPhonesJson: Flow<String> = dataStore.data.map { prefs ->
        prefs[KNOWN_PHONES_JSON] ?: DEFAULT_KNOWN_PHONES_JSON
    }

    suspend fun setKnownPhonesJson(json: String) {
        dataStore.edit { it[KNOWN_PHONES_JSON] = json }
    }

    val knownUsbPhonesJson: Flow<String> = dataStore.data.map { prefs ->
        prefs[KNOWN_USB_PHONES_JSON] ?: DEFAULT_KNOWN_PHONES_JSON
    }

    suspend fun setKnownUsbPhonesJson(json: String) {
        dataStore.edit { it[KNOWN_USB_PHONES_JSON] = json }
    }

    /** VID:PID separados por vírgula. Ver [com.leaplink.app.transport.usb.UsbAoaProbeMemory]. */
    val usbAoaResponders: Flow<String> = dataStore.data.map { it[USB_AOA_RESPONDERS] ?: "" }
    val usbAoaNonResponders: Flow<String> = dataStore.data.map { it[USB_AOA_NON_RESPONDERS] ?: "" }

    suspend fun setUsbAoaProbes(responders: String, nonResponders: String) {
        dataStore.edit {
            it[USB_AOA_RESPONDERS] = responders
            it[USB_AOA_NON_RESPONDERS] = nonResponders
        }
    }

    val usbAutoConnect: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[USB_AUTO_CONNECT] ?: DEFAULT_USB_AUTO_CONNECT
    }

    suspend fun setUsbAutoConnect(enabled: Boolean) {
        dataStore.edit { it[USB_AUTO_CONNECT] = enabled }
    }

    val alwaysAskPhone: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[ALWAYS_ASK_PHONE] ?: DEFAULT_ALWAYS_ASK_PHONE
    }

    suspend fun setAlwaysAskPhone(enabled: Boolean) {
        dataStore.edit { it[ALWAYS_ASK_PHONE] = enabled }
    }

    val carHotspotAutoInterface: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[CAR_HOTSPOT_AUTO_INTERFACE] ?: DEFAULT_CAR_HOTSPOT_AUTO_INTERFACE
    }

    suspend fun setCarHotspotAutoInterface(enabled: Boolean) {
        dataStore.edit { it[CAR_HOTSPOT_AUTO_INTERFACE] = enabled }
    }

    val carHotspotInterfaceName: Flow<String> = dataStore.data.map { prefs ->
        prefs[CAR_HOTSPOT_INTERFACE_NAME] ?: DEFAULT_CAR_HOTSPOT_INTERFACE_NAME
    }

    suspend fun setCarHotspotInterfaceName(name: String) {
        dataStore.edit { it[CAR_HOTSPOT_INTERFACE_NAME] = name }
    }

    // ── EV energy model tuning ──────────────────────────────────────

    val evTuningEnabled: Flow<Boolean> = dataStore.data.map { p ->
        p[EV_TUNING_ENABLED] ?: DEFAULT_EV_TUNING_ENABLED
    }

    suspend fun setEvTuningEnabled(enabled: Boolean) {
        dataStore.edit { it[EV_TUNING_ENABLED] = enabled }
    }

    val evDrivingMode: Flow<String> = dataStore.data.map { p ->
        p[EV_DRIVING_MODE] ?: DEFAULT_EV_DRIVING_MODE
    }

    suspend fun setEvDrivingMode(mode: String) {
        val sanitized = when (mode) {
            EV_DRIVING_MODE_DERIVED, EV_DRIVING_MODE_MANUAL,
            EV_DRIVING_MODE_MULTIPLIER, EV_DRIVING_MODE_LEARNED -> mode
            else -> DEFAULT_EV_DRIVING_MODE
        }
        dataStore.edit { it[EV_DRIVING_MODE] = sanitized }
    }

    val evDrivingWhPerKm: Flow<Int> = dataStore.data.map { p ->
        p[EV_DRIVING_WH_PER_KM] ?: DEFAULT_EV_DRIVING_WH_PER_KM
    }

    suspend fun setEvDrivingWhPerKm(value: Int) {
        dataStore.edit { it[EV_DRIVING_WH_PER_KM] = value.coerceIn(80, 300) }
    }

    val evDrivingMultiplierPct: Flow<Int> = dataStore.data.map { p ->
        p[EV_DRIVING_MULTIPLIER_PCT] ?: DEFAULT_EV_DRIVING_MULTIPLIER_PCT
    }

    suspend fun setEvDrivingMultiplierPct(value: Int) {
        dataStore.edit { it[EV_DRIVING_MULTIPLIER_PCT] = value.coerceIn(50, 150) }
    }

    val evAuxWhPerKmX10: Flow<Int> = dataStore.data.map { p ->
        p[EV_AUX_WH_PER_KM_X10] ?: DEFAULT_EV_AUX_WH_PER_KM_X10
    }

    suspend fun setEvAuxWhPerKmX10(value: Int) {
        dataStore.edit { it[EV_AUX_WH_PER_KM_X10] = value.coerceIn(0, 100) }
    }

    val evAeroCoefX100: Flow<Int> = dataStore.data.map { p ->
        p[EV_AERO_COEF_X100] ?: DEFAULT_EV_AERO_COEF_X100
    }

    suspend fun setEvAeroCoefX100(value: Int) {
        dataStore.edit { it[EV_AERO_COEF_X100] = value.coerceIn(20, 45) }
    }

    val evReservePct: Flow<Int> = dataStore.data.map { p ->
        p[EV_RESERVE_PCT] ?: DEFAULT_EV_RESERVE_PCT
    }

    suspend fun setEvReservePct(value: Int) {
        dataStore.edit { it[EV_RESERVE_PCT] = value.coerceIn(0, 15) }
    }

    val evMaxChargeKw: Flow<Int> = dataStore.data.map { p ->
        p[EV_MAX_CHARGE_KW] ?: DEFAULT_EV_MAX_CHARGE_KW
    }

    suspend fun setEvMaxChargeKw(value: Int) {
        dataStore.edit { it[EV_MAX_CHARGE_KW] = value.coerceIn(50, 350) }
    }

    val evMaxDischargeKw: Flow<Int> = dataStore.data.map { p ->
        p[EV_MAX_DISCHARGE_KW] ?: DEFAULT_EV_MAX_DISCHARGE_KW
    }

    suspend fun setEvMaxDischargeKw(value: Int) {
        dataStore.edit { it[EV_MAX_DISCHARGE_KW] = value.coerceIn(50, 300) }
    }

    // ── EV profile prefill (Phase 2 / 2b) ───────────────────────────

    val evUseEpaBaseline: Flow<Boolean> = dataStore.data.map { p ->
        p[EV_USE_EPA_BASELINE] ?: DEFAULT_EV_USE_EPA_BASELINE
    }

    suspend fun setEvUseEpaBaseline(enabled: Boolean) {
        dataStore.edit { it[EV_USE_EPA_BASELINE] = enabled }
    }

    val evProfilesLastUpdateMs: Flow<Long> = dataStore.data.map { p ->
        p[EV_PROFILES_LAST_UPDATE_MS] ?: DEFAULT_EV_PROFILES_LAST_UPDATE_MS
    }

    suspend fun setEvProfilesLastUpdateMs(ms: Long) {
        dataStore.edit { it[EV_PROFILES_LAST_UPDATE_MS] = ms }
    }

    val evProfilesUpdateUrl: Flow<String> = dataStore.data.map { p ->
        val raw = p[EV_PROFILES_UPDATE_URL] ?: DEFAULT_EV_PROFILES_UPDATE_URL
        if (raw.isBlank()) DEFAULT_EV_PROFILES_UPDATE_URL else raw
    }

    suspend fun setEvProfilesUpdateUrl(url: String) {
        dataStore.edit { it[EV_PROFILES_UPDATE_URL] = url }
    }

    val evLearnedRatesJson: Flow<String> = dataStore.data.map { p ->
        p[EV_LEARNED_RATES_JSON] ?: DEFAULT_EV_LEARNED_RATES_JSON
    }

    suspend fun setEvLearnedRatesJson(json: String) {
        dataStore.edit { it[EV_LEARNED_RATES_JSON] = json }
    }
}
