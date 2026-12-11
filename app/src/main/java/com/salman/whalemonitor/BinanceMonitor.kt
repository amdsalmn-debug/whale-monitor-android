package com.salman.whalemonitor

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.tanh

/**
 * Whale Monitor'un cekirdegi - whale_monitor.py'nin Kotlin karsiligi.
 * Ucretsiz, API key gerektirmeyen Binance public endpoint'lerini kullanir.
 *
 * Onemli sinir: skor GERCEKLESMIS likidasyon + oran + funding verisinden
 * turetilen istatistiksel bir egilimdir, kesin pozisyon/fiyat verisi degildir.
 */
data class LiqEvent(val ts: Long, val side: String, val price: Double, val valueUsd: Double)
data class Kline(val openTime: Long, val open: Double, val high: Double, val low: Double, val close: Double)
data class RatioData(var topShortPct: Double? = null, var topLongPct: Double? = null,
                      var fundingPct: Double? = null, var markPrice: Double? = null)

class BinanceMonitor(private val onEvent: (String) -> Unit, private val onAlert: (String) -> Unit) {

    // ---- ayarlar (whale_monitor.py ile ayni mantik) ----
    private val liqMinUsd = 20_000.0
    private val windowMs = 5 * 60 * 1000L
    private val restCycleMs = 120_000L
    private val signalCheckMs = 20_000L
    private val universeRefreshMs = 2 * 60 * 60 * 1000L
    private val alertCooldownMs = 15 * 60 * 1000L
    private val maxAlertsPerCycle = 3
    private val scoreThreshold = 0.50 // sadece >=%50 guvenli coinler sesli soylenir, liste bundan etkilenmez
    private val extremeFundingPct = 0.05
    private val wLiq = 0.40
    private val wCrowd = 0.35
    private val wFunding = 0.25
    // yeni likidasyonlar eskiyene gore daha agir basar (90sn'de agirlik yariya iner)
    private val liqHalfLifeMs = 90_000.0

    @Volatile var symbolUniverse: List<String> = listOf("BTCUSDT")
        private set

    // ConcurrentHashMap: Activity ekrani bu veriye farkli bir thread'den (ana thread)
    // okuyarak bakabilsin diye (coin listesi/detay ekrani), servis threadleri yazarken.
    private val liqEvents = java.util.concurrent.ConcurrentHashMap<String, ArrayDeque<LiqEvent>>()
    private val ratioData = java.util.concurrent.ConcurrentHashMap<String, RatioData>()
    private val lastAlertTime = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private val http = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private var ws: WebSocket? = null
    @Volatile var running = false
        private set

    fun start() {
        running = true
        Thread {
            refreshUniverse()
            connectWebSocket()
        }.start()
        Thread { restPollerLoop() }.start()
        Thread { signalLoop() }.start()
        Thread { universeRefresherLoop() }.start()
    }

    fun stop() {
        running = false
        ws?.close(1000, "stopping")
    }

    // ---- 0) coin evreni: borsadaki TUM USDT-M perpetual coinler ----
    private fun refreshUniverse() {
        try {
            val infoBody = http.newCall(
                Request.Builder().url("https://fapi.binance.com/fapi/v1/exchangeInfo").build()
            ).execute().use { it.body?.string() } ?: return

            val perpetual = mutableSetOf<String>()
            val symbolsArr = JSONObject(infoBody).getJSONArray("symbols")
            for (i in 0 until symbolsArr.length()) {
                val s = symbolsArr.getJSONObject(i)
                if (s.optString("contractType") == "PERPETUAL" &&
                    s.optString("quoteAsset") == "USDT" &&
                    s.optString("status") == "TRADING"
                ) {
                    perpetual.add(s.getString("symbol"))
                }
            }

            val tickerBody = http.newCall(
                Request.Builder().url("https://fapi.binance.com/fapi/v1/ticker/24hr").build()
            ).execute().use { it.body?.string() } ?: return

            val arr = JSONArray(tickerBody)
            val list = mutableListOf<Pair<String, Double>>()
            for (i in 0 until arr.length()) {
                val t = arr.getJSONObject(i)
                val sym = t.getString("symbol")
                if (sym in perpetual) {
                    list.add(sym to (t.optString("quoteVolume", "0").toDoubleOrNull() ?: 0.0))
                }
            }
            symbolUniverse = list.sortedByDescending { it.second }.map { it.first }
            onEvent("[evren] izlenen ${symbolUniverse.size} coin")
        } catch (e: Exception) {
            onEvent("[hata] coin listesi cekilemedi: ${e.message}")
        }
    }

