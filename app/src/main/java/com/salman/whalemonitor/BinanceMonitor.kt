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
data class Trade(val ts: Long, val price: Double, val qty: Double, val isBuyerMaker: Boolean)
data class RatioData(var topShortPct: Double? = null, var topLongPct: Double? = null,
                      var fundingPct: Double? = null, var markPrice: Double? = null,
                      var oiChangePct: Double? = null, var takerBuySellRatio: Double? = null)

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
    // Futures icin profesyonel skor modeli - 6 bilesen, hepsi [-1,1] araliginda, agirlikli toplam 1.0:
    //  liq/rsi: momentum+ortalama-donus karisik, crowd/funding: kalabaligin tersine (contrarian),
    //  oi (acik pozisyon): trendin "gercek" mi "sahte" mi oldugunu suzer, taker: anlik agresif yon
    private val wLiq = 0.22
    private val wCrowd = 0.18
    private val wFunding = 0.15
    private val wRsi = 0.15
    private val wOi = 0.18
    private val wTaker = 0.12
    // acik pozisyon (open interest) %3 degisim "anlamli" kabul edilir
    private val oiWindowMs = 5 * 60 * 1000L
    private val oiThreshold = 3.0
    // taker al/sat orani 1.0'dan +-0.5 sapinca tam skora ulasir (1.5 = tam agresif alici)
    private val takerExtreme = 0.5
    // yeni likidasyonlar eskiyene gore daha agir basar (90sn'de agirlik yariya iner)
    private val liqHalfLifeMs = 90_000.0
    // ani yukselis/dusus dedektoru: son 60sn'de +-%1.5 fiyat hareketi = ani hareket
    private val moveWindowMs = 60_000L
    private val moveThresholdPct = 1.5
    private val moveCheckMs = 10_000L
    private val maxMoveAlertsPerCycle = 3
    private val priceHistoryWindowMs = 20 * 60 * 1000L
    private val rsiSampleIntervalMs = 60_000L
    private val rsiMaxSamples = 60 // 60 dakikalik fiyat ornegi - RSI panelinde gercek bir osilator cizgisi icin
    private val rsiPeriod = 14

    @Volatile var symbolUniverse: List<String> = listOf("BTCUSDT")
        private set

    // ConcurrentHashMap: Activity ekrani bu veriye farkli bir thread'den (ana thread)
    // okuyarak bakabilsin diye (coin listesi/detay ekrani), servis threadleri yazarken.
    private val liqEvents = java.util.concurrent.ConcurrentHashMap<String, ArrayDeque<LiqEvent>>()
    private val ratioData = java.util.concurrent.ConcurrentHashMap<String, RatioData>()
    private val lastAlertTime = java.util.concurrent.ConcurrentHashMap<String, Long>()
    // ani hareket + RSI icin: miniTicker websocket'inden gelen anlik fiyat gecmisi
    private val priceHistory = java.util.concurrent.ConcurrentHashMap<String, ArrayDeque<Pair<Long, Double>>>()
    private val rsiSamples = java.util.concurrent.ConcurrentHashMap<String, ArrayDeque<Double>>()

    private val http = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private var ws: WebSocket? = null
    private var tickerWs: WebSocket? = null
    @Volatile var running = false
        private set

    fun start() {
        running = true
        Thread {
            refreshUniverse()
            connectWebSocket()
        }.start()
        Thread { connectMiniTickerWebSocket() }.start()
        Thread { restPollerLoop() }.start()
        Thread { signalLoop() }.start()
        Thread { moveLoop() }.start()
        Thread { rsiSamplerLoop() }.start()
        Thread { universeRefresherLoop() }.start()
    }

    fun stop() {
        running = false
        ws?.close(1000, "stopping")
        tickerWs?.close(1000, "stopping")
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

    // ---- 1b) websocket: tum piyasanin anlik fiyat akisi (ani hareket + RSI icin) ----
    private fun connectMiniTickerWebSocket() {
        if (!running) return
        val request = Request.Builder().url("wss://fstream.binance.com/ws/!miniTicker@arr").build()
        tickerWs = http.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val now = System.currentTimeMillis()
                    val arr = JSONArray(text)
                    for (i in 0 until arr.length()) {
                        val t = arr.getJSONObject(i)
                        val symbol = t.getString("s")
                        if (symbol !in symbolUniverse) continue
                        val price = t.getString("c").toDoubleOrNull() ?: continue
                        val dq = priceHistory.getOrPut(symbol) { ArrayDeque() }
                        synchronized(dq) {
                            dq.addLast(now to price)
                            val cutoff = now - priceHistoryWindowMs
                            while (dq.isNotEmpty() && dq.first().first < cutoff) dq.removeFirst()
                        }
                    }
                } catch (_: Exception) {
                    // bozuk mesaj, yok say
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (running) {
                    Thread.sleep(5000)
                    connectMiniTickerWebSocket()
                }
            }
        })
    }

    /** Son overMs icinde fiyat yuzde kac degisti (ani yukselis/dusus dedektoru icin). */
    private fun priceChangePct(symbol: String, overMs: Long): Double? {
        val dq = priceHistory[symbol] ?: return null
        return synchronized(dq) {
            if (dq.size < 2) return@synchronized null
            val now = dq.last().first
            val cutoff = now - overMs
            val oldest = dq.firstOrNull { it.first >= cutoff } ?: dq.first()
            val latest = dq.last().second
            if (oldest.second == 0.0) null else (latest - oldest.second) / oldest.second * 100.0
        }
    }

    private fun rsiSamplerLoop() {
        while (running) {
            Thread.sleep(rsiSampleIntervalMs)
            for (sym in symbolUniverse) {
                val latest = priceHistory[sym]?.let { dq -> synchronized(dq) { dq.lastOrNull()?.second } } ?: continue
                val dq = rsiSamples.getOrPut(sym) { ArrayDeque() }
                synchronized(dq) {
                    dq.addLast(latest)
                    while (dq.size > rsiMaxSamples) dq.removeFirst()
                }
            }
        }
    }

    /** RSI(14) osilator serisi: dakikada bir alinan fiyat orneklerinden kayan pencereyle
     * hesaplanir, grafik panelinde cizgi olarak gosterilir (Binance'daki RSI gibi). */
    fun rsiSeries(symbol: String, period: Int = rsiPeriod): List<Double> {
        val dq = rsiSamples[symbol] ?: return emptyList()
        val samples = synchronized(dq) { dq.toList() }
        if (samples.size <= period) return emptyList()
        val result = mutableListOf<Double>()
        for (end in period until samples.size) {
            var gain = 0.0
            var loss = 0.0
            for (i in (end - period + 1)..end) {
                val diff = samples[i] - samples[i - 1]
                if (diff > 0) gain += diff else loss += -diff
            }
            val avgGain = gain / period
            val avgLoss = loss / period
            result.add(if (avgLoss == 0.0) 100.0 else 100.0 - 100.0 / (1.0 + avgGain / avgLoss))
        }
        return result
    }

    /** >=70 asiri alim (olasi duzeltme), <=30 asiri satim (olasi tepki yukselisi). */
    fun computeRsi(symbol: String): Double? = rsiSeries(symbol).lastOrNull()

    private fun rsiYorum(rsi: Double): String = when {
        rsi >= 70 -> "RSI ${"%.0f".format(rsi)}, asiri alim - olasi duzeltme"
        rsi <= 30 -> "RSI ${"%.0f".format(rsi)}, asiri satim - olasi tepki yukselisi"
        else -> "RSI ${"%.0f".format(rsi)}, notr"
    }

    /** Acik pozisyon + fiyat matrisi - profesyonel vadeli islem analizinin temeli:
     * OI artarken fiyat da ayni yonde -> trend gercek (yeni para giriyor).
     * OI azalirken fiyat hareket ediyor -> pozisyon kapaniyor, hareket zayif/surdurulemez olabilir. */
    private fun oiYorum(oiPct: Double, pricePct: Double?): String {
        if (pricePct == null) return "Acik pozisyon %${"%.1f".format(oiPct)} degisti"
        return when {
            oiPct >= 0 && pricePct > 0 -> "Acik pozisyon artiyor, fiyat yukari - trend gercek (yeni alici giriyor)"
            oiPct >= 0 && pricePct < 0 -> "Acik pozisyon artiyor, fiyat asagi - trend gercek (yeni satici giriyor)"
            oiPct < 0 && pricePct > 0 -> "Acik pozisyon azaliyor, fiyat yukari - zayif yukselis (short kapaniyor)"
            oiPct < 0 && pricePct < 0 -> "Acik pozisyon azaliyor, fiyat asagi - olasi kapitulasyon, tepki ihtimali"
            else -> "Acik pozisyon %${"%.1f".format(oiPct)} degisti"
        }
    }

    private fun takerYorum(ratio: Double): String = when {
        ratio >= 1.2 -> "Agresif aliciler baskin (taker oran ${"%.2f".format(ratio)})"
        ratio <= 0.83 -> "Agresif saticilar baskin (taker oran ${"%.2f".format(ratio)})"
        else -> "Taker akisi dengeli (${"%.2f".format(ratio)})"
    }

    private fun buildMoveAlertText(symbol: String, pct: Double, rsi: Double?): String {
        val yon = if (pct > 0) "ANI YUKSELIS" else "ANI DUSUS"
        val sb = StringBuilder("$symbol: $yon %${"%.1f".format(Math.abs(pct))} (60 saniyede).")
        rsi?.let { sb.append(" ${rsiYorum(it)}.") }
        return sb.toString()
    }

    /** Ani fiyat hareketi dedektoru: son 60sn'de esik uzeri hareket eden coinleri
     * RSI yorumuyla birlikte uyari olarak gonderir (sesli + bildirim + ekran popup). */
    private fun moveLoop() {
        while (running) {
            val candidates = symbolUniverse.mapNotNull { sym ->
                val pct = priceChangePct(sym, moveWindowMs) ?: return@mapNotNull null
                if (Math.abs(pct) < moveThresholdPct) null else Triple(sym, pct, computeRsi(sym))
            }.sortedByDescending { Math.abs(it.second) }

            var sent = 0
            for ((sym, pct, rsi) in candidates) {
                if (sent >= maxMoveAlertsPerCycle) break
                val key = sym + "_MOVE"
                if (canAlert(key)) {
                    onAlert(buildMoveAlertText(sym, pct, rsi))
                    lastAlertTime[key] = System.currentTimeMillis()
                    sent++
                }
            }
            Thread.sleep(moveCheckMs)
        }
    }

    /** Binance'in kendi anlik alim/satim islemleri (trade tape) - detay ekraninda gosterilir. */
    fun fetchRecentTrades(symbol: String, limit: Int = 30): List<Trade> {
        return try {
            val body = http.newCall(
                Request.Builder().url("https://fapi.binance.com/fapi/v1/trades?symbol=$symbol&limit=$limit").build()
            ).execute().use { it.body?.string() } ?: return emptyList()
            val arr = JSONArray(body)
            (0 until arr.length()).map { i ->
                val t = arr.getJSONObject(i)
                Trade(
                    ts = t.getLong("time"),
                    price = t.getString("price").toDouble(),
                    qty = t.getString("qty").toDouble(),
                    isBuyerMaker = t.getBoolean("isBuyerMaker")
                )
            }.reversed()
        } catch (e: Exception) {
            emptyList()
        }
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

            // acik pozisyon (open interest) degisimi - trend "gercek para ile mi" destekleniyor
            // yoksa sadece fiyat mi oynuyor, profesyonel vadeli islem analizinin temel sorusu
            try {
                val bodyOi = http.newCall(
                    Request.Builder()
                        .url("https://fapi.binance.com/futures/data/openInterestHist?symbol=$symbol&period=5m&limit=2")
                        .build()
                ).execute().use { it.body?.string() }
                if (bodyOi != null) {
                    val arrOi = JSONArray(bodyOi)
                    if (arrOi.length() >= 2) {
                        val oldest = arrOi.getJSONObject(0).getString("sumOpenInterest").toDoubleOrNull()
                        val latest = arrOi.getJSONObject(arrOi.length() - 1).getString("sumOpenInterest").toDoubleOrNull()
                        if (oldest != null && latest != null && oldest != 0.0) {
                            rd.oiChangePct = (latest - oldest) / oldest * 100.0
                        }
                    }
                }
            } catch (_: Exception) { /* OI verisi yoksa diger bilesenlerle devam edilir */ }

            // taker (agresif piyasa emri) al/sat orani - anlik yonun kim tarafindan itildigi
            try {
                val bodyTaker = http.newCall(
                    Request.Builder()
                        .url("https://fapi.binance.com/futures/data/takerlongshortratio?symbol=$symbol&period=5m&limit=1")
                        .build()
                ).execute().use { it.body?.string() }
                if (bodyTaker != null) {
                    val arrTaker = JSONArray(bodyTaker)
                    if (arrTaker.length() > 0) {
                        rd.takerBuySellRatio = arrTaker.getJSONObject(0).getString("buySellRatio").toDoubleOrNull()
                    }
                }
            } catch (_: Exception) { /* taker verisi yoksa diger bilesenlerle devam edilir */ }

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
        // RSI>70 asiri alim -> satis egilimi (negatif), RSI<30 asiri satim -> alis egilimi (pozitif)
        val rsiComponent = computeRsi(symbol)?.let { (50.0 - it) / 50.0 } ?: 0.0

        // acik pozisyon (OI) + fiyat matrisi: OI artarken fiyat yonunde -> trend gercek, tam agirlik;
        // OI azalirken -> pozisyon kapaniyor, mevcut yonu zayiflatan yari agirlikli ters sinyal
        val oiPricePct = priceChangePct(symbol, oiWindowMs)
        val oiComponent = rd?.oiChangePct?.let { oiPct ->
            val dir = oiPricePct?.let { if (it > 0) 1.0 else if (it < 0) -1.0 else 0.0 } ?: 0.0
            if (oiPct >= 0) dir * min(1.0, oiPct / oiThreshold)
            else -dir * min(1.0, -oiPct / oiThreshold) * 0.5
        } ?: 0.0
        // taker al/sat orani: anlik agresif piyasa emirlerinin yonu (momentum, kalabaligin tersine degil)
        val takerComponent = rd?.takerBuySellRatio?.let { max(-1.0, min(1.0, (it - 1.0) / takerExtreme)) } ?: 0.0

        val raw = wLiq * liqComponent + wCrowd * crowdComponent + wFunding * fundingComponent +
            wRsi * rsiComponent + wOi * oiComponent + wTaker * takerComponent
        // tanh: guclu/net sinyallerde yumusakca 1'e doygunlasir, zayif sinyallerde ham deger gibi davranir
        val score = tanh(raw * 1.8)
        return score to mapOf(
            "short_liq" to shortLiq, "long_liq" to longLiq,
            "top_short_pct" to rd?.topShortPct, "funding_pct" to rd?.fundingPct,
            "mark_price" to rd?.markPrice, "rsi" to computeRsi(symbol),
            "oi_change_pct" to rd?.oiChangePct, "oi_price_pct" to oiPricePct,
            "taker_ratio" to rd?.takerBuySellRatio
        )
    }

    private fun canAlert(key: String) = (System.currentTimeMillis() - (lastAlertTime[key] ?: 0L)) > alertCooldownMs

    /** Bir coinin durumunu cumle haline getirir - hem otomatik uyarilarda hem de
     * disaridan (TikTok chat) sorulup ekran acildiginda sesli anlatim icin kullanilir. */
    fun buildAlertText(symbol: String, score: Double, detail: Map<String, Double?>): String {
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
        detail["oi_change_pct"]?.let { sb.append(" ${oiYorum(it, detail["oi_price_pct"])}.") }
        detail["taker_ratio"]?.let { sb.append(" ${takerYorum(it)}.") }
        detail["rsi"]?.let { sb.append(" ${rsiYorum(it)}.") }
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
