package com.salman.whalemonitor

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.salman.whalemonitor.databinding.ActivityMainBinding
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var running = false
    private var currentSymbols: List<String> = emptyList()
    private lateinit var coinAdapter: ArrayAdapter<String>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        coinAdapter = ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, mutableListOf())
        binding.lvCoins.adapter = coinAdapter
        binding.lvCoins.setOnItemClickListener { _, _, position, _ ->
            currentSymbols.getOrNull(position)?.let { showDetail(it) }
        }

        binding.btnToggle.setOnClickListener {
            if (!running) startMonitor() else stopMonitor()
        }

        lifecycleScope.launch {
            AlertBus.events.collect { text ->
                binding.txtLog.append("$text\n")
            }
        }

        lifecycleScope.launch {
            while (isActive) {
                refreshCoinList()
                delay(5000)
            }
        }
    }

    private fun refreshCoinList() {
        val monitor = MonitorHolder.instance
        if (monitor == null) {
            coinAdapter.clear()
            coinAdapter.add("Once Baslat'a bas")
            currentSymbols = emptyList()
            return
        }
        val snapshot = monitor.snapshotScores()
        currentSymbols = snapshot.map { it.first }
        val rows = snapshot.map { (symbol, score, _) ->
            val yon = if (score > 0) "AL" else "SAT"
            "$symbol   $yon  %${"%.0f".format(Math.abs(score) * 100)}"
        }
        coinAdapter.clear()
        coinAdapter.addAll(rows)
    }

    private fun showDetail(symbol: String) {
        val monitor = MonitorHolder.instance ?: return
        val (score, detail) = monitor.computeScore(symbol)
        val yon = if (score > 0) "OLASI AL" else "OLASI SAT"
        val shortLiq = detail["short_liq"] ?: 0.0
        val longLiq = detail["long_liq"] ?: 0.0
        val topShortPct = detail["top_short_pct"]
        val fundingPct = detail["funding_pct"]

        val msg = buildString {
            append("Yon: $yon (%${"%.0f".format(Math.abs(score) * 100)} guven)\n\n")
            append("Son 5 dk short likidasyon: \$${"%,.0f".format(shortLiq)}\n")
            append("Son 5 dk long likidasyon: \$${"%,.0f".format(longLiq)}\n")
            if (topShortPct != null) append("Buyuk hesaplar: %${"%.0f".format(topShortPct)} short\n")
            if (fundingPct != null) append("Funding: %${"%.3f".format(fundingPct)}\n")
        }

        AlertDialog.Builder(this)
            .setTitle(symbol)
            .setMessage(msg)
            .setPositiveButton("Tamam", null)
            .show()
    }

    private fun startMonitor() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        ContextCompat.startForegroundService(this, Intent(this, WhaleMonitorService::class.java))
        running = true
        binding.btnToggle.text = "Durdur"
        Toast.makeText(this, "Baslatildi, coin listesi birkac saniyede dolacak", Toast.LENGTH_SHORT).show()
    }

    private fun stopMonitor() {
        stopService(Intent(this, WhaleMonitorService::class.java))
        running = false
        binding.btnToggle.text = "Baslat"
    }
}