    private fun universeRefresherLoop() {
        while (running) {
            Thread.sleep(universeRefreshMs)
            if (running) refreshUniverse()
        }
    }

    // ---- 1) websocket: tum piyasanin anlik likidasyon akisi ----
    private fun connectWebSocket() {
        if (!running) return
        val request = Request.Builder().url("wss://fstream.binance.com/ws/!forceOrder@arr").build()
        ws = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                onEvent("[baglanti] Binance likidasyon akisina baglanildi")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val o = JSONObject(text).getJSONObject("o")
                    val symbol = o.getString("s")
                    if (symbol !in symbolUniverse) return
                    val side = o.getString("S") // SELL => long likide, BUY => short likide
                    val price = (o.optString("ap").ifEmpty { o.optString("p", "0") }).toDoubleOrNull() ?: 0.0
                    val qty = o.optString("q", "0").toDoubleOrNull() ?: 0.0
                    val valueUsd = price * qty
                    if (valueUsd < liqMinUsd) return
                    val liqSide = if (side == "SELL") "LONG_LIQ" else "SHORT_LIQ"
                    val dq = liqEvents.getOrPut(symbol) { ArrayDeque() }
                    synchronized(dq) { dq.addLast(LiqEvent(System.currentTimeMillis(), liqSide, price, valueUsd)) }
                } catch (_: Exception) {
                    // bozuk/aliakali mesaj, yok say
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                onEvent("[hata] websocket koptu, 5sn sonra tekrar denenecek: ${t.message}")
                if (running) {
                    Thread.sleep(5000)
                    connectWebSocket()
                }
            }
        })
    }

    private fun pruneOldEvents() {
        val cutoff = System.currentTimeMillis() - windowMs
        for (dq in liqEvents.values) {
            synchronized(dq) {
                while (dq.isNotEmpty() && dq.first().ts < cutoff) dq.removeFirst()
            }
        }
    }

    // ---- 2) REST: long/short orani + funding rate ----
    private fun fetchRatioData(symbol: String): RatioData? {
        return try {
            val body1 = http.newCall(
                Request.Builder()
                    .url("https://fapi.binance.com/futures/data/topLongShortPositionRatio?symbol=$symbol&period=5m&limit=1")
                    .build()
            ).execute().use { it.body?.string() } ?: return null
            val arr = JSONArray(body1)
            if (arr.length() == 0) return null
            val d = arr.getJSONObject(0)
            val rd = RatioData(
                topLongPct = d.getString("longAccount").toDouble() * 100,
                topShortPct = d.getString("shortAccount").toDouble() * 100
            )

            val body2 = http.newCall(
                Request.Builder().url("https://fapi.binance.com/fapi/v1/premiumIndex?symbol=$symbol").build()
            ).execute().use { it.body?.string() }
            if (body2 != null) {
                val d2 = JSONObject(body2)
                rd.fundingPct = d2.getString("lastFundingRate").toDouble() * 100
                rd.markPrice = d2.getString("markPrice").toDoubleOrNull()
            }
            rd
        } catch (e: Exception) {
            null
        }
    }

    /** Binance'in kendi mum (candlestick) verisi - grafik ekraninda Binance'daki gibi
     * gercek OHLC mumlari gostermek icin. Ag cagrisi yapar, arka plan thread'inden cagir. */
    fun fetchKlines(symbol: String, interval: String = "1m", limit: Int = 100): List<Kline> {
        return try {
            val body = http.newCall(
                Request.Builder()
                    .url("https://fapi.binance.com/fapi/v1/klines?symbol=$symbol&interval=$interval&limit=$limit")
                    .build()
            ).execute().use { it.body?.string() } ?: return emptyList()
            val arr = JSONArray(body)
            (0 until arr.length()).map { i ->
                val k = arr.getJSONArray(i)
                Kline(
                    openTime = k.getLong(0),
                    open = k.getString(1).toDouble(),
                    high = k.getString(2).toDouble(),
                    low = k.getString(3).toDouble(),
                    close = k.getString(4).toDouble()
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun restPollerLoop() {
        while (running) {
            val universe = symbolUniverse.ifEmpty { listOf("BTCUSDT") }
            val perSymbolDelay = max(restCycleMs / universe.size, 50L)
            for (sym in universe) {
                if (!running) break
                fetchRatioData(sym)?.let { ratioData[sym] = it }
                Thread.sleep(perSymbolDelay)
            }
        }
    }

    /** Tum coinlerin guncel skorunu dondurur, ekranda coin listesi icin kullanilir
     * (en yuksek |skor| once). Coin'e dokununca ayni veriyle detay gosterilebilir. */
    fun snapshotScores(): List<Triple<String, Double, Map<String, Double?>>> {
        return symbolUniverse
            .map { val (score, detail) = computeScore(it); Triple(it, score, detail) }
            .sortedByDescending { Math.abs(it.second) }
    }

    /** Grafik icin: bir coinin son windowMs'deki ham likidasyon olaylari (zaman + yon + tutar). */
    fun liqHistory(symbol: String): List<LiqEvent> {
        val dq = liqEvents[symbol] ?: return emptyList()
        return synchronized(dq) { dq.toList() }
    }

    // ---- 3) olasiliksal skor: skor>0 OLASI AL, skor<0 OLASI SAT, |skor|=guven ----
    // Balina (likidasyon) verisi zamana gore agirlikli: 90sn'den eski bir likidasyon
    // yarim agirlikta sayilir, boylece anlik/yeni balina hareketi skoru daha guclu belirler.
    fun computeScore(symbol: String): Pair<Double, Map<String, Double?>> {
        val dq = liqEvents[symbol]
        var shortLiq = 0.0
        var longLiq = 0.0
        var shortLiqW = 0.0
        var longLiqW = 0.0
        val now = System.currentTimeMillis()
        if (dq != null) synchronized(dq) {
            for (e in dq) {
                val decay = exp(-ln(2.0) * (now - e.ts) / liqHalfLifeMs)
                if (e.side == "SHORT_LIQ") { shortLiq += e.valueUsd; shortLiqW += e.valueUsd * decay }
                else { longLiq += e.valueUsd; longLiqW += e.valueUsd * decay }
            }
        }
        val liqTotalW = shortLiqW + longLiqW
        val liqComponent = if (liqTotalW == 0.0) 0.0 else (shortLiqW - longLiqW) / liqTotalW

        val rd = ratioData[symbol]
        val crowdComponent = rd?.topShortPct?.let { (it - 50.0) / 50.0 } ?: 0.0
        val fundingComponent = rd?.fundingPct?.let { max(-1.0, min(1.0, -it / extremeFundingPct)) } ?: 0.0

        val raw = wLiq * liqComponent + wCrowd * crowdComponent + wFunding * fundingComponent
        // tanh: guclu/net sinyallerde yumusakca 1'e doygunlasir, zayif sinyallerde ham deger gibi davranir
        val score = tanh(raw * 1.8)
        return score to mapOf(
            "short_liq" to shortLiq, "long_liq" to longLiq,
            "top_short_pct" to rd?.topShortPct, "funding_pct" to rd?.fundingPct,
            "mark_price" to rd?.markPrice
        )
    }

    private fun canAlert(key: String) = (System.currentTimeMillis() - (lastAlertTime[key] ?: 0L)) > alertCooldownMs

    private fun buildAlertText(symbol: String, score: Double, detail: Map<String, Double?>): String {
        val yon = if (score > 0) "OLASI AL" else "OLASI SAT"
        val guven = Math.abs(score) * 100
        val sb = StringBuilder("$symbol: $yon ( %${"%.0f".format(guven)} guven ).")
        val shortLiq = detail["short_liq"] ?: 0.0
        val longLiq = detail["long_liq"] ?: 0.0
        if (shortLiq > 0 || longLiq > 0) {
            sb.append(" Short likidasyon \$${"%,.0f".format(shortLiq)}, long likidasyon \$${"%,.0f".format(longLiq)}.")
        }
        detail["top_short_pct"]?.let { sb.append(" Buyuk hesaplarin %${"%.0f".format(it)}'i short.") }
        detail["funding_pct"]?.let { sb.append(" Funding %${"%.3f".format(it)}.") }
        return sb.toString()
    }

    private fun signalLoop() {
        while (running) {
            pruneOldEvents()
            val scored = symbolUniverse
                .map { it to computeScore(it) }
                .filter { Math.abs(it.second.first) >= scoreThreshold }
                .sortedByDescending { Math.abs(it.second.first) }

            var sent = 0
            for ((sym, pair) in scored) {
                if (sent >= maxAlertsPerCycle) break
                val (score, detail) = pair
                val key = sym + if (score > 0) "_AL" else "_SAT"
                if (canAlert(key)) {
                    onAlert(buildAlertText(sym, score, detail))
                    lastAlertTime[key] = System.currentTimeMillis()
                    sent++
                }
            }
            Thread.sleep(signalCheckMs)
        }
    }
}
