package com.leaplink.app.audio

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.leaplink.app.diagnostics.DiagnosticLog
import com.leaplink.app.transport.AudioPurpose
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Timer
import java.util.TimerTask

/**
 * 5-purpose AudioTrack management — routes incoming audio frames to
 * pre-allocated per-purpose slots with cross-purpose ducking.
 *
 * Both AA session audio (media, navigation, alerts) and BT HFP audio
 * (phone calls, voice assistant) arrive as OAL PCM frames with different
 * purpose values. This class handles both paths uniformly.
 *
 * Default sample rates/channels per protocol spec:
 *   MEDIA:      48000 Hz, Stereo
 *   NAVIGATION: 16000 Hz, Mono
 *   ASSISTANT:  16000 Hz, Mono
 *   PHONE_CALL:  8000 Hz, Mono
 *   ALERT:      24000 Hz, Mono
 *
 * Slot descriptors are created at initialize(); native tracks are opened only
 * when that purpose actually starts, as in DiPlay. The bridge sends
 * audio_start with actual sample_rate/channels before streaming begins,
 * and the slot is recreated only if the format changes.
 */
class AudioPlayerImpl(private val audioManager: AudioManager) : AudioPlayer {
    private var bufferedMedia = true
    private var wirelessCarPlayTargetMs: Int? = null
    private var wirelessCeilingMs = CarPlayWirelessAudioSettings.MAX_PENDING_MS
    /** Música por cabo ([setWiredMedia]); muda só o comportamento depois de secar. */
    private var wiredMedia = false
    override val callEchoReference = EchoReference(8000)

    override fun setBufferedMedia(buffered: Boolean) = configureMediaBuffer(buffered, null)
    override fun setWirelessCarPlayMedia(targetMs: Int) = configureMediaBuffer(true, CarPlayWirelessAudioSettings.sanitize(targetMs))
    override fun setWirelessAndroidAutoMedia(targetMs: Int) = configureMediaBuffer(true,
        AndroidAutoWirelessAudioSettings.sanitize(targetMs), AndroidAutoWirelessAudioSettings.MAX_PENDING_MS)
    override fun setBoundedMedia(targetMs: Int, ceilingMs: Int) =
        configureMediaBuffer(true, targetMs.coerceIn(1, ceilingMs), ceilingMs)
    override fun setWiredMedia(targetMs: Int) = WiredMusicBufferSettings.MAX_PENDING_MS.let { ceiling ->
        configureMediaBuffer(true, targetMs.coerceIn(1, ceiling), ceiling, wired = true)
    }

    override fun onWirelessCarPlayTrackChanged(targetMs: Int) {
        synchronized(slotLifecycleLock) {
            if (wirelessCarPlayTargetMs == null) return
            val target = CarPlayWirelessAudioSettings.sanitize(targetMs)
            wirelessCarPlayTargetMs = target
            slots[AudioPurpose.MEDIA]?.requestWirelessMusicTarget(target)
        }
    }

    private fun configureMediaBuffer(buffered: Boolean, wirelessMs: Int?,
                                     ceilingMs: Int = CarPlayWirelessAudioSettings.MAX_PENDING_MS,
                                     wired: Boolean = false) {
        synchronized(slotLifecycleLock) {
            if (bufferedMedia == buffered && wirelessCarPlayTargetMs == wirelessMs && wirelessCeilingMs == ceilingMs &&
                wiredMedia == wired) return
            val old = slots[AudioPurpose.MEDIA]
            check(old?.isActive != true) { "Cannot replace an active media buffering policy" }
            bufferedMedia = buffered
            wirelessCarPlayTargetMs = wirelessMs
            wirelessCeilingMs = ceilingMs
            wiredMedia = wired
            if (old == null) return
            val format = slotFormats.getValue(AudioPurpose.MEDIA)
            old.release()
            slots[AudioPurpose.MEDIA] = createSlot(AudioPurpose.MEDIA, format.sampleRate, format.channels)
        }
    }

    private fun createSlot(purpose: AudioPurpose, rate: Int, channels: Int): AudioPurposeSlot {
        return AudioPurposeSlot(purpose, rate, channels, bufferedMedia = bufferedMedia,
            echoReference = callEchoReference.takeIf { purpose == AudioPurpose.PHONE_CALL },
            wirelessCarPlayTargetMs = wirelessCarPlayTargetMs.takeIf { purpose == AudioPurpose.MEDIA },
            wirelessCeilingMs = wirelessCeilingMs,
            wiredTransport = wiredMedia && purpose == AudioPurpose.MEDIA)
    }

