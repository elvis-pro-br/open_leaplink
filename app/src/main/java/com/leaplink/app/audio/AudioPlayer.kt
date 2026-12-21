package com.leaplink.app.audio

import com.leaplink.app.transport.AudioPurpose
import kotlinx.coroutines.flow.StateFlow

/**
 * Audio playback interface — manages 5 pre-allocated AudioTrack slots,
 * one per purpose. Routes incoming audio frames by purpose and coordinates
 * cross-purpose ducking (e.g., duck media during a phone call).
 */
interface AudioPlayer {
    /** Reserve app focus during WCP negotiation without inventing an active track. */
    fun prepareWirelessCarPlayAudio(appAudio: Boolean) {}
    /** Set the next stream's playback policy before startPurpose; test/other sinks may ignore it. */
    fun setBufferedMedia(buffered: Boolean) {}
    /** Explicit WCP-only reserve; other transports keep their existing policy. */
    fun setWirelessCarPlayMedia(targetMs: Int) { setBufferedMedia(true) }
    /** Type 103: fixed 500 ms renderer reserve, 1500 ms cap; large preload stays compressed. */
    fun setMainBufferedCarPlayMedia() { setWirelessCarPlayMedia(500) }
    /** Android Auto sem fio: a mesma reserva limitada do WCP, com o alvo do AA ([AndroidAutoWirelessAudioSettings]). */
    fun setWirelessAndroidAutoMedia(targetMs: Int) { setWirelessCarPlayMedia(targetMs) }
    /** Cabo (CarPlay canal 100 e AA): a mesma reserva limitada, com alvo e acumulador do cabo ([WiredMusicBufferSettings]). */
    fun setBoundedMedia(targetMs: Int, ceilingMs: Int) { setBufferedMedia(true) }
    /**
     * Cabo: a reserva limitada de [setBoundedMedia] marcada como cabo — sem o pulo do atrasado
     * depois de secar (no cabo nada chega "velho": a rajada depois da travada é o próprio som) e
     * com o acumulador de [WiredMusicBufferSettings.MAX_PENDING_MS].
     */
    fun setWiredMedia(targetMs: Int) { setBoundedMedia(targetMs, WiredMusicBufferSettings.MAX_PENDING_MS) }
    /** Apply the saved WCP target at a track boundary without replacing an active stream. */
    fun onWirelessCarPlayTrackChanged(targetMs: Int) {}
    /** Quem decide a prioridade da música da projeção; ver [MediaPriority]. */
    fun setMediaPriority(priority: MediaPriority?) {}
    /** O telefone diz se a música está tocando (NowPlaying do iPhone, estado do Android Auto). */
    fun onPhoneMediaPlaying(playing: Boolean) {}
    val callEchoReference: EchoReference? get() = null
    val stats: StateFlow<AudioStats>

    /** Current phone call lifecycle state (IDLE/RINGING/IN_CALL). */
    val callState: StateFlow<CallState>

    /** Pre-allocate all AudioTrack slots. Call at session start. */
    fun initialize()

    /** Release all AudioTrack resources. Call at session end. */
    fun release()

    /** Route an incoming audio frame to the appropriate purpose slot. */
    fun onAudioFrame(frame: AudioFrame)

    /** Activate a purpose slot (start AudioTrack playback). */
    fun startPurpose(purpose: AudioPurpose, sampleRate: Int, channels: Int)

    /** Deactivate a purpose slot (pause AudioTrack, don't release). */
    fun stopPurpose(purpose: AudioPurpose)

    /** Set volume for a specific purpose (0.0 to 1.0). */
    fun setVolume(purpose: AudioPurpose, volume: Float)
}
