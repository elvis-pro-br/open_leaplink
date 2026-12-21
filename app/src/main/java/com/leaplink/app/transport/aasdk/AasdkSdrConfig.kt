package com.leaplink.app.transport.aasdk

/**
 * Configuration for the AA Service Discovery Response (SDR).
 *
 * Passed to native code which builds the protobuf SDR that tells
 * the phone what this head unit supports.
 *
 * Fields are accessed from C++ via JNI GetIntField/GetObjectField.
 */
class AasdkSdrConfig(
    /** Video width in pixels (e.g. 1920). */
    @JvmField val videoWidth: Int = 1920,

    /** Video height in pixels (e.g. 1080). */
    @JvmField val videoHeight: Int = 1080,

    /** Video frames per second (e.g. 60). */
    @JvmField val videoFps: Int = 60,

    /** Video DPI for UI scaling (e.g. 160). */
    @JvmField val videoDpi: Int = 160,

    /** Stable inset width margin in pixels. */
    @JvmField val marginWidth: Int = 0,

    /** Stable inset height margin in pixels. */
    @JvmField val marginHeight: Int = 0,

    /**
     * When true (default), C++ ignores [marginWidth]/[marginHeight] and
     * auto-computes per-tier margins from [panelWidth]/[panelHeight] so the
     * codec's inner rect matches panel AR. When false, use the literal
     * margin values (0 = stretch full codec frame onto panel).
     */
    @JvmField val autoMargins: Boolean = true,

    /** Pixel aspect ratio × 10000 (0 = square pixels). */
    @JvmField val pixelAspectE4: Int = 0,

    /** Bluetooth MAC address of the car (for BT pairing service). */
    @JvmField val btMacAddress: String = "",

    /**
     * Vehicle make, as the phone shows it. Reserva para quando a VHAL nao
     * informa; antes da 0.3.2 era "OpenAutoLink", o nome do projeto de origem.
     */
    @JvmField val vehicleMake: String = DEFAULT_VEHICLE_MAKE,

    /** Vehicle model; mesma reserva, para o unico carro que este fork atende. */
    @JvmField val vehicleModel: String = DEFAULT_VEHICLE_MODEL,

    /** Vehicle year (e.g. "2024"). */
    @JvmField val vehicleYear: String = "2024",

    /** Driver position: 0=left, 1=right. */
    @JvmField val driverPosition: Int = 0,

    /** Hide clock in AA status bar. */
    @JvmField val hideClock: Boolean = false,

    /** Hide signal strength in AA status bar. */
    @JvmField val hideSignal: Boolean = false,

    /** Hide battery indicator in AA status bar. */
    @JvmField val hideBattery: Boolean = false,

    /**
     * Anunciar o microfone da central. Sem ele no SDR o Android Auto usa o
     * microfone do próprio celular para Assistente e ligações.
     */
    @JvmField val headUnitMicrophone: Boolean = true,

    /** Auto-negotiate video: true = send all resolutions/codecs, false = send only the configured one. */
    @JvmField val autoNegotiate: Boolean = true,

    /** Video codec preference for manual mode: "h264" or "h265". */
    @JvmField val videoCodec: String = "h265",

    /** Raw GAL/PDK version requested from the phone. */
    @JvmField val galVersion: String = "6.0",

    /** Physical pixel density of the AAOS display (from DisplayMetrics.densityDpi). */
    @JvmField val realDensity: Int = 0,

    /** AA stable content insets — tells phone where to keep UI inside. */
    @JvmField val safeAreaTop: Int = 0,
    @JvmField val safeAreaBottom: Int = 0,
    @JvmField val safeAreaLeft: Int = 0,
    @JvmField val safeAreaRight: Int = 0,

    /**
     * Target layout width in dp for per-tier DPI scaling (auto-negotiate mode).
     * When > 0, each resolution tier gets a computed DPI so that
     * screenWidthDp = tierPixelWidth * 160 / dpi ≈ this value.
     * 0 = disabled (use videoDpi uniformly for all tiers).
     */
    @JvmField val targetLayoutWidthDp: Int = 0,

    /** Fuel types from VHAL INFO_FUEL_TYPE (e.g. [10] = ELECTRIC). */
    @JvmField val fuelTypes: IntArray = intArrayOf(),

    /** EV connector types from VHAL INFO_EV_CONNECTOR_TYPE (e.g. [1,5] = J1772+CCS1). */
    @JvmField val evConnectorTypes: IntArray = intArrayOf(),

    /**
     * Distance from driver eye to display surface, in millimetres.
     * Sent in VideoConfiguration.viewing_distance — phones use it to pick
     * text/icon sizes that look correct at the actual seating distance.
     * GM uses 700 mm for typical centre-IP screens. 0 = omit field.
     */
    @JvmField val viewingDistanceMm: Int = 0,

    /**
     * VideoConfiguration.decoder_additional_depth — number of extra decoded
     * frames the head unit can buffer beyond the codec's reorder requirement.
     * GM hard-codes 1; matching keeps phone-side encoder pacing predictable.
     * 0 = omit field.
     */
    @JvmField val decoderAdditionalDepth: Int = 0,

    /**
     * "Mapa no painel do motorista" (experimental): anuncia uma segunda tela de vídeo
     * do tipo DISPLAY_TYPE_CLUSTER no canal 3 (o vídeo principal usa o 2); formato em jni_session.cpp.
     */
    @JvmField var clusterVideo: Boolean = false,

    /**
     * Panel rect in pixels — used by C++ to (a) auto-pick landscape vs.
     * portrait codec tiers when auto-negotiating, and (b) compute per-tier
     * width_margin / height_margin so the inner content rect of the codec
     * frame matches the panel aspect ratio. Renderer (ProjectionScreen)
     * uses the SAME formula on the decoded frame so the inner rect lands
     * on the panel and margin pixels clip off-screen → square pixels.
     * 0 = unknown (auto-margin disabled, falls back to user override).
     */
    @JvmField val panelWidth: Int = 0,
    @JvmField val panelHeight: Int = 0,
) {
    private val galPolicy = GalProtocolPolicy.forVersion(galVersion)

    /** Materialized policy fields consumed directly by JNI; do not re-derive natively. */
    @JvmField val requestedGalMajor: Int = galPolicy.requestedVersion.major
    @JvmField val requestedGalMinor: Int = galPolicy.requestedVersion.minor
    @JvmField val mediaSetupMaxUnacked: Int = galPolicy.maxUnacked
    @JvmField val sendAudioAcks: Boolean = galPolicy.sendAudioAcks
    @JvmField val requireMinimumCompatibleResponse: Boolean = galPolicy.requireMinimumCompatibleResponse
    @JvmField val modernDisplayPolicy: Boolean = galPolicy.modernDisplayPolicy
    @JvmField val singleVideoCodecFamily: Boolean = galPolicy.singleVideoCodecFamily
    @JvmField val useActiveMediaSessionIds: Boolean = galPolicy.useActiveMediaSessionIds
    @JvmField val hevcKeyframeIntervalSeconds: Int = galPolicy.hevcKeyframeIntervalSeconds

    companion object {
        /**
         * Identidade do veiculo quando a VHAL nao informa.
         *
         * Vai para o celular na ServiceDiscoveryResponse e aparece la como o
         * carro conectado. Ate a 0.3.1 a reserva era "OpenAutoLink"/"Direct",
         * o nome do projeto de origem vazando para a tela do usuario.
         */
        const val DEFAULT_VEHICLE_MAKE = "Leapmotor"
        const val DEFAULT_VEHICLE_MODEL = "C10"
    }
}