    companion object {
        private const val TAG = "AudioPlayerImpl"

        /** Stop a purpose after this many ms with no audio frames.
         *  Nav/assistant/alert are bursty — use shorter timeout.
         *  Media can have brief pauses between tracks — use longer timeout. */
        private const val IDLE_TIMEOUT_MEDIA_MS = 5000L
        private const val IDLE_TIMEOUT_OTHER_MS = 2000L

        /** How often to check for idle purposes. */
        private const val IDLE_CHECK_INTERVAL_MS = 2000L

        /** Suppress auto-start for this long after an explicit stopPurpose(). */
        private const val AUTO_START_SUPPRESS_MS = 1000L

        /**
         * Purposes that duck media only while they carry sound, not merely while
         * their stream is open. The iPhone (CarPlay sem fio, 11/10/2026) opens and
         * closes the 101/default stream every 2-6 s with nothing audible; ducking on
         * stream start pumped the music volume up and down all the time.
         */
        private val DUCK_ON_SOUND = setOf(AudioPurpose.NAVIGATION, AudioPurpose.ALERT)

        /** Release the duck after this long without an audible frame. */
        private const val DUCK_RELEASE_SILENCE_MS = 1500L

        /** Peak (16-bit PCM) at or below this counts as silence. ~-54 dBFS. */
        private const val AUDIBLE_PEAK = 64

        /**
         * Música "rolando": o telefone diz que toca e chegou som audível há menos disto.
         * Sem música, a perda de foco segue a regra geral (rádio e mapa do carro).
         */
        private const val MUSIC_LIVE_MS = 3000L

        /** Se o telefone não confirmar a pausa neste tempo, a telemetria avisa. */
        private const val PAUSE_CONFIRM_MS = 4000L

        private const val A2DP_SINK = 11

        /** Default formats per purpose — used until bridge sends audio_start. */
        private val DEFAULT_FORMATS = mapOf(
            AudioPurpose.MEDIA to AudioFormat(48000, 2),
            AudioPurpose.NAVIGATION to AudioFormat(16000, 1),
            AudioPurpose.ASSISTANT to AudioFormat(16000, 1),
            AudioPurpose.PHONE_CALL to AudioFormat(8000, 1),
            AudioPurpose.ALERT to AudioFormat(24000, 1)
        )
    }

    private data class AudioFormat(val sampleRate: Int, val channels: Int)

    private val slots = mutableMapOf<AudioPurpose, AudioPurposeSlot>()
    private val slotFormats = mutableMapOf<AudioPurpose, AudioFormat>()
    private val pcmConverters = mutableMapOf<AudioPurpose, PcmRateConverter>()
    private val failedStarts = mutableSetOf<AudioPurpose>()
    private val slotLifecycleLock = Any()
    private val focusManager = AudioFocusManager(audioManager)
    private val focusPurposes = mutableSetOf<AudioPurpose>()
    private var wirelessRouteFocus = false
    private val focusHandler = Handler(Looper.getMainLooper())
    @Volatile private var mediaPriority: MediaPriority? = null
    /** O que o telefone disse por último: a música está tocando. */
    @Volatile private var phonePlaying = false
    /** Último som audível da música (elapsedRealtime), para saber se ela está rolando. */
    @Volatile private var lastAudibleMediaAt = 0L
    /** Quando a música do telefone pausou porque outra fonte do carro entrou; 0 = não cedeu. */
    @Volatile private var yieldedAt = 0L
    /** Depois de ceder, o telefone já confirmou a pausa: um play dele agora é do usuário. */
    @Volatile private var yieldPauseSeen = false

    override fun setMediaPriority(priority: MediaPriority?) {
        mediaPriority = priority
    }

    override fun onPhoneMediaPlaying(playing: Boolean) {
        val was = phonePlaying
        phonePlaying = playing
        if (playing == was || yieldedAt == 0L) return
        if (!playing) {
            if (!yieldPauseSeen) {
                yieldPauseSeen = true
                DiagnosticLog.i("audio", "Prioridade: telefone confirmou a pausa em " +
                    "${SystemClock.elapsedRealtime() - yieldedAt}ms")
            }
            return
        }
        if (yieldPauseSeen) focusHandler.post(::reclaimAfterUserPlay)
    }

