package com.leaplink.app.media

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import com.leaplink.app.diagnostics.OalLog
import kotlinx.coroutines.*

/** One session-scoped bind; RPCs never block the main, audio, video or wheel threads. */
internal class LeapOsCarPlayMedia(context: Context,
    private val onSourceObserved: (LeapOsMediaPolicy.Path, Int?, Boolean?) -> Unit = { _, _, _ -> },
) {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    // A timed-out Binder call cannot be interrupted. Keep at most one outstanding worker,
    // reject work while it is blocked, and invalidate its result when the session changes.
    private val worker = BoundedMediaWorker()
    @Volatile private var generation = 0L
    @Volatile private var mode: LeapOsMediaPolicy.Path? = null // null=no CarPlay
    @Volatile private var media: IBinder? = null
    @Volatile private var source = LeapOsMediaSource()
    private var cycle: Job? = null

    fun setProjection(active: Boolean, path: LeapOsMediaPolicy.Path) {
        scope.launch {
            val next = if (active) path else null
            if (mode == next) return@launch
            mode = next
            val epoch = ++generation
            cycle?.cancelAndJoin() // finally unbinds before a different projection can bind.
            if (generation != epoch) return@launch // A newer mode change owns the next bind.
            source = LeapOsMediaSource()
            media = null
            cycle = if (next != null) scope.launch { connect(epoch, next) } else null
        }
    }

    suspend fun route(key: Int, path: LeapOsMediaPolicy.Path): LeapOsMediaPolicy.Decision = withContext(Dispatchers.Main.immediate) {
        // USB commands must never fall back to Bluetooth, even if the native source
        // is still BT. Only wireless app-audio needs an OEM query before each key.
        if (path == LeapOsMediaPolicy.Path.WIRELESS_APP && key in LeapOsMediaPolicy.transportKeys) {
            val epoch = generation
            media?.let { api ->
                rpc(epoch, 100, "wheel_query") { readSource(api) }?.let {
                    if (generation == epoch) source = source.merge(it)
                }
            }
        }
        LeapOsMediaPolicy.route(key, path, source)
    }

    private fun current(epoch: Long) = generation == epoch && mode != null

    private suspend fun connect(epoch: Long, path: LeapOsMediaPolicy.Path) {
        val bluetoothAudio = path == LeapOsMediaPolicy.Path.WIRELESS_BT
        var connection: ServiceConnection? = null
        var bound = false
        try {
            val version = rpc(epoch, 250, "package") {
                app.packageManager.getPackageInfo(PACKAGE, 0).longVersionCode
            }
            if (version == null) {
                OalLog.i(TAG, "leapos media service unavailable reason=package_missing_or_timeout")
                awaitCancellation()
            }
            if (version != 61903L) {
                OalLog.i(TAG, "leapos media service unavailable reason=unverified_abi version=$version")
                if (bluetoothAudio) playFallback(epoch)
                awaitCancellation()
            }
            val pool = CompletableDeferred<IBinder?>()
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                    if (current(epoch)) pool.complete(binder)
                }
                override fun onServiceDisconnected(name: ComponentName) {
                    pool.complete(null)
                    if (current(epoch)) {
                        generation++
                        media = null
                        cycle?.cancel()
                        OalLog.w(TAG, "leapos media service unavailable reason=disconnected")
                    }
                }
                override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
                override fun onNullBinding(name: ComponentName) { pool.complete(null) }
            }
            connection = conn
            bound = runCatching {
                app.bindService(Intent("com.leapmotor.mediac11.MediaService")
                    .setPackage(PACKAGE).putExtra("key_client_pkg", app.packageName), conn, Context.BIND_AUTO_CREATE)
            }.getOrDefault(false)
            OalLog.i(TAG, "bind accepted=$bound version=$version path=$path")
            val binder = if (bound) withTimeoutOrNull(600) { pool.await() } else null
            val api = binder?.let {
                rpc(epoch, 250, "queryBinder") {
                    verifyDescriptor(it, POOL)
                    val result = call(it, POOL, 1, { writeInt(0) }) { readStrongBinder() }
                    check(result != null)
                    verifyDescriptor(result, MEDIA)
                    result
                }
            }
            if (api == null) {
                OalLog.i(TAG, "leapos media service unavailable reason=bind_or_query_failed")
                if (bound) { runCatching { app.unbindService(conn) }; bound = false }
                // No mutating RPC has been issued: a single play fallback is unambiguous.
                if (bluetoothAudio) playFallback(epoch)
                awaitCancellation()
            }
            media = api
            rpc(epoch, 250, "source_before") { readSource(api) }?.let { source = source.merge(it) }
            OalLog.i(TAG, "source before=$source path=$path")
            when (LeapOsMediaPolicy.startup(path, true, source)) {
                LeapOsMediaPolicy.Startup.PLAY_BT -> {
                    val available = rpc(epoch, 250, "isBtAvailable") { call(api, MEDIA, 63) { readInt() != 0 } }
                    OalLog.i(TAG, "playBtMusic requested btAvailable=$available")
                    val played = rpc(epoch, 250, "playBtMusic") { call(api, MEDIA, 64) { Unit } }
                    OalLog.i(TAG, "playBtMusic result=${if (played != null) "acknowledged" else "unknown"}")
                    // Never duplicate a timed-out mutating RPC with a broadcast.
                }
                LeapOsMediaPolicy.Startup.PAUSE_CURRENT_BT -> rpc(epoch, 250, "pause_bt") {
                    // Generic pause acts on the current source. Recheck immediately before it.
                    if (call(api, MEDIA, 44) { readInt() } == 2) {
                        call(api, MEDIA, 23) { Unit }
                        OalLog.i(TAG, "pause current_bt acknowledged")
                    }
                    call(api, MEDIA, 21, { writeInt(2) }) { Unit }
                }
                LeapOsMediaPolicy.Startup.ABANDON_BT_FOCUS -> rpc(epoch, 250, "abandon_bt_focus") {
                    // There is no verified pause-by-type ABI. Do not pause radio/USB or send
                    // pause(mediaType=2): the OEM receiver would PLAY BT if it is not current.
                    call(api, MEDIA, 21, { writeInt(2) }) { Unit }
                    OalLog.i(TAG, "bt focus abandoned; pause skipped reason=another_source_current")
                }
                LeapOsMediaPolicy.Startup.NONE -> Unit
            }
            var previous = ""
            while (current(epoch)) {
                val observed = rpc(epoch, 250, "source_after_or_poll") { readSource(api) }
                if (observed != null && current(epoch)) source = source.merge(observed)
                if (observed != null && current(epoch)) onSourceObserved(path, observed.type, observed.btPlaying)
                val state = "source=$source fresh=${observed != null}"
                if (state != previous) {
                    previous = state
                    OalLog.i(TAG, "source after/poll $state path=$path")
                    if (path == LeapOsMediaPolicy.Path.USB &&
                        (source.type == LeapOsMediaPolicy.BLUETOOTH || source.btPlaying == true)) {
                        OalLog.w(TAG, "wired USB commands retained; native BT source remains; native_avrcp_blocked=false")
                    }
                }
                delay(2000)
            }
        } finally {
            if (generation == epoch) { media = null; source = LeapOsMediaSource() }
            if (bound) connection?.let { runCatching { app.unbindService(it) } }
            OalLog.i(TAG, "unbind epoch=$epoch")
        }
    }

    private fun playFallback(epoch: Long) {
        if (!current(epoch) || mode != LeapOsMediaPolicy.Path.WIRELESS_BT || worker.busy) return
        runCatching {
            app.sendBroadcast(Intent("car.hmi.music.BROADCAST").setPackage(PACKAGE)
                .putExtra("action", "play").putExtra("mediaType", 2))
        }.onSuccess { OalLog.i(TAG, "playBtMusic fallback=broadcast dispatched playback_unconfirmed=true") }
            .onFailure { OalLog.w(TAG, "playBtMusic fallback failed=${it.javaClass.simpleName}") }
    }

    private suspend fun <T> rpc(epoch: Long, timeoutMs: Long, stage: String, block: Rpc.() -> T): T? {
        return worker.call(timeoutMs, { current(epoch) }) { valid ->
            runCatching { Rpc(epoch, valid).block() }
                .onFailure { OalLog.w(TAG, "$stage failed=${it.javaClass.simpleName}") }.getOrNull()
        }.also { if (it == null) OalLog.w(TAG, "$stage result=unavailable_or_timeout timeoutMs=$timeoutMs") }
    }

    private inner class Rpc(private val epoch: Long, private val valid: () -> Boolean) {
        fun verifyDescriptor(binder: IBinder, expected: String) {
            check(current(epoch) && valid()) { "Retired projection or expired RPC" }
            check(binder.interfaceDescriptor == expected) { "Unexpected OEM media interface" }
        }

        fun readSource(api: IBinder): LeapOsMediaSource {
            val type = runCatching { call(api, MEDIA, 44) { readInt() } }.getOrNull()
            val playing = runCatching { call(api, MEDIA, 75, { writeInt(2) }) { readInt() != 0 } }.getOrNull()
            check(type != null || playing != null) { "OEM media source unavailable" }
            return LeapOsMediaSource(type, playing)
        }

        fun <T> call(binder: IBinder, descriptor: String, code: Int,
            payload: Parcel.() -> Unit = {}, read: Parcel.() -> T): T {
            check(current(epoch) && valid()) { "Retired projection or expired RPC" }
            val data = Parcel.obtain(); val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(descriptor); data.payload()
                check(current(epoch) && valid()) { "Retired projection or expired RPC" }
                check(binder.transact(code, data, reply, 0)) { "Unsupported OEM media transaction $code" }
                reply.readException()
                return reply.read()
            } finally { reply.recycle(); data.recycle() }
        }
    }

    companion object {
        private const val TAG = "LeapOsMedia"
        private const val PACKAGE = "com.leapmotor.multimedia"
        private const val POOL = "com.leapmotor.mediac11.IBinderPool"
        private const val MEDIA = "com.leapmotor.mediac11.IMediaAidlInterface"
    }
}
