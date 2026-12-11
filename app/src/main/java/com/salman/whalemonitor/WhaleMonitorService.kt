package com.salman.whalemonitor

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.speech.tts.TextToSpeech
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Arka planda surekli calisan servis: BinanceMonitor'u baslatir, uyarilari
 * hem bildirim olarak hem de Android'in kendi (sistem) TTS motoruyla sesli okur.
 */
class WhaleMonitorService : Service() {

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private lateinit var tts: TextToSpeech
    private lateinit var monitor: BinanceMonitor

    companion object {
        const val CHANNEL_ID = "whale_monitor_channel"
        const val NOTIF_ID_FOREGROUND = 1
    }

    override fun onCreate() {
        super.onCreate()
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts.language = Locale("tr", "TR")
            }
        }
        monitor = BinanceMonitor(
            onEvent = { text -> scope.launch { AlertBus.emit(text) } },
            onAlert = { text ->
                scope.launch { AlertBus.emit(text) }
                tts.speak(text, TextToSpeech.QUEUE_ADD, null, null)
                showAlertNotification(text)
            }
        )
        MonitorHolder.instance = monitor
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Whale Monitor calisiyor")
            .setContentText("Binance verisi izleniyor...")
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID_FOREGROUND, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID_FOREGROUND, notif)
        }

        if (!monitor.running) monitor.start()
        return START_STICKY
    }

    private fun showAlertNotification(text: String) {
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Whale Monitor uyari")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setAutoCancel(true)
            .build()
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify((System.currentTimeMillis() % 100000).toInt(), notif)
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Whale Monitor", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        MonitorHolder.instance = null
        monitor.stop()
        tts.stop()
        tts.shutdown()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