    /** O usuário deu play na projeção depois de ceder: o foco volta e a outra fonte pausa. */
    private fun reclaimAfterUserPlay() {
        synchronized(slotLifecycleLock) {
            if (!initialized || yieldedAt == 0L) return
            val after = SystemClock.elapsedRealtime() - yieldedAt
            yieldedAt = 0L
            yieldPauseSeen = false
            DiagnosticLog.i("audio", "Prioridade: usuário deu play ${after}ms depois de ceder; " +
                "pedindo o som de volta: ${focusSnapshot()}")
            slots[AudioPurpose.MEDIA]?.takeIf { !it.isActive && it.isPausedByFocus }?.resume()
            focusManager.releaseFocus()
            refreshFocus()
        }
    }

    override fun prepareWirelessCarPlayAudio(appAudio: Boolean) {
        synchronized(slotLifecycleLock) {
            if (wirelessRouteFocus == appAudio) return
            wirelessRouteFocus = appAudio
            refreshFocus()
            Log.i(TAG, "WCP focus preparation appAudio=$appAudio playback_unconfirmed=true")
        }
    }
    val coordinator = AudioPurposeCoordinator()
    private var idleCheckTimer: Timer? = null

    /** Tracks when each purpose was explicitly stopped via stopPurpose().
     *  Auto-start is suppressed for AUTO_START_SUPPRESS_MS after an explicit stop
     *  to prevent straggler audio frames (arriving on a different TCP channel
     *  after the audio_stop control message) from immediately reactivating. */
    private val explicitStopTimes = mutableMapOf<AudioPurpose, Long>()

    /** [DUCK_ON_SOUND] purposes currently registered with the coordinator, and when each last sounded. */
    private val soundDucks = mutableMapOf<AudioPurpose, Long>()

    private val _stats = MutableStateFlow(AudioStats())
    override val stats: StateFlow<AudioStats> = _stats.asStateFlow()

    override val callState: StateFlow<CallState> = coordinator.callState

    private var initialized = false

    override fun initialize() {
        synchronized(slotLifecycleLock) {
            if (initialized) return@synchronized

            // Keep descriptors only; unused default formats must not block projection.
            for (purpose in AudioPurpose.entries) {
                val fmt = DEFAULT_FORMATS[purpose] ?: AudioFormat(48000, 2)
                val slot = createSlot(purpose, fmt.sampleRate, fmt.channels)
                slots[purpose] = slot
                slotFormats[purpose] = fmt
            }

            initialized = true
            Log.i(TAG, "Audio player initialized with ${slots.size} purpose slots")
            DiagnosticLog.i("audio", "AudioPlayer initialized with ${slots.size} purpose slots")
            startIdleChecker()
            updateStats()
        }
    }

    override fun release() {
        synchronized(slotLifecycleLock) {
            if (!initialized) return@synchronized

            stopIdleChecker()
            AudioStreamFormats.clear()
            for ((_, slot) in slots) {
                slot.release()
            }
            slots.clear()
            slotFormats.clear()
            pcmConverters.clear()
            failedStarts.clear()
            explicitStopTimes.clear()
            soundDucks.clear()
            focusPurposes.clear()
            wirelessRouteFocus = false
            focusHandler.removeCallbacksAndMessages(null)
            yieldedAt = 0L
            yieldPauseSeen = false
            phonePlaying = false
            lastAudibleMediaAt = 0L
            focusManager.releaseFocus()
            coordinator.reset()
            initialized = false

            Log.i(TAG, "Audio player released")
            _stats.value = AudioStats()
        }
    }

    private var audioFrameCount = 0L
    private var audioBytesReceived = 0L
    private var lastAudioLogTime = 0L

