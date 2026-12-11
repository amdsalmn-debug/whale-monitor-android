package com.salman.whalemonitor

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.salman.whalemonitor.databinding.ActivityCoinDetailBinding
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Binance'daki coin ekrani gibi: tek coinin anlik fiyati + olasi al/sat sinyali,
 * her 2 saniyede guncellenir (dialog degil, canli ekran). */
class CoinDetailActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCoinDetailBinding
    private lateinit var symbol: String

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCoinDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)

        symbol = intent.getStringExtra("symbol") ?: run { finish(); return }
        binding.txtSymbol.text = symbol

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
    }
}
