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
        const val CHANNEL_ID_ALERT = "whale_monitor_alert_channel"
        const val NOTIF_ID_FOREGROUND = 1

        // TikTok yayininda chatten coin sorulup ekran disaridan acildiginda
        // o coini sesli anlatabilmek icin servisin TTS'ine disaridan erisim.
        @Volatile private var ttsInstance: TextToSpeech? = null

        fun speak(text: String) {
            ttsInstance?.speak(humanizeForSpeech(text), TextToSpeech.QUEUE_ADD, null, null)
        }

        // TTS coin isimlerini robotik harf harf okumak yerine insan gibi okusun diye
        private val HUMAN_NAMES = mapOf(
            "BTC" to "Bitcoin", "ETH" to "Ethereum", "BNB" to "Binance Coin", "SOL" to "Solana",
            "XRP" to "Ripple", "ADA" to "Cardano", "DOGE" to "Dogecoin", "TRX" to "Tron",
            "TON" to "Toncoin", "AVAX" to "Avalanche", "DOT" to "Polkadot", "LINK" to "Chainlink",
            "MATIC" to "Polygon", "POL" to "Polygon", "LTC" to "Litecoin", "SHIB" to "Shiba Inu",
            "UNI" to "Uniswap", "ATOM" to "Cosmos", "XLM" to "Stellar", "NEAR" to "Near Protocol",
            "APT" to "Aptos", "ARB" to "Arbitrum", "OP" to "Optimism", "FIL" to "Filecoin",
            "ICP" to "Internet Computer", "ETC" to "Ethereum Classic", "BCH" to "Bitcoin Cash",
            "VET" to "Vechain", "ALGO" to "Algorand", "SAND" to "Sandbox", "MANA" to "Decentraland",
            "AAVE" to "Aave", "SUI" to "Sui", "INJ" to "Injective", "RUNE" to "Thorchain",
            "FTM" to "Fantom", "GALA" to "Gala", "AXS" to "Axie Infinity", "THETA" to "Theta",
            "ZEC" to "Zcash", "PEPE" to "Pepe", "WIF" to "Dogwifhat", "SEI" to "Sei",
            "TIA" to "Celestia", "RNDR" to "Render", "IMX" to "Immutable", "STX" to "Stacks",
            "GRT" to "The Graph", "PYTH" to "Pyth Network", "WLD" to "Worldcoin", "ORDI" to "Ordi"
        )

        /** Metindeki "BTCUSDT" gibi coin kodlarini "Bitcoin" gibi insan gibi okunacak isme
         * cevirir - sadece sesli okuma icin, ekrandaki/bildirimdeki yazi degismez. */
        fun humanizeForSpeech(text: String): String {
            var out = Regex("\\b1000([A-Z]{2,10})USDT\\b").replace(text) { m ->
                HUMAN_NAMES[m.groupValues[1]] ?: m.groupValues[1]
            }
            out = Regex("\\b([A-Z]{2,10})USDT\\b").replace(out) { m ->
                HUMAN_NAMES[m.groupValues[1]] ?: m.groupValues[1]
            }
            return out
        }
    }

    override fun onCreate() {
        super.onCreate()
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts.language = Locale("tr", "TR")
            }
        }
        ttsInstance = tts
        monitor = BinanceMonitor(
            onEvent = { text -> scope.launch { AlertBus.emit(text) } },
            onAlert = { text ->
                scope.launch {
                    AlertBus.emit(text)
                    AlertBus.emitAlert(text)
                }
                tts.speak(humanizeForSpeech(text), TextToSpeech.QUEUE_ADD, null, null)
                showAlertNotification(text)
            }
        )
        MonitorHolder.instance = monitor
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannels()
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

    /** Yuksek oncelikli kanal: uygulama kapaliyken bile ekranin ustune "pop up" (heads-up)
     * olarak dusen bildirim gostermek icin - normal/dusuk oncelikli kanalda bu olmaz. */
    private fun showAlertNotification(text: String) {
        val notif = NotificationCompat.Builder(this, CHANNEL_ID_ALERT)
            .setContentTitle("ProjeBtcBot uyari")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify((System.currentTimeMillis() % 100000).toInt(), notif)
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Whale Monitor (calisma durumu)", NotificationManager.IMPORTANCE_LOW)
            )
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID_ALERT, "Whale Monitor (uyarilar)", NotificationManager.IMPORTANCE_HIGH)
            )
        }
    }

    override fun onDestroy() {
        MonitorHolder.instance = null
        ttsInstance = null
        monitor.stop()
        tts.stop()
        tts.shutdown()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