    override fun onAudioFrame(frame: AudioFrame) {
        if (!frame.isPlayback) return

        synchronized(slotLifecycleLock) {
            val slot = resolvePlaybackSlot(frame) ?: return@synchronized
            if (frame.purpose == AudioPurpose.MEDIA) {
                val nowMs = SystemClock.elapsedRealtime()
                if (nowMs - lastAudibleMediaAt > 500 && isAudible(frame.data)) lastAudibleMediaAt = nowMs
            }

            audioFrameCount++
            audioBytesReceived += frame.data.size
            val now = System.currentTimeMillis()
            if (now - lastAudioLogTime >= 2000) {
                val ringBuf = slot.ringBufferAvailable
                val ringCap = slot.ringBufferCapacity
                val fillPct = if (ringCap > 0) (ringBuf * 100 / ringCap) else 0
                Log.i(TAG, "audio: frames=$audioFrameCount bytes=$audioBytesReceived " +
                        "thisFrame=${frame.data.size}B ring=$ringBuf/$ringCap (${fillPct}%) " +
                        "written=${slot.framesWritten.get()} pending=${slot.pendingAudioBytes} " +
                        "staleDropped=${slot.staleAudioBytesDropped} underruns=${slot.underrunCount.get()}")
                // Detailed per-slot diagnostics for remote viewing
                val slotSnapshot = slots.toMap()
                for ((p, s) in slotSnapshot) {
                    if (!s.isActive && s.totalWriteCalls == 0L) continue
                    DiagnosticLog.d("audio", "slot=$p active=${s.isActive} " +
                            "writes=${s.totalWriteCalls} written=${s.framesWritten.get()} " +
                            "maxWriteMs=${s.maxWriteMs} slowWrites=${s.slowWriteCount} " +
                            "maxGapMs=${s.maxGapMs} hwUnderruns=${s.hwUnderrunCount}")
                }
                lastAudioLogTime = now
            }

            if (frame.isAac) {
                if (pcmConverters.containsKey(frame.purpose)) {
                    failedStarts.add(frame.purpose)
                    DiagnosticLog.w("audio", "AAC rejected on PCM fallback purpose=${frame.purpose}")
                    return@synchronized
                }
                slot.feedAac(frame.data)
            } else {
                if (frame.purpose in DUCK_ON_SOUND) trackSoundDuck(frame.purpose, frame.data, now)
                slot.feedPcm(pcmConverters[frame.purpose]?.convert(frame.data) ?: frame.data)
            }
        }
    }

    private fun resolvePlaybackSlot(frame: AudioFrame): AudioPurposeSlot? =
        synchronized(slotLifecycleLock) {
            if (frame.purpose in failedStarts) return@synchronized null
            var slot = slots[frame.purpose]
            if (slot == null) {
                Log.w(TAG, "No slot for purpose ${frame.purpose}")
                DiagnosticLog.w("audio", "No slot for purpose ${frame.purpose}")
                return@synchronized null
            }
            if (slot.isPausedByFocus) return@synchronized null

            // Auto-start can race the lifecycle flow. Keep the post-Stop
            // suppression check and the start/replacement in this same owner
            // critical section so a stale frame cannot undo a newer Stop.
            if (!slot.isActive) {
                val suppressUntil = explicitStopTimes[frame.purpose] ?: 0L
                if (System.currentTimeMillis() - suppressUntil < AUTO_START_SUPPRESS_MS) {
                    return@synchronized null
                }
                Log.i(
                    TAG,
                    "Auto-starting ${frame.purpose} from audio frame: " +
                        "${frame.sampleRate}Hz ${frame.channels}ch",
                )
                startPurpose(frame.purpose, frame.sampleRate, frame.channels)
                slot = slots[frame.purpose] ?: return@synchronized null
            }
            slot
        }

