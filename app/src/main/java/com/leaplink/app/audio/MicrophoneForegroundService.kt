package com.leaplink.app.audio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.content.ContextCompat
import com.leaplink.app.access.VinGateActivity
import com.leaplink.app.R
import com.leaplink.app.diagnostics.OalLog
import java.io.Closeable
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** An actual microphone FGS for capture while the native phone/assistant UI covers projection. */
class MicrophoneForegroundService : Service() {
    override fun onCreate() {
        super.onCreate()
        instance = WeakReference(this)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Microfone da projeção", NotificationManager.IMPORTANCE_LOW))
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        runCatching {
            val open = PendingIntent.getActivity(this, 0, Intent(this, VinGateActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val notification = Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle("Microfone da projeção")
                .setContentText("Áudio de voz para o celular conectado")
                .setContentIntent(open).setOngoing(true).setCategory(Notification.CATEGORY_SERVICE).build()
            startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            OalLog.i(TAG, "microphone foreground active leases=${leases.size}")
            refresh()
        }.onFailure {
            OalLog.w(TAG, "microphone foreground refused=${it.javaClass.simpleName}")
            stopSelf()
        }
        return START_NOT_STICKY
    }
    private fun refresh() {
        if (leases.isEmpty()) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }
    override fun onDestroy() {
        if (instance?.get() === this) instance = null
        OalLog.i(TAG, "microphone foreground stopped")
        super.onDestroy()
    }
    companion object {
        private const val CHANNEL = "projection_microphone"
        private const val NOTIFICATION = 20_101
        private const val TAG = "MicForeground"
        private val sequence = AtomicLong()
        private val leases = ConcurrentHashMap.newKeySet<Long>()
        @Volatile private var instance: WeakReference<MicrophoneForegroundService>? = null
        internal fun retain(context: Context): Closeable {
            val token = sequence.incrementAndGet()
            leases.add(token)
            runCatching { ContextCompat.startForegroundService(context.applicationContext,
                Intent(context.applicationContext, MicrophoneForegroundService::class.java)) }
                .onFailure {
                    leases.remove(token)
                    OalLog.w(TAG, "microphone foreground start failed=${it.javaClass.simpleName}")
                }
            return Closeable {
                if (leases.remove(token)) Handler(Looper.getMainLooper()).post { instance?.get()?.refresh() }
            }
        }
    }
}
