package com.leaplink.app.media

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Base64
import android.util.Log
import com.leaplink.app.R
import com.leaplink.app.diagnostics.OalLog
import kotlinx.coroutines.flow.MutableStateFlow // REVERSIVEL(cartao-navegacao-painel)
import kotlinx.coroutines.flow.StateFlow // REVERSIVEL(cartao-navegacao-painel)
import kotlinx.coroutines.flow.asStateFlow // REVERSIVEL(cartao-navegacao-painel)

/**
 * Manages a MediaSession that publishes now-playing metadata from the bridge
 * to AAOS system UI, cluster widgets, and steering wheel controls.
 *
 * **Process-scoped singleton.** The MediaSession is created exactly once per
 * process and lives for the whole process lifetime — see [getInstance]. This
 * is deliberate: GM's AAOS cluster media widget binds a `MediaController` to
 * the token published via [OalMediaBrowserService], and that framework
 * (`MediaBrowserServiceCompat.setSessionToken`) only accepts a token **once**
 * per service instance (it throws `IllegalStateException` on any later call —
 * verified in GM's decompiled `com.gm.rhmi`). If we destroyed and recreated
 * the MediaSession on a session boundary (e.g. a phone-identity switch across
 * a car sleep/wake), the new token could never be published, and the cluster
 * would stay bound to the dead session — the "music cluster frozen after
 * switching phones" bug. Keeping one session for the process lifetime means
 * the token is published once and stays valid forever; session boundaries
 * push new metadata/playback state via [updateMetadata] / [updatePlaybackState]
 * or clear the tile via [resetToIdle]. The token stays alive while inactive;
 * [setProjectionActive] only enables media-button priority during projection.
 *
 * Thread safety: all public methods may be called from coroutine dispatchers.
 * MediaSession is guarded by [sessionLock].
 */
class OalMediaSessionManager private constructor(private val context: Context) {

    companion object {
        private const val TAG = "OalMediaSession"
        /** Max album art dimension — keeps Binder IPC under transaction limit. */
        private const val MAX_ART_SIZE = 320

        @Volatile
        private var instance: OalMediaSessionManager? = null

        /**
         * Process-wide singleton. Always uses the application context so the
         * long-lived MediaSession never holds an Activity reference. Safe to
         * call from any thread; construction is double-checked-locked.
         */
        fun getInstance(context: Context): OalMediaSessionManager {
            return instance ?: synchronized(this) {
                instance ?: OalMediaSessionManager(context.applicationContext).also { instance = it }
            }
        }

        fun instanceOrNull(): OalMediaSessionManager? = instance
    }

    private var mediaSession: MediaSessionCompat? = null
    private val sessionLock = Any()

    // Dedup: avoid redundant pushes to MediaSession
    private var lastPushedPlaying: Boolean? = null
    private var lastPushedState = PlaybackStateCompat.STATE_NONE
    private var lastPushedPosition = 0L

    // Album art cache: avoid redundant BitmapFactory decodes
    private var cachedArtHash = 0
    private var cachedBitmap: android.graphics.Bitmap? = null
    /** O link da capa em [cachedBitmap], servido por [AlbumArtProvider]. */
    private var cachedArtUri: String? = null

    // Media control callback for routing GM's native MediaSession controls to AA.
    @Volatile
    var mediaControlCallback: MediaControlCallback? = null
    @Volatile var hardwareKeyCallback: ((android.view.KeyEvent) -> Boolean)? = null
    @Volatile var projectionInputActive: () -> Boolean = { false }

    interface MediaControlCallback {
        fun onCommand(command: GmMediaControlPolicy.Command)
    }

    /**
     * Nome e estado mostrados no cartão de mídia do SmartDock, a barra
     * inferior da LeapOS. Resolvidos uma vez: o cartão é redesenhado a cada
     * troca de faixa e não vale ir ao resources toda vez.
     */
    private val idleTitle: String by lazy { context.getString(R.string.media_idle_title) }
    private val idleSubtitle: String by lazy { context.getString(R.string.media_idle_subtitle) }