    override fun startPurpose(purpose: AudioPurpose, sampleRate: Int, channels: Int) {
        synchronized(slotLifecycleLock) {
            val existingSlot = slots[purpose]
            val requestedFmt = AudioFormat(sampleRate, channels)
            explicitStopTimes.remove(purpose)  // clear suppression on explicit start
            failedStarts.remove(purpose)

            // Check if format changed from what the slot was created with — recreate if so
            if (existingSlot != null) {
                val currentFmt = slotFormats[purpose]
                if (currentFmt != requestedFmt && !existingSlot.isActive) {
                    Log.i(TAG, "Recreating $purpose slot: ${sampleRate}Hz ${channels}ch")
                    existingSlot.release()
                    val newSlot = createSlot(purpose, sampleRate, channels)
                    slots[purpose] = newSlot
                    slotFormats[purpose] = requestedFmt
                }
            }

            var slot = slots[purpose] ?: return@synchronized
            if (pcmConverters.containsKey(purpose) && !slot.isActive) {
                slot.release()
                slot = createSlot(purpose, sampleRate, channels)
                slots[purpose] = slot
                pcmConverters.remove(purpose)
            }
            try {
                slot.start()
            } catch (error: IllegalArgumentException) {
                // Some automotive HALs reject 8 kHz stereo (observed 101/default).
                // Retry once using PCM16 at 48 kHz, with a real rate conversion.
                slot.release()
                if (sampleRate !in 8000 until 48000 || channels !in 1..2) {
                    failedStarts.add(purpose)
                    // Não propaga: no carro (16/10 10:51) o serviço de áudio da central
                    // tinha caído, o AudioTrack não abria e a exceção derrubava o app.
                    DiagnosticLog.w("audio", "Audio start failed: purpose=$purpose rate=$sampleRate " +
                        "channels=$channels reason=${error.message?.take(120)}")
                    return@synchronized
                }
                val fallback = createSlot(purpose, 48000, channels)
                try {
                    fallback.start()
                } catch (fallbackError: Exception) {
                    fallback.release()
                    failedStarts.add(purpose)
                    DiagnosticLog.w("audio", "Audio start failed: purpose=$purpose rate=48000 " +
                        "channels=$channels reason=${fallbackError.message?.take(120)}")
                    return@synchronized
                }
                slots[purpose] = fallback
                pcmConverters[purpose] = PcmRateConverter(sampleRate, 48000, channels)
                DiagnosticLog.w("audio", "Audio native format fallback: purpose=$purpose inputRate=$sampleRate outputRate=48000 channels=$channels reason=${error.message?.take(120)}")
            } catch (error: RuntimeException) {
                // AudioTrack sem serviço de áudio (UnsupportedOperation, IllegalState).
                slot.release()
                failedStarts.add(purpose)
                DiagnosticLog.w("audio", "Audio start failed: purpose=$purpose rate=$sampleRate " +
                    "channels=$channels failure=${error.javaClass.simpleName} reason=${error.message?.take(120)}")
                return@synchronized
            }

            // Replace the negotiation-only request once actual audio arrives.
            // This also recovers a focus loss during Wi-Fi handoff, without a
            // timer repeatedly stealing focus from other car sources.
            if (wirelessRouteFocus) {
                wirelessRouteFocus = false
                focusManager.releaseFocus()
            }
            focusPurposes.add(purpose)
            refreshFocus()

            // Notify coordinator and apply volume ducking. Sound-ducked purposes
            // register on their first audible frame instead ([trackSoundDuck]).
            if (purpose !in DUCK_ON_SOUND) {
                applyVolumeActions(coordinator.onPurposeStarted(purpose))
            }

            Log.i(TAG, "Started $purpose: ${sampleRate}Hz ${channels}ch (call=${coordinator.callState.value})")
            DiagnosticLog.i("audio", "AudioTrack started: purpose=$purpose, rate=${sampleRate}, ch=$channels")
            AudioStreamFormats.started(purpose, sampleRate, channels)
            updateStats()
        }
    }

    override fun stopPurpose(purpose: AudioPurpose) {
        synchronized(slotLifecycleLock) {
            val slot = slots[purpose] ?: return@synchronized
            slot.stop()
            if (pcmConverters.remove(purpose) != null) {
                slot.release()
                val format = slotFormats.getValue(purpose)
                slots[purpose] = createSlot(purpose, format.sampleRate, format.channels)
            }
            failedStarts.remove(purpose)
            explicitStopTimes[purpose] = System.currentTimeMillis()

            focusPurposes.remove(purpose)
            refreshFocus()

            // Notify coordinator and restore volumes
            soundDucks.remove(purpose)
            val actions = coordinator.onPurposeStopped(purpose)
            applyVolumeActions(actions)

            Log.i(TAG, "Stopped $purpose (call=${coordinator.callState.value})")
            DiagnosticLog.i("audio", "AudioTrack stopped: purpose=$purpose")
            updateStats()
        }
    }

    override fun setVolume(purpose: AudioPurpose, volume: Float) {
        synchronized(slotLifecycleLock) { slots[purpose] }?.setVolume(volume)
    }

    /**
     * Duck media while a [DUCK_ON_SOUND] purpose is audible; release it after
     * [DUCK_RELEASE_SILENCE_MS] of silence. Caller holds [slotLifecycleLock].
     */
    private fun trackSoundDuck(purpose: AudioPurpose, pcm: ByteArray, nowMs: Long) {
        if (isAudible(pcm)) {
            if (soundDucks.put(purpose, nowMs) == null) {
                applyVolumeActions(coordinator.onPurposeStarted(purpose))
                DiagnosticLog.i("audio", "Duck on sound: purpose=$purpose")
            }
        } else {
            val lastSound = soundDucks[purpose] ?: return
            if (nowMs - lastSound >= DUCK_RELEASE_SILENCE_MS) {
                soundDucks.remove(purpose)
                applyVolumeActions(coordinator.onPurposeStopped(purpose))
                DiagnosticLog.i("audio", "Duck released after silence: purpose=$purpose")
            }
        }
    }

