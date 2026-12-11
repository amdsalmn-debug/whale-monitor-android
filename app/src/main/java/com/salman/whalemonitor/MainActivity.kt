package com.salman.whalemonitor

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.TextView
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

data class CoinRow(val symbol: String, val yon: String, val confidencePct: Int)

/** Binance'in yesil/kirmizi renklerini kullanan hizli liste satiri (dialog yok, direkt renk). */
class CoinRowAdapter(context: Context, private val rows: MutableList<CoinRow>) :
    ArrayAdapter<CoinRow>(context, 0, rows) {

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: LayoutInflater.from(context).inflate(R.layout.row_coin, parent, false)
        val row = rows[position]
        view.findViewById<TextView>(R.id.txtRowSymbol).text = row.symbol
        val signalView = view.findViewById<TextView>(R.id.txtRowSignal)
        signalView.text = "${row.yon}  %${row.confidencePct}"
        signalView.setTextColor(
            if (row.yon == "AL") Color.parseColor("#0ECB81") else Color.parseColor("#F6465D")
        )
        return view
    }
}

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var running = false
    private var currentSymbols: List<String> = emptyList()
    private var lastSnapshot: List<Triple<String, Double, Map<String, Double?>>> = emptyList()
    private var searchQuery: String = ""
    private lateinit var coinAdapter: CoinRowAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        coinAdapter = CoinRowAdapter(this, mutableListOf())
        binding.lvCoins.adapter = coinAdapter
        binding.lvCoins.setOnItemClickListener { _, _, position, _ ->
            currentSymbols.getOrNull(position)?.let { openDetail(it) }
        }

        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString()?.trim() ?: ""
                applyFilter()
            }
        })

        binding.btnToggle.setOnClickListener {
            if (!running) startMonitor() else stopMonitor()
        }

        lifecycleScope.launch {
            AlertBus.events.collect { text ->
                binding.txtLog.append("$text\n")
            }
        }

        // uygulama acikken guclu sinyal/ani hareket oldugunda anlik ekran popup'i
        // - ekrani kapatip bekletmesin diye 8sn sonra kendiliginden kapanir
        // - "Coine Git" ile direkt o coinin detayina girilebilir
        lifecycleScope.launch {
            AlertBus.alerts.collect { text ->
                val symbol = text.substringBefore(":").trim()
                val dialog = AlertDialog.Builder(this@MainActivity)
                    .setTitle("Ani Sinyal")
                    .setMessage(text)
                    .setPositiveButton("Coine Git") { _, _ -> openDetail(symbol) }
                    .setNegativeButton("Kapat", null)
                    .show()
                launch {
                    delay(8000)
                    if (dialog.isShowing) dialog.dismiss()
                }
            }
        }

        lifecycleScope.launch {
            while (isActive) {
                refreshCoinList()
                delay(2000) // hizli guncelleme
            }
        }
    }

    private fun refreshCoinList() {
        val monitor = MonitorHolder.instance
        if (monitor == null) {
            coinAdapter.clear()
            currentSymbols = emptyList()
            lastSnapshot = emptyList()
            return
        }
        lastSnapshot = monitor.snapshotScores()
        applyFilter()
    }

    private fun applyFilter() {
        if (lastSnapshot.isEmpty()) return
        val filtered = if (searchQuery.isEmpty()) {
            lastSnapshot
        } else {
            lastSnapshot.filter { it.first.contains(searchQuery, ignoreCase = true) }
        }
        currentSymbols = filtered.map { it.first }
        val rows = filtered.map { (symbol, score, _) ->
            val yon = if (score > 0) "AL" else "SAT"
            CoinRow(symbol, yon, (Math.abs(score) * 100).toInt())
        }
        coinAdapter.clear()
        coinAdapter.addAll(rows)
    }

    private fun openDetail(symbol: String) {
        startActivity(Intent(this, CoinDetailActivity::class.java).putExtra("symbol", symbol))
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