    fun initialize() {
        synchronized(sessionLock) {
            if (mediaSession != null) return

            mediaSession = MediaSessionCompat(context, "LeapLinkMedia").apply {
                // A native media key must not restart our inactive projection session.
                setMediaButtonReceiver(null)
                val session = this
                /** Quem pediu o comando, para o log: o volante chega por onMediaButtonEvent. */
                fun caller(): String = runCatching { session.currentControllerInfo?.packageName }
                    .getOrNull() ?: "?"
                setCallback(object : MediaSessionCompat.Callback() {
                    override fun onPlay() {
                        OalLog.i(TAG, "MediaSession onPlay caller=${caller()}")
                        if (projectionInputActive()) mediaControlCallback?.onCommand(GmMediaControlPolicy.Command.PLAY)
                    }

                    override fun onPause() {
                        OalLog.i(TAG, "MediaSession onPause caller=${caller()}")
                        if (projectionInputActive()) mediaControlCallback?.onCommand(GmMediaControlPolicy.Command.PAUSE)
                    }

                    override fun onStop() {
                        // Não vira pausa no celular. A LeapOS manda STOP sozinha de 0,5 a 2 s
                        // depois que a sessão nova pega o foco de áudio, e a música parava
                        // sem ninguém tocar em nada (João Victor, 22 e 24/10). Volante e
                        // cartão de mídia pausam por onPause/onMediaButtonEvent.
                        OalLog.i(TAG, "MediaSession onStop ignored caller=${caller()} projecting=${projectionInputActive()}")
                    }

                    override fun onSkipToNext() {
                        if (projectionInputActive()) mediaControlCallback?.onCommand(GmMediaControlPolicy.Command.NEXT)
                    }

                    override fun onSkipToPrevious() {
                        if (projectionInputActive()) mediaControlCallback?.onCommand(GmMediaControlPolicy.Command.PREVIOUS)
                    }

                    override fun onMediaButtonEvent(mediaButtonEvent: android.content.Intent): Boolean {
                        val ke = mediaButtonEvent.getParcelableExtra<android.view.KeyEvent>(android.content.Intent.EXTRA_KEY_EVENT)
                        Log.i(TAG, "onMediaButtonEvent: keycode=${ke?.keyCode} (${ke?.let { android.view.KeyEvent.keyCodeToString(it.keyCode) }}) action=${ke?.action}")
                        com.leaplink.app.diagnostics.DiagnosticLog.i(
                            "input",
                            "MediaSession.onMediaButtonEvent: keycode=${ke?.keyCode} (${ke?.let { android.view.KeyEvent.keyCodeToString(it.keyCode) }}) action=${ke?.action}"
                        )
                        val projecting = projectionInputActive()
                        if (ke != null && com.leaplink.app.input.KeyCaptureBus.handle(ke, consume = projecting)) return true
                        if (!projecting) return false
                        if (ke != null && hardwareKeyCallback?.invoke(ke) == true) return true
                        return super.onMediaButtonEvent(mediaButtonEvent)
                    }

                    override fun onCommand(command: String, extras: android.os.Bundle?, cb: android.os.ResultReceiver?) {
                        Log.i(TAG, "onCommand: $command")
                        com.leaplink.app.diagnostics.DiagnosticLog.i("input", "MediaSession.onCommand: $command")
                        super.onCommand(command, extras, cb)
                    }
                })

                setPlaybackState(buildPlaybackState(PlaybackStateCompat.STATE_NONE, 0))

                setMetadata(
                    MediaMetadataCompat.Builder()
                        .putString(MediaMetadataCompat.METADATA_KEY_TITLE, idleTitle)
                        .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, idleSubtitle)
                        .build()
                )

                isActive = projectionInputActive()
            }
            Log.i(TAG, "MediaSession initialized")
        }
        PanelNavigation.start(context, this) // REVERSIVEL(cartao-navegacao-painel)
    }

    /** Preserve the process token but release Android's media-button priority outside projection. */
    fun setProjectionActive(active: Boolean) {
        synchronized(sessionLock) {
            mediaSession?.isActive = active && projectionInputActive()
            mediaSession?.setPlaybackState(buildPlaybackState(lastPushedState, lastPushedPosition))
        }
    }

    fun release() {
        synchronized(sessionLock) {
            mediaSession?.let {
                it.isActive = false
                it.release()
            }
            mediaSession = null
            mediaControlCallback = null
            hardwareKeyCallback = null
            projectionInputActive = { false }
            cachedArtHash = 0
            cachedBitmap = null
            cachedArtUri = null
            lastPushedPlaying = null
            lastPushedState = PlaybackStateCompat.STATE_NONE
            lastPushedPosition = 0L
            forgetNavigationCard() // REVERSIVEL(cartao-navegacao-painel)
            com.leaplink.app.cluster.panel.PanelNowPlaying.clear()
            AlbumArtProvider.clear(context)
            Log.i(TAG, "MediaSession released")
        }
        instance = null
    }

    /**
     * Reset the now-playing tile to an idle "Not connected" state **without**
     * destroying the MediaSession or invalidating its token. Called on session
     * teardown (e.g. [com.leaplink.app.session.SessionManager.stop]) so the
     * cluster doesn't keep showing the previous phone's track, while the token
     * stays valid for the next session — see the class kdoc for why the session
     * must outlive individual connections.
     */
    fun resetToIdle() {
        synchronized(sessionLock) {
            val session = mediaSession ?: return
            session.isActive = false
            cachedArtHash = 0
            cachedBitmap = null
            cachedArtUri = null
            lastPanelTrace = null
            lastMetadataShown = null
            lastPushedPlaying = false
            lastPushedState = PlaybackStateCompat.STATE_NONE
            lastPushedPosition = 0L
            forgetNavigationCard() // REVERSIVEL(cartao-navegacao-painel)
            com.leaplink.app.cluster.panel.PanelNowPlaying.clear()
            session.setMetadata(
                MediaMetadataCompat.Builder()
                    .putString(MediaMetadataCompat.METADATA_KEY_TITLE, idleTitle)
                    .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, idleSubtitle)
                    .build()
            )
            session.setPlaybackState(buildPlaybackState(PlaybackStateCompat.STATE_NONE, 0))
            AlbumArtProvider.clear(context)
            Log.i(TAG, "MediaSession reset to idle")
        }
    }

    fun getSessionToken(): MediaSessionCompat.Token? = mediaSession?.sessionToken

    /**
     * Update now-playing metadata from bridge media_metadata control message.
     *
     * A capa vem em [albumArtBase64] (Android Auto, Carlinkit) ou em [albumArtBytes]
     * (CarPlay direto). Sem nenhuma das duas, [keepPreviousArt] decide se a capa
     * anterior fica (uma atualização só de reprodução) ou sai (a música nova não tem).
     */
    fun updateMetadata(
        title: String?,
        artist: String?,
        album: String?,
        durationMs: Long?,
        albumArtBase64: String?,
        albumArtBytes: ByteArray? = null,
        keepPreviousArt: Boolean = true,
        /** Quem mandou ("aa", "carplay", "carlinkit"), só para o log do painel. */
        source: String = "?",
    ) {
        synchronized(sessionLock) {
            val session = mediaSession ?: return

            val builder = MediaMetadataCompat.Builder()
                .putString(
                    MediaMetadataCompat.METADATA_KEY_TITLE,
                    // Sem título, um espaço: "Faixa desconhecida" no painel parecia erro.
                    title ?: " ",
                )
                .putString(
                    MediaMetadataCompat.METADATA_KEY_ARTIST,
                    // Sem artista, um espaço, como o título: "Artista desconhecido" parecia erro.
                    artist ?: " ",
                )
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, album ?: "")
                .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, idleTitle)

            if (durationMs != null && durationMs > 0) {
                builder.putLong(MediaMetadataCompat.METADATA_KEY_DURATION, durationMs)
            }

            val hash = albumArtBase64?.hashCode() ?: albumArtBytes?.contentHashCode()
            if (hash != null) {
                if (hash != cachedArtHash || cachedBitmap == null) {
                    val decoded = try {
                        val bytes = albumArtBytes ?: Base64.decode(albumArtBase64, Base64.DEFAULT)
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let(::scaledForBinder)
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to decode album art: ${e.message}")
                        null
                    }
                    cachedArtHash = if (decoded != null) hash else 0
                    cachedBitmap = decoded
                    cachedArtUri = decoded?.let { AlbumArtProvider.publish(context, it, hash)?.toString() }
                    if (decoded != null) {
                        OalLog.i(TAG, "capa publicada ${decoded.width}x${decoded.height} uri=${cachedArtUri != null}")
                    }
                }
            } else if (!keepPreviousArt && cachedBitmap != null) {
                cachedArtHash = 0
                cachedBitmap = null
                cachedArtUri = null
            }
            // Playback-only update (no new art) preserves the cached bitmap. O link é
            // o que o painel do AAOS lê; o bitmap fica para quem ainda o usa.
            cachedBitmap?.let { bitmap ->
                builder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, bitmap)
                builder.putBitmap(MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON, bitmap)
            }
            cachedArtUri?.let { uri ->
                builder.putString(MediaMetadataCompat.METADATA_KEY_ALBUM_ART_URI, uri)
                builder.putString(MediaMetadataCompat.METADATA_KEY_ART_URI, uri)
                builder.putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON_URI, uri)
            }

            // A tela "tocando agora" do painel do motorista lê o mesmo, antes do filtro abaixo.
            com.leaplink.app.cluster.panel.PanelNowPlaying.metadata(title, artist, album, durationMs, cachedBitmap)

            // O mesmo de novo (a atualização de 600 ms sem nada novo, ver PanelThrottle) não
            // vai ao painel: ele redesenharia e a posição voltaria a zero.
            val shown = listOf(source, title, artist, album, durationMs, cachedArtHash, cachedArtUri)
            if (shown == lastMetadataShown) return
            lastMetadataShown = shown
            // REVERSIVEL(cartao-navegacao-painel): com o cartão de navegação no painel, a música fica guardada
            // para quando ele sair ([hideNavigationCard]).
            val music = builder.build()
            lastMusicMetadata = music
            _hasMusic.value = !title.isNullOrBlank()
            if (navigationCardShown) return
            session.setMetadata(music)
            tracePanel(source, title, artist, album)

            // Nudge PlaybackState so consumers that only react to onPlaybackStateChanged
            // (notably the AAOS cluster media tile) re-read the new metadata. We don't
            // know the current position on a metadata-only update, so reuse 0 with the
            // last known playing state. setState is idempotent if nothing actually changed
            // for consumers that DO listen to onMetadataChanged.
            val playing = lastPushedPlaying ?: false
            val st = if (playing) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED
            lastPushedState = st
            lastPushedPosition = 0L
            session.setPlaybackState(buildPlaybackState(st, 0L))
        }
    }

    /**
     * Update playback state (playing/paused + position).
     */
    fun updatePlaybackState(playing: Boolean, positionMs: Long) {
        synchronized(sessionLock) {
            val session = mediaSession ?: return
            // Don't dedup on `playing` alone: position resets to 0 on track change while
            // playing stays true, and the AAOS cluster media tile only re-reads metadata
            // when PlaybackState changes. Skipping the push leaves the cluster stuck on
            // the previous track's title/art until nav takes over and is cancelled.
            lastPushedPlaying = playing
            lastPushedPosition = positionMs
            com.leaplink.app.cluster.panel.PanelNowPlaying.playback(playing, positionMs)

            val state = if (playing) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED
            lastPushedState = state
            session.setPlaybackState(buildPlaybackState(state, positionMs))
        }
    }

    // ---- REVERSIVEL(cartao-navegacao-painel): cartão de navegação no painel ([PanelNavigation]) ----

    private val _hasMusic = MutableStateFlow(false)
    /** Há música no painel (título não vazio) desde o último [resetToIdle]. */
    val hasMusic: StateFlow<Boolean> = _hasMusic.asStateFlow()
    /** A última música, guardada enquanto o cartão de navegação ocupa o painel. */
    private var lastMusicMetadata: MediaMetadataCompat? = null
    private var navigationCardShown = false

    /**
     * Põe a navegação no cartão do painel, pela técnica da capa: [bitmap] vira a capa
     * (link novo a cada [key], para o painel não reaproveitar a anterior), [title] e
     * [subtitle] o título e o artista. A música que chegar enquanto isso fica guardada.
     */
    fun showNavigationCard(title: String, subtitle: String, bitmap: Bitmap, key: Int) {
        synchronized(sessionLock) {
            val session = mediaSession ?: return
            val uri = AlbumArtProvider.publish(context, bitmap, key)?.toString()
            val builder = MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, subtitle)
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, "")
                .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, idleTitle)
                .putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, bitmap)
                .putBitmap(MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON, bitmap)
            uri?.let {
                builder.putString(MediaMetadataCompat.METADATA_KEY_ALBUM_ART_URI, it)
                builder.putString(MediaMetadataCompat.METADATA_KEY_ART_URI, it)
                builder.putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON_URI, it)
            }
            navigationCardShown = true
            session.setMetadata(builder.build())
            nudgePlaybackState(session)
        }
    }

    /** Devolve o painel à música guardada (ou ao padrão, se não há música). */
    fun hideNavigationCard() {
        synchronized(sessionLock) {
            if (!navigationCardShown) return
            navigationCardShown = false
            val session = mediaSession ?: return
            // O provedor guarda só as duas últimas imagens: a capa da música pode ter
            // saído do disco enquanto a navegação trocava de imagem. O nome é o mesmo.
            cachedBitmap?.let { AlbumArtProvider.publish(context, it, cachedArtHash) }
            session.setMetadata(
                lastMusicMetadata ?: MediaMetadataCompat.Builder()
                    .putString(MediaMetadataCompat.METADATA_KEY_TITLE, idleTitle)
                    .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, idleSubtitle)
                    .build()
            )
            nudgePlaybackState(session)
        }
    }

    /** Sob [sessionLock]: a sessão terminou, não há música nem cartão a devolver. */
    private fun forgetNavigationCard() {
        navigationCardShown = false
        lastMusicMetadata = null
        _hasMusic.value = false
    }

    /** O painel do AAOS só relê os metadados quando o PlaybackState muda; ver [updateMetadata]. */
    private fun nudgePlaybackState(session: MediaSessionCompat) {
        session.setPlaybackState(buildPlaybackState(lastPushedState, lastPushedPosition))
    }

    // ---- fim REVERSIVEL(cartao-navegacao-painel) ----

    /** A última música publicada no painel; ver [updateMetadata]. */
    private var lastMetadataShown: List<Any?>? = null

    /** O que o painel recebeu da última vez; ver [tracePanel]. */
    private var lastPanelTrace: List<Any?>? = null

    /**
     * Uma linha por mudança no que o painel mostra: a origem, quais campos mudaram e
     * a capa. Os textos vão só como hash curto, como no resto do log; serve para ver
     * se a capa e o nome trocaram juntos quando o painel mostra os dois desencontrados.
     */
    private fun tracePanel(source: String, title: String?, artist: String?, album: String?) {
        val now = listOf(source, title, artist, album, cachedArtHash)
        val previous = lastPanelTrace
        if (now == previous) return
        lastPanelTrace = now
        val names = listOf("fonte", "título", "artista", "álbum", "capa")
        val changed = if (previous == null) "tudo" else names.indices.filter { now[it] != previous[it] }.joinToString(",") { names[it] }
        fun short(text: String?) = text?.let { Integer.toHexString(it.hashCode()).takeLast(4) } ?: "-"
        OalLog.i(TAG, "painel: fonte=$source mudou=$changed título=${short(title)} artista=${short(artist)} " +
            "álbum=${short(album)} capa=${if (cachedArtUri != null) Integer.toHexString(cachedArtHash) else "-"}")
    }

    /** Scale down to fit Binder transaction limit for cross-process IPC. */
    private fun scaledForBinder(raw: Bitmap): Bitmap {
        if (raw.width <= MAX_ART_SIZE && raw.height <= MAX_ART_SIZE) return raw
        val scale = MAX_ART_SIZE.toFloat() / maxOf(raw.width, raw.height)
        val w = (raw.width * scale).toInt().coerceAtLeast(1)
        val h = (raw.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(raw, w, h, true).also { if (it !== raw) raw.recycle() }
    }

    private fun buildPlaybackState(state: Int, position: Long): PlaybackStateCompat {
        val actions = PlaybackStateCompat.ACTION_PLAY or
            PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_STOP or
            PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
            PlaybackStateCompat.ACTION_PLAY_PAUSE
        return PlaybackStateCompat.Builder()
            .setActions(actions)
            .setState(state, position, if (state == PlaybackStateCompat.STATE_PLAYING) 1.0f else 0f)
            .build()
    }
}