    private fun isAudible(pcm: ByteArray): Boolean {
        var i = 0
        while (i + 1 < pcm.size) {
            val sample = (pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)
            if (sample > AUDIBLE_PEAK || sample < -AUDIBLE_PEAK) return true
            i += 2
        }
        return false
    }

    /**
     * Apply a batch of volume actions from the coordinator.
     * Sets each active purpose's AudioTrack volume.
     */
    private fun applyVolumeActions(actions: List<VolumeAction>) {
        for (action in actions) {
            val slot = synchronized(slotLifecycleLock) { slots[action.purpose] } ?: continue
            slot.setVolume(action.volume)
            if (action.volume < AudioPurposeCoordinator.NORMAL_VOLUME) {
                Log.d(TAG, "Ducked ${action.purpose} to ${action.volume}")
            }
        }
    }

    private fun refreshFocus() {
        val desired = focusPurposes.toSet() + if (wirelessRouteFocus) setOf(AudioPurpose.MEDIA) else emptySet()
        focusManager.updatePurposes(desired) { change ->
            when (change) {
                AudioManager.AUDIOFOCUS_GAIN -> resumeAllPaused()
                // As in DiPlay, transient focus loss mutes music while conversation
                // and guidance retain their independently routed tracks.
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> synchronized(slotLifecycleLock) {
                    slots[AudioPurpose.MEDIA]?.pause()
                    updateStats()
                }
                AudioManager.AUDIOFOCUS_LOSS -> onPermanentFocusLoss()
            }
        }
    }

    /**
     * Outra fonte levou o foco de vez (música Bluetooth, rádio). Com a [MediaPriority]
     * valendo e a música rolando, a música do telefone pausa e espera o play do usuário;
     * senão, a regra geral: a mídia da projeção pausa.
     */
    private fun onPermanentFocusLoss() {
        synchronized(slotLifecycleLock) {
            val priority = mediaPriority
            val now = SystemClock.elapsedRealtime()
            val silentMs = if (lastAudibleMediaAt == 0L) -1L else now - lastAudibleMediaAt
            val musicLive = phonePlaying && silentMs in 0..MUSIC_LIVE_MS
            val applies = priority != null && runCatching { priority.applies() }.getOrDefault(false)
            val where = priority?.let { runCatching { it.describe() }.getOrNull() } ?: "sem regra"
            slots[AudioPurpose.MEDIA]?.pause()
            if (priority != null && applies && musicLive) {
                yieldedAt = now
                yieldPauseSeen = false
                val sent = runCatching { priority.pausePhone() }.getOrDefault(false)
                DiagnosticLog.w("audio", "Prioridade: outra fonte entrou; música da projeção pausada no " +
                    "telefone (enviado=$sent) até o usuário dar play: $where ${focusSnapshot()}")
                focusHandler.postDelayed({
                    if (yieldedAt == now && !yieldPauseSeen) {
                        DiagnosticLog.w("audio", "Prioridade: telefone não confirmou a pausa em " +
                            "${PAUSE_CONFIRM_MS}ms; um play não devolve o som: ${focusSnapshot()}")
                    }
                }, PAUSE_CONFIRM_MS)
            } else {
                DiagnosticLog.i("audio", "Perda definitiva de foco, regra geral (regra=$applies " +
                    "tocando=$phonePlaying silêncioMs=$silentMs): $where ${focusSnapshot()}")
            }
            updateStats()
        }
    }

    /** Quem toca no carro agora, se o A2DP de algum telefone está ligado e o estado da mídia. */
    @SuppressLint("MissingPermission")
    private fun focusSnapshot(): String {
        val playing = runCatching {
            audioManager.activePlaybackConfigurations.joinToString(",") { config ->
                "uso=${config.audioAttributes.usage}"
            }.ifEmpty { "-" }
        }.getOrElse { "indisponível=${it.javaClass.simpleName}" }
        @Suppress("DEPRECATION")
        val a2dp = runCatching { BluetoothAdapter.getDefaultAdapter()?.getProfileConnectionState(A2DP_SINK) }
            .getOrNull()
        val media = slots[AudioPurpose.MEDIA]
        return "tocando=[$playing] a2dpSink=${a2dp ?: "?"} mídiaAtiva=${media?.isActive} " +
            "mídiaPausada=${media?.isPausedByFocus} telefoneTocando=$phonePlaying propósitos=$focusPurposes"
    }

