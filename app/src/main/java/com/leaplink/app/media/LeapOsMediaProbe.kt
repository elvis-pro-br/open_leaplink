package com.leaplink.app.media

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import com.leaplink.app.diagnostics.OalLog
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Read-only, session-scoped OEM source survey. Never changes source, volume, focus or playback. */
internal class LeapOsMediaProbe(context: Context) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadScheduledExecutor {
        Thread(it, "leapos-media-probe").apply { isDaemon = true }
    }
    private var connection: ServiceConnection? = null
    @Volatile private var generation = 0L
    @Volatile private var media: IBinder? = null
    private var lastState = ""
    private var poll: java.util.concurrent.ScheduledFuture<*>? = null
    fun setActive(active: Boolean) = main.post {
        if (!active) {
            generation++
            media = null
            worker.execute { poll?.cancel(false); poll = null }
            connection?.let { runCatching { app.unbindService(it) } }; connection = null
            return@post
        }
        if (connection != null) return@post
        // Exact known interface ABI only: unknown firmware can assign other methods to these
        // transaction numbers. Do not discover it by calling arbitrary Binder transactions.
        val version = runCatching { app.packageManager.getPackageInfo("com.leapmotor.multimedia", 0).longVersionCode }.getOrNull()
        if (version != 61903L) {
            OalLog.i(TAG, "OEM media probe skipped reason=unverified-interface-version version=$version")
            return@post
        }
        val epoch = ++generation
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                worker.execute {
                    runCatching {
                        check(binder.interfaceDescriptor == POOL)
                        val api = call(binder, POOL, 1, { writeInt(0) }) { readStrongBinder() }
                        check(api != null && api.interfaceDescriptor == MEDIA)
                        if (generation != epoch) return@execute
                        media = api
                        lastState = ""
                        poll = worker.scheduleWithFixedDelay({ query(epoch) }, 0, 30, TimeUnit.SECONDS)
                        OalLog.i(TAG, "OEM media read-only connected version=$version")
                    }.onFailure { OalLog.w(TAG, "OEM media connect failed=${it.javaClass.simpleName}") }
                }
            }
            override fun onServiceDisconnected(name: ComponentName) {
                if (connection !== this) return
                media = null
                worker.execute { poll?.cancel(false); poll = null }
                OalLog.w(TAG, "OEM media disconnected")
            }
            override fun onBindingDied(name: ComponentName) {
                if (connection !== this) return
                if (connection === this) { generation++; connection = null; media = null; runCatching { app.unbindService(this) } }
                worker.execute { poll?.cancel(false); poll = null }
            }
            override fun onNullBinding(name: ComponentName) { OalLog.w(TAG, "OEM media null binding"); onBindingDied(name) }
        }
        connection = conn
        val intent = Intent("com.leapmotor.mediac11.MediaService").setComponent(
            ComponentName("com.leapmotor.multimedia", "com.leapmotor.mediac11.service.MediaService"))
            .putExtra("key_client_pkg", app.packageName)
        val accepted = runCatching { app.bindService(intent, conn, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
        if (!accepted) connection = null
        OalLog.i(TAG, "OEM media bind accepted=$accepted package=${app.packageName}")
    }
    private fun query(epoch: Long) {
        if (generation != epoch) return
        val binder = media ?: return
        runCatching {
            // Transactions verified in the recovered MultiMedia.apk v61903, not MediaClient's older ABI.
            val source = call(binder, MEDIA, 44) { readInt() }
            val playing = call(binder, MEDIA, 18) { readInt() != 0 }
            val state = "source=$source playing=$playing"
            if (generation == epoch && state != lastState) { lastState = state; OalLog.i(TAG, "OEM media state $state") }
        }.onFailure {
            OalLog.w(TAG, "OEM media query failed=${it.javaClass.simpleName}")
            media = null // One failure per connection; no repeated Binder calls to a broken service.
        }
    }
    private fun <T> call(binder: IBinder, descriptor: String, code: Int,
        payload: Parcel.() -> Unit = {}, read: Parcel.() -> T): T {
        val data = Parcel.obtain(); val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(descriptor); data.payload()
            check(binder.transact(code, data, reply, 0)) { "Unsupported OEM media method" }
            reply.readException()
            return reply.read()
        } finally { reply.recycle(); data.recycle() }
    }
    companion object {
        private const val TAG = "LeapOsMedia"
        private const val POOL = "com.leapmotor.mediac11.IBinderPool"
        private const val MEDIA = "com.leapmotor.mediac11.IMediaAidlInterface"
    }
}
