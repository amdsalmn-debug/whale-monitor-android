package com.salman.whalemonitor

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.github.mikephil.charting.components.LimitLine
import com.github.mikephil.charting.data.CandleData
import com.github.mikephil.charting.data.CandleDataSet
import com.github.mikephil.charting.data.CandleEntry
import com.github.mikephil.charting.data.Entry
import com.github.mikephil.charting.data.LineData
import com.github.mikephil.charting.data.LineDataSet
import com.salman.whalemonitor.databinding.ActivityCoinDetailBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Locale

/** Binance'daki coin ekrani gibi: Binance'in kendi mum (candlestick) verisiyle gercek fiyat
 * grafigi, grafik ustunde zaman dilimi + olasi al/sat etiketi, altinda balina/likidasyon
 * detaylari, RSI yorumu ve anlik alim-satim (trade tape) listesi - hepsi canli guncellenir. */
/** Binance'daki zaman dilimi sekmeleri (1dk/5dk/15dk/30dk/1s/4s/1g/1h/1ay). Binance'de "10dk"
 * diye bir mum yok, en yakini 15dk oldugu icin onu kullandik. */
data class ChartInterval(val label: String, val binanceInterval: String, val limit: Int)

class CoinDetailActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCoinDetailBinding
    private lateinit var symbol: String
    private lateinit var tradeAdapter: TradeRowAdapter
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    private val intervals = listOf(
        ChartInterval("1dk", "1m", 100),
        ChartInterval("5dk", "5m", 100),
        ChartInterval("15dk", "15m", 100),
        ChartInterval("30dk", "30m", 100),
        ChartInterval("1s", "1h", 100),
        ChartInterval("4s", "4h", 100),
        ChartInterval("1g", "1d", 90),
        ChartInterval("1h", "1w", 52),
        ChartInterval("1ay", "1M", 24)
    )
    private var selectedInterval = intervals[0]
    private val intervalTabViews = mutableListOf<TextView>()
    private var lastPrice: Double? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCoinDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)

        symbol = intent.getStringExtra("symbol") ?: run { finish(); return }
        binding.txtSymbol.text = symbol

        // TikTok yayini sirasinda Termux'tan "am start" ile disaridan acildiginda
        // servis henuz baslamamis olabilir - burada otomatik baslatiyoruz.
        if (MonitorHolder.instance == null) {
            ContextCompat.startForegroundService(this, Intent(this, WhaleMonitorService::class.java))
        }

        // disaridan "--ei autoCloseSec 25" gibi bir extra gelirse o kadar saniye sonra
        // ekran kendiliginden kapanir (chatte coin sorulunca ac-goster-kapat akisi icin)
        val autoCloseSec = intent.getIntExtra("autoCloseSec", 0)
        if (autoCloseSec > 0) {
            // disaridan (chat) sorulunca sadece gostermekle kalma, sesli de anlat
            lifecycleScope.launch {
                delay(2000) // servis yeni baslatildiysa veriye birkac saniye zaman tani
                MonitorHolder.instance?.let { monitor ->
                    val (score, detail) = monitor.computeScore(symbol)
                    WhaleMonitorService.speak(monitor.buildAlertText(symbol, score, detail))
                }
            }
            lifecycleScope.launch {
                delay(autoCloseSec * 1000L)
                finish()
            }
        }

        setupChartStyle()
        setupIntervalTabs()

        tradeAdapter = TradeRowAdapter(this, mutableListOf())
        binding.lvTrades.adapter = tradeAdapter

        // hizli dongu: yon/guven/likidasyon/RSI metni (bellek ici hesap, ag yok)
        lifecycleScope.launch {
            while (isActive) {
                refreshInfo()
                refreshRsiChart()
                delay(2000)
            }
        }

        // orta hizli dongu: Binance'in kendi mum verisini ceker (ag cagrisi)
        lifecycleScope.launch {
            while (isActive) {
                refreshCandles()
                delay(5000)
            }
        }

        // anlik alim-satim akisi
        lifecycleScope.launch {
            while (isActive) {
                refreshTrades()
                delay(3000)
            }
        }
    }

    private fun setupChartStyle() {
        binding.chart.description.isEnabled = false
        binding.chart.legend.isEnabled = false
        binding.chart.setBackgroundColor(Color.TRANSPARENT)
        binding.chart.axisRight.isEnabled = false
        binding.chart.xAxis.setDrawLabels(false)
        binding.chart.xAxis.setDrawGridLines(false)
        binding.chart.axisLeft.textColor = Color.parseColor("#848E9C")
        binding.chart.axisLeft.gridColor = Color.parseColor("#262B33")
        binding.chart.axisLeft.setDrawLimitLinesBehindData(true)

        binding.chartRsi.description.isEnabled = false
        binding.chartRsi.legend.isEnabled = false
        binding.chartRsi.setBackgroundColor(Color.TRANSPARENT)
        binding.chartRsi.axisRight.isEnabled = false
        binding.chartRsi.xAxis.setDrawLabels(false)
        binding.chartRsi.xAxis.setDrawGridLines(false)
        binding.chartRsi.axisLeft.axisMinimum = 0f
        binding.chartRsi.axisLeft.axisMaximum = 100f
        binding.chartRsi.axisLeft.textColor = Color.parseColor("#848E9C")
        binding.chartRsi.axisLeft.gridColor = Color.parseColor("#262B33")
        binding.chartRsi.axisLeft.addLimitLine(LimitLine(70f, "asiri alim").apply {
            lineColor = Color.parseColor("#F6465D"); lineWidth = 1f; textSize = 8f
            enableDashedLine(8f, 4f, 0f)
        })
        binding.chartRsi.axisLeft.addLimitLine(LimitLine(30f, "asiri satim").apply {
            lineColor = Color.parseColor("#0ECB81"); lineWidth = 1f; textSize = 8f
            enableDashedLine(8f, 4f, 0f)
        })
    }

    /** Binance'daki gibi ustte 1dk/5dk/15dk/30dk/1s/4s/1g/1h/1ay sekmeleri; birine basinca
     * secili sekme sarariyla vurgulanir ve grafik o zaman dilimiyle yeniden cizilir. */
    private fun setupIntervalTabs() {
        intervalTabViews.clear()
        binding.intervalTabs.removeAllViews()
        intervals.forEach { interval ->
            val tab = TextView(this).apply {
                text = interval.label
                textSize = 13f
                setPadding(28, 14, 28, 14)
                setOnClickListener {
                    selectedInterval = interval
                    highlightSelectedTab()
                    lifecycleScope.launch { refreshCandles() }
                }
            }
            intervalTabViews.add(tab)
            binding.intervalTabs.addView(tab)
        }
        highlightSelectedTab()
    }

    private fun highlightSelectedTab() {
        intervalTabViews.forEachIndexed { i, tab ->
            val selected = intervals[i] == selectedInterval
            tab.setTextColor(
                if (selected) Color.parseColor("#F0B90B") else Color.parseColor("#848E9C")
            )
            tab.setTypeface(null, if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        }
        binding.txtChartTimeframe.text = "${selectedInterval.label} mumlar (son ${selectedInterval.limit})"
    }

    /** Binance'daki RSI panelinin ayni sekilde: 0-100 araliginda osilator cizgisi,
     * 70 asiri alim / 30 asiri satim kesikli referans cizgileriyle. */
    private fun refreshRsiChart() {
        val monitor = MonitorHolder.instance ?: return
        val series = monitor.rsiSeries(symbol)
        if (series.isEmpty()) return
        val entries = series.mapIndexed { i, v -> Entry(i.toFloat(), v.toFloat()) }
        val dataSet = LineDataSet(entries, "RSI").apply {
            color = Color.parseColor("#F0B90B")
            setDrawCircles(false)
            setDrawValues(false)
            lineWidth = 1.8f
        }
        binding.chartRsi.data = LineData(dataSet)
        binding.chartRsi.invalidate()
    }

    private fun refreshInfo() {
        val monitor = MonitorHolder.instance
        if (monitor == null) {
            binding.txtPrice.text = ""
            binding.txtDirection.text = "Servis calismiyor, once Baslat'a bas"
            binding.txtDetail.text = ""
            binding.txtChartSignal.text = ""
            return
        }
        val (score, detail) = monitor.computeScore(symbol)
        val yon = if (score > 0) "OLASI AL" else "OLASI SAT"
        val guven = Math.abs(score) * 100
        val price = detail["mark_price"]
        val shortLiq = detail["short_liq"] ?: 0.0
        val longLiq = detail["long_liq"] ?: 0.0
        val topShortPct = detail["top_short_pct"]
        val fundingPct = detail["funding_pct"]
        val rsi = detail["rsi"]
        val oiChangePct = detail["oi_change_pct"]
        val takerRatio = detail["taker_ratio"]

        if (price != null) {
            binding.txtPrice.text = "$${"%,.4f".format(price)}"
            val prev = lastPrice
            if (prev != null && price != prev) {
                // Binance'daki gibi: fiyat yukari kirmizidan yesile, asagi tersine yanip soner
                binding.txtPrice.setTextColor(
                    if (price > prev) Color.parseColor("#0ECB81") else Color.parseColor("#F6465D")
                )
                binding.txtPrice.postDelayed({
                    binding.txtPrice.setTextColor(Color.parseColor("#F0B90B"))
                }, 700)
            }
            lastPrice = price
        } else {
            binding.txtPrice.text = "Fiyat bekleniyor..."
        }
        binding.txtDirection.text = "$yon  (%${"%.0f".format(guven)} guven)"

        val glowColor = if (score > 0) Color.parseColor("#0ECB81") else Color.parseColor("#F6465D")
        binding.txtDirection.background = GradientDrawable().apply {
            cornerRadius = 24f
            setColor(glowColor)
        }
        binding.txtDirection.elevation = 16f

        // grafigin kosesinde de ayni yon/guven kisa etiket olarak gorunsun
        binding.txtChartSignal.text = "$yon %${"%.0f".format(guven)}"
        binding.txtChartSignal.setTextColor(glowColor)

        binding.txtDetail.text = buildString {
            append("Son 5 dk short likidasyon: \$${"%,.0f".format(shortLiq)}\n")
            append("Son 5 dk long likidasyon: \$${"%,.0f".format(longLiq)}\n")
            if (topShortPct != null) append("Buyuk hesaplar: %${"%.0f".format(topShortPct)} short\n")
            if (fundingPct != null) append("Funding: %${"%.3f".format(fundingPct)}\n")
            if (oiChangePct != null) append("Acik pozisyon (5dk): %${"%.1f".format(oiChangePct)}\n")
            if (takerRatio != null) append("Taker al/sat orani: ${"%.2f".format(takerRatio)}\n")
            if (rsi != null) append("RSI: ${"%.0f".format(rsi)}\n")
        }
    }

    /** Binance'in /fapi/v1/klines ucundan son 100 mumu ceker, grafige mum olarak cizer,
     * uzerine son 5 dk'daki balina likidasyonlarini gerceklestigi fiyatta yatay cizgi yapar. */
    private suspend fun refreshCandles() {
        val monitor = MonitorHolder.instance ?: return
        val interval = selectedInterval
        val klines = withContext(Dispatchers.IO) {
            monitor.fetchKlines(symbol, interval.binanceInterval, interval.limit)
        }
        if (klines.isEmpty()) return

        val entries = klines.mapIndexed { i, k ->
            CandleEntry(i.toFloat(), k.high.toFloat(), k.low.toFloat(), k.open.toFloat(), k.close.toFloat())
        }
        val dataSet = CandleDataSet(entries, symbol).apply {
            shadowColor = Color.GRAY
            shadowWidth = 1f
            decreasingColor = Color.parseColor("#F6465D")
            decreasingPaintStyle = android.graphics.Paint.Style.FILL
            increasingColor = Color.parseColor("#0ECB81")
            increasingPaintStyle = android.graphics.Paint.Style.FILL
            neutralColor = Color.GRAY
            setDrawValues(false)
        }
        binding.chart.data = CandleData(dataSet)

        binding.chart.axisLeft.removeAllLimitLines()
        val events = monitor.liqHistory(symbol).sortedByDescending { it.valueUsd }.take(15)
        for (e in events) {
            val label = if (e.side == "SHORT_LIQ") "SHORT $${"%,.0f".format(e.valueUsd)}"
                        else "LONG $${"%,.0f".format(e.valueUsd)}"
            val color = if (e.side == "SHORT_LIQ") Color.parseColor("#0ECB81") else Color.parseColor("#F6465D")
            binding.chart.axisLeft.addLimitLine(LimitLine(e.price.toFloat(), label).apply {
                lineColor = color
                lineWidth = 1.5f
                textSize = 9f
            })
        }

        binding.chart.invalidate()
    }

    /** Binance'in /fapi/v1/trades ucundan son anlik alim-satim islemlerini ceker. */
    private suspend fun refreshTrades() {
        val monitor = MonitorHolder.instance ?: return
        val trades = withContext(Dispatchers.IO) { monitor.fetchRecentTrades(symbol, 30) }
        if (trades.isEmpty()) return
        tradeAdapter.clear()
        tradeAdapter.addAll(trades.map { t ->
            TradeRow(timeFmt.format(t.ts), t.price, t.qty, !t.isBuyerMaker)
        })
    }
}

data class TradeRow(val time: String, val price: Double, val qty: Double, val isBuy: Boolean)

/** Alici/satici islemini yesil/kirmizi renkle gosteren hizli liste satiri. */
class TradeRowAdapter(context: Context, private val rows: MutableList<TradeRow>) :
    ArrayAdapter<TradeRow>(context, 0, rows) {

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: LayoutInflater.from(context).inflate(R.layout.row_trade, parent, false)
        val row = rows[position]
        view.findViewById<TextView>(R.id.txtTradeTime).text = row.time
        val priceView = view.findViewById<TextView>(R.id.txtTradePrice)
        priceView.text = "%,.4f".format(row.price)
        priceView.setTextColor(
            if (row.isBuy) Color.parseColor("#0ECB81") else Color.parseColor("#F6465D")
        )
        view.findViewById<TextView>(R.id.txtTradeQty).text = "%,.3f".format(row.qty)
        return view
    }
}