    /**
     * Pause all active slots on external audio focus loss and retire any
     * pending PCM so old speech/music cannot resume after focus returns.
     */
    private fun pauseAllActive() {
        synchronized(slotLifecycleLock) {
            for ((purpose, slot) in slots) {
                if (slot.isActive) {
                    slot.pause()
                    Log.d(TAG, "Paused $purpose (focus loss)")
                }
            }
            updateStats()
        }
    }

    /**
     * Resume all previously-active slots on external audio focus regain.
     * Slots that were explicitly stopped (not paused) won't resume.
     */
    private fun resumeAllPaused() {
        synchronized(slotLifecycleLock) {
            for ((purpose, slot) in slots) {
                if (!slot.isActive && slot.isPausedByFocus) {
                    slot.resume()
                    if (slot.isActive) {
                        Log.d(TAG, "Resumed $purpose (focus regain)")
                    }
                }
            }
            // Re-apply coordinator volumes after resuming
            val actions = AudioPurpose.entries
                .filter { slots[it]?.isActive == true }
                .filter { it !in DUCK_ON_SOUND || it in soundDucks }
                .flatMap { purpose -> coordinator.onPurposeStarted(purpose) }
            applyVolumeActions(actions)
            updateStats()
        }
    }

    private fun updateStats() {
        synchronized(slotLifecycleLock) {
            val active = slots.filter { it.value.isActive }.keys
            val underruns = slots.mapValues { it.value.underrunCount.get() }
                .filter { it.value > 0 }

            // Log new underruns since last stats update
            val prevUnderruns = _stats.value.underruns
            for ((purpose, count) in underruns) {
                val prev = prevUnderruns[purpose] ?: 0L
                if (count > prev) {
                    DiagnosticLog.w("audio", "Underrun on $purpose: $count total (+${count - prev})")
                }
            }

            val written = slots.mapValues { it.value.framesWritten.get() }
                .filter { it.value > 0 }

            val maxWrite = slots.filter { it.value.totalWriteCalls > 0 }
                .mapValues { it.value.maxWriteMs }
            val slowW = slots.filter { it.value.slowWriteCount > 0 }
                .mapValues { it.value.slowWriteCount }
            val maxGap = slots.filter { it.value.totalWriteCalls > 0 }
                .mapValues { it.value.maxGapMs }
            val hwUr = slots.filter { it.value.hwUnderrunCount > 0 }
                .mapValues { it.value.hwUnderrunCount }

            _stats.value = AudioStats(
                activePurposes = active,
                underruns = underruns,
                framesWritten = written,
                maxWriteMs = maxWrite,
                slowWrites = slowW,
                maxGapMs = maxGap,
                hwUnderruns = hwUr,
            )
        }
    }

    private fun startIdleChecker() {
        idleCheckTimer = Timer("audio-idle-check", true).apply {
            scheduleAtFixedRate(object : TimerTask() {
                override fun run() {
                    checkIdlePurposes()
                }
            }, IDLE_CHECK_INTERVAL_MS, IDLE_CHECK_INTERVAL_MS)
        }
    }

    private fun stopIdleChecker() {
        idleCheckTimer?.cancel()
        idleCheckTimer = null
    }

    private fun checkIdlePurposes() {
        synchronized(slotLifecycleLock) {
            var changed = false
            for ((purpose, slot) in slots) {
                if (!slot.isActive) continue
                val idle = slot.idleMs()
                val timeout = if (purpose == AudioPurpose.MEDIA) IDLE_TIMEOUT_MEDIA_MS else IDLE_TIMEOUT_OTHER_MS
                if (idle >= timeout) {
                    slot.stop()
                    focusPurposes.remove(purpose)
                    refreshFocus()
                    soundDucks.remove(purpose)
                    applyVolumeActions(coordinator.onPurposeStopped(purpose))
                    Log.i(TAG, "Auto-stopped idle $purpose (idle ${idle}ms)")
                    DiagnosticLog.i("audio", "Auto-stopped idle $purpose (${idle}ms)")
                    changed = true
                }
            }
            if (changed) {
                updateStats()
            }
        }
    }
}
