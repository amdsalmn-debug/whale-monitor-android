package com.salman.whalemonitor

import android.graphics.Color
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.github.mikephil.charting.components.LimitLine
import com.github.mikephil.charting.data.Entry
import com.github.mikephil.charting.data.LineData
import com.github.mikephil.charting.data.LineDataSet
import com.salman.whalemonitor.databinding.ActivityCoinDetailBinding
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Binance'daki coin ekrani gibi: tek coinin anlik fiyati + olasi al/sat sinyali,
 * altinda fiyat grafigi ve grafik uzerinde balina likidasyon noktalari,
 * her 2 saniyede guncellenir (dialog degil, canli ekran). */
class CoinDetailActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCoinDetailBinding
    private lateinit var symbol: String

    private val priceEntries = mutableListOf<Entry>()
    private var tickIndex = 0f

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

        lifecycleScope.launch {
            while (isActive) {
                refresh()
                delay(2000)
            }
        }
    }

    private fun refresh() {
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
        binding.txtDetail.text = buildString {
            append("Son 5 dk short likidasyon: \$${"%,.0f".format(shortLiq)}\n")
            append("Son 5 dk long likidasyon: \$${"%,.0f".format(longLiq)}\n")
            if (topShortPct != null) append("Buyuk hesaplar: %${"%.0f".format(topShortPct)} short\n")
            if (fundingPct != null) append("Funding: %${"%.3f".format(fundingPct)}\n")
        }

        if (price != null) updateChart(price, monitor)
    }

    /** Fiyat cizgisini bir tik ileri tasir; son 5 dk'daki tum balina likidasyonlarini
     * gerceklestigi fiyat seviyesinde yatay cizgi olarak isaretler
     * (yesil=short likidasyon, kirmizi=long likidasyon) - "nerede yigilma var" gorunur. */
    private fun updateChart(price: Double, monitor: BinanceMonitor) {
        priceEntries.add(Entry(tickIndex, price.toFloat()))
        if (priceEntries.size > 90) priceEntries.removeAt(0) // yaklasik son 3 dk
        tickIndex += 1f

        val dataSet = LineDataSet(priceEntries, symbol).apply {
            color = Color.parseColor("#2962FF")
            setDrawCircles(false)
            setDrawValues(false)
            lineWidth = 2f
        }
        binding.chart.data = LineData(dataSet)

        binding.chart.axisLeft.removeAllLimitLines()
        val events = monitor.liqHistory(symbol).sortedByDescending { it.valueUsd }.take(15)
        for (e in events) {
            val label = if (e.side == "SHORT_LIQ") "SHORT $${"%,.0f".format(e.valueUsd)}"
                        else "LONG $${"%,.0f".format(e.valueUsd)}"
            val color = if (e.side == "SHORT_LIQ") Color.parseColor("#00C853") else Color.parseColor("#D50000")
            binding.chart.axisLeft.addLimitLine(LimitLine(e.price.toFloat(), label).apply {
                lineColor = color
                lineWidth = 1.5f
                textSize = 9f
            })
        }

        binding.chart.invalidate()
    }
}
