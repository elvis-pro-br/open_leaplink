package com.leaplink.app

import android.app.Application
import android.os.Environment
import android.util.Log
import com.leaplink.app.diagnostics.DiagnosticLog
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first

/**
 * Application class that installs a global UncaughtExceptionHandler
 * to capture crash stack traces to a file before the process dies.
 *
 * Crash logs are written to the app's internal files directory:
 *   filesDir/oal-crash.txt (primary)
 *   externalFilesDir/Documents/oal-crash.txt (backup, adb-accessible)
 *
 * On next launch, previous crash logs are loaded into DiagnosticLog
 * so they appear in the diagnostics screen without ADB access.
 */
class OalApplication : Application() {

    companion object {
        private const val CRASH_FILE = "oal-crash.txt"
        private const val NATIVE_CRASH_FILE = "oal-native-crash.txt"
        /** Max crash file size — prevents unbounded growth from crash loops. */
        private const val MAX_CRASH_FILE_SIZE = 64 * 1024L // 64 KB
    }

    override fun onCreate() {
        super.onCreate()
        // Window protection must precede any externally launched CarAppActivity, including VIN checking.
        com.leaplink.app.cluster.ClusterBootstrapWindowProtector.install(this)
        com.leaplink.app.activation.ActivationManager.initialize(this)
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate).launch {
            com.leaplink.app.activation.ActivationManager.state.first { it is com.leaplink.app.activation.ActivationState.Active }
            initializeAuthorizedRuntimes()
        }
    }

    private fun initializeAuthorizedRuntimes() {
        com.leaplink.app.audio.AudioBufferSettings.init(this)
        com.leaplink.app.audio.CarPlayWirelessAudioSettings.init(this)
        com.leaplink.app.audio.AndroidAutoWirelessAudioSettings.init(this)
        com.leaplink.app.audio.CarPlayWiredAudioSettings.init(this)
        com.leaplink.app.audio.AndroidAutoWiredAudioSettings.init(this)
        com.leaplink.app.video.CarPlayVideoSettings.init(this)
        com.leaplink.app.video.ProjectionFrameRate.init(this)
        com.leaplink.app.video.AndroidAutoResolution.init(this)
        // Painel: devolve a prévia se o processo anterior morreu com a área do mapa liberada.
        com.leaplink.app.cluster.panel.PanelMapController.init(this)
        com.leaplink.app.audio.VolumeBoost.init(this)
        loadPreviousCrash()
        loadPreviousNativeCrash()
        installCrashHandler()
        installNativeCrashHandler()
        com.leaplink.app.diagnostics.CallTrace.install(this)
        // Perda, coletas de lixo e buscas de Wi-Fi da projeção no log; decide o balão do Wi-Fi.
        com.leaplink.app.diagnostics.LinkHealthMonitor.start(this)
        // A gravação em arquivo é do processo e sempre ligada: apaga a telemetria anterior e
        // começa aqui, com ou sem a tela de projeção.
        com.leaplink.app.diagnostics.ProcessFileLogging.startAlways(this)
        // Segunda rede de segurança da limpeza da autoatualização. A primeira
        // é o UpdateCleanupReceiver, em MY_PACKAGE_REPLACED; esta cobre o caso
        // que ele não vê: um download que morreu antes de chegar a instalar,
        // deixando o APK no disco sem nunca ter havido substituição de pacote.
        // Barato e idempotente — uma listagem de diretório privado quase
        // sempre vazio. Ver [com.leaplink.app.update.UpdateApkStore].
        runCatching { com.leaplink.app.update.UpdateApkStore.sweep(cacheDir) }
            .onFailure { Log.w("OAL-App", "Installer sweep failed: ${it.message}") }
        // Os celulares pareados com o dongle entram na lista da tela inicial
        // mesmo com ele fora do cabo.
        if (FeatureFlags.PROTOCOL_CARLINKIT) {
            com.leaplink.app.carlinkit.CarlinkitEntry.install(this)
        }
        // One process-owned VHAL source feeds shadow learning and compact capture
        // even when projection has never started. Sessions only borrow its latest
        // state and optional AASDK consumer; they never own its subscriptions.
        val learnedEstimator = com.leaplink.app.data.EvLearnedRateEstimator.getInstance(
            com.leaplink.app.data.AppPreferences.getInstance(this),
        )
        com.leaplink.app.session.SessionManager.installEvLearnedEstimator(learnedEstimator)
        com.leaplink.app.input.ProcessVehicleDataRuntime.initialize(this, learnedEstimator)

        // Passive, process-scope pre-wake diagnostics. This must be initialized
        // after the VHAL observer and before Bluetooth advertising so it can
        // observe (but never cause) the complete pre-ignition sequence.
        com.leaplink.app.wake.PreWakeMonitor.initialize(this)

        // Android Auto Wireless BT advertiser.
        //
        // Must run at PROCESS scope, not session scope: its whole job is to make
        // the phone start a session, so gating it behind an existing session is
        // circular. Publishing the SDP record is cheap (one RFCOMM listener) and
        // idempotent, and the handshake is only answered once credentials have
        // been supplied.
        //
        // Currently opt-in while we validate that gearhead reacts to our record —
        // enable with:
        //   adb shell am broadcast -a com.leaplink.app.DEBUG_AAW_BT \
        //     --es ssid <SSID> --es psk <KEY> --es ip <CAR_IP> --ei port 5277
        // v040: process registration only. A bound WPP session token admits SDP;
        // startup alone neither creates a group nor publishes an AA service.
        if (FeatureFlags.WIRELESS) {
            com.leaplink.app.transport.bluetooth.AaWirelessBtControl.init(this)
        }

        // Create the process-wide MediaSession and publish its token to the
        // MediaBrowserService exactly once, at process start. The GM AAOS
        // cluster media widget binds a MediaController to this token, and
        // MediaBrowserServiceCompat.setSessionToken only accepts a token once
        // per service instance. Creating the session here (process scope) —
        // rather than per-connection in SessionManager — guarantees the token
        // is published once and stays valid across every connect/disconnect,
        // sleep/wake, and phone-identity switch. This is the fix for the
        // "music cluster frozen after switching phones" bug: a per-session
        // MediaSession was being recreated on switch, and its new token could
        // never reach the already-bound cluster.
        try {
            val media = com.leaplink.app.media.OalMediaSessionManager.getInstance(this)
            media.initialize()
            media.getSessionToken()?.let { token ->
                com.leaplink.app.media.OalMediaBrowserService.updateSessionToken(token)
            }
            Log.i("OAL-App", "Process-wide MediaSession initialized and token published")
        } catch (e: Throwable) {
            Log.w("OAL-App", "Failed to initialize MediaSession: ${e.message}")
        }
    }

    /**
     * Load crash report from previous process into DiagnosticLog.
     * Shows as ERROR entries in the diagnostics Logs tab so crashes
     * can be diagnosed without ADB access (critical for in-car AAOS).
     */
    private fun loadPreviousCrash() {
        try {
            // Try internal storage first (always writable), then external
            val crashFile = File(filesDir, CRASH_FILE).takeIf { it.exists() }
                ?: getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
                    ?.let { File(it, CRASH_FILE) }?.takeIf { it.exists() }
                ?: return

            val content = crashFile.readText()
            if (content.isBlank()) return

            DiagnosticLog.e("CRASH", "=== Previous crash report found ===")
            // Split into lines and inject each as a separate log entry
            // so the full stack trace is visible in the diagnostics screen
            for (line in content.lines()) {
                if (line.isNotBlank()) {
                    DiagnosticLog.e("CRASH", line)
                }
            }
            DiagnosticLog.e("CRASH", "=== End of crash report ===")

            Log.i("OAL-App", "Previous crash report loaded into diagnostics (${content.length} chars)")

            // Delete after loading — will be recreated if we crash again
            crashFile.delete()
            // Also clean up the other location
            val other = if (crashFile.parent == filesDir.path) {
                getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)?.let { File(it, CRASH_FILE) }
            } else {
                File(filesDir, CRASH_FILE)
            }
            other?.delete()
        } catch (e: Throwable) {
            Log.w("OAL-App", "Failed to load previous crash: ${e.message}")
        }
    }

    private fun loadPreviousNativeCrash() {
        try {
            val crashFile = File(filesDir, NATIVE_CRASH_FILE).takeIf { it.exists() } ?: return
            val content = crashFile.readText()
            if (content.isBlank()) return

            DiagnosticLog.e("NATIVE-CRASH", "=== Previous NATIVE crash report found ===")
            for (line in content.lines()) {
                if (line.isNotBlank()) {
                    DiagnosticLog.e("NATIVE-CRASH", line)
                }
            }
            DiagnosticLog.e("NATIVE-CRASH", "=== End of native crash report ===")
            Log.i("OAL-App", "Previous native crash report loaded (${content.length} chars)")
            crashFile.delete()
        } catch (e: Throwable) {
            Log.w("OAL-App", "Failed to load previous native crash: ${e.message}")
        }
    }

    private fun installNativeCrashHandler() {
        try {
            com.leaplink.app.transport.aasdk.AasdkNative.nativeInstallCrashHandler(filesDir.absolutePath)
            Log.i("OAL-App", "Native crash handler installed")
        } catch (e: Throwable) {
            Log.w("OAL-App", "Failed to install native crash handler: ${e.message}")
        }
    }

    private fun installCrashHandler() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()

        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                val pw = PrintWriter(sw)
                pw.println("=== LeapLink Crash Report ===")
                pw.println("Time: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())}")
                pw.println("Thread: ${thread.name}")
                pw.println("Android: ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})")
                pw.println("Device: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                    pw.println("SoC: ${android.os.Build.SOC_MANUFACTURER} ${android.os.Build.SOC_MODEL}")
                } else {
                    pw.println("Hardware: ${android.os.Build.HARDWARE}")
                }
                pw.println()
                throwable.printStackTrace(pw)
                pw.flush()

                val report = sw.toString()

                // Log to logcat (visible via adb logcat)
                Log.e("OAL-CRASH", report)

                // Write to app's internal files dir (always writable)
                val internalFile = File(filesDir, CRASH_FILE)
                appendCrashReport(internalFile, report)

                // Also write to external Documents dir (adb-accessible backup)
                val dir = getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
                if (dir != null) {
                    dir.mkdirs()
                    appendCrashReport(File(dir, CRASH_FILE), report)
                }
            } catch (_: Throwable) {
                // Crash handler must not throw
            }

            // Chain to default handler (shows system crash dialog / kills process)
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    /**
     * Append crash report to file, capping total size to prevent unbounded
     * growth from crash loops. If the file would exceed [MAX_CRASH_FILE_SIZE],
     * truncate old content first.
     */
    private fun appendCrashReport(file: File, report: String) {
        try {
            if (file.exists() && file.length() > MAX_CRASH_FILE_SIZE) {
                // Truncate — keep only the new report
                file.writeText(report)
            } else {
                file.appendText("\n$report")
            }
        } catch (_: Throwable) {}
    }
}
