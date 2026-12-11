package com.salman.whalemonitor

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.github.mikephil.charting.components.LimitLine
import com.github.mikephil.charting.data.CandleData
import com.github.mikephil.charting.data.CandleDataSet
import com.github.mikephil.charting.data.CandleEntry
import com.salman.whalemonitor.databinding.ActivityCoinDetailBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Binance'daki coin ekrani gibi: Binance'in kendi mum (candlestick) verisiyle
 * gercek fiyat grafigi, uzerinde balina likidasyon seviyeleri (yesil=short, kirmizi=long),
 * altinda olasi al/sat sinyali - her 2 saniyede guncellenir, dialog degil canli ekran. */
class CoinDetailActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCoinDetailBinding
    private lateinit var symbol: String

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCoinDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)

        symbol = intent.getStringExtra("symbol") ?: run { finish(); return }
        binding.txtSymbol.text = symbol

        binding.chart.description.isEnabled = false
        binding.chart.legend.isEnabled = false
        binding.chart.axisRight.isEnabled = false
        binding.chart.xAxis.setDrawLabels(false)

        // hizli dongu: yon/guven/likidasyon metni (sadece bellek ici hesap, ag yok)
        lifecycleScope.launch {
            while (isActive) {
                refreshInfo()
                delay(2000)
            }
        }

        // yavas dongu: Binance'in kendi mum verisini ceker (ag cagrisi)
        lifecycleScope.launch {
            while (isActive) {
                refreshCandles()
                delay(5000)
            }
        }
    }

    private fun refreshInfo() {
        val monitor = MonitorHolder.instance
        if (monitor == null) {
            binding.txtPrice.text = ""
            binding.txtDirection.text = "Servis calismiyor, once Baslat'a bas"
            binding.txtDetail.text = ""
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

        binding.txtPrice.text = if (price != null) "$${"%,.4f".format(price)}" else "Fiyat bekleniyor..."
        binding.txtDirection.text = "$yon  (%${"%.0f".format(guven)} guven)"
        val glowColor = if (score > 0) Color.parseColor("#0ECB81") else Color.parseColor("#F6465D")
        binding.txtDirection.background = GradientDrawable().apply {
            cornerRadius = 24f
            setColor(glowColor)
        }
        binding.txtDirection.elevation = 16f
        binding.txtDetail.text = buildString {
            append("Son 5 dk short likidasyon: \$${"%,.0f".format(shortLiq)}\n")
            append("Son 5 dk long likidasyon: \$${"%,.0f".format(longLiq)}\n")
            if (topShortPct != null) append("Buyuk hesaplar: %${"%.0f".format(topShortPct)} short\n")
            if (fundingPct != null) append("Funding: %${"%.3f".format(fundingPct)}\n")
        }
    }

    /** Binance'in /fapi/v1/klines ucundan son 100 mumu ceker, grafige mum olarak cizer,
     * uzerine son 5 dk'daki balina likidasyonlarini gerceklestigi fiyatta yatay cizgi yapar. */
    private suspend fun refreshCandles() {
        val monitor = MonitorHolder.instance ?: return
        val klines = withContext(Dispatchers.IO) { monitor.fetchKlines(symbol, "1m", 100) }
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
}
