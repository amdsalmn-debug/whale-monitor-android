package com.salman.whalemonitor

/** Servis calisirken BinanceMonitor'a ekrandan (MainActivity) erismek icin kopru. */
object MonitorHolder {
    @Volatile var instance: BinanceMonitor? = null
}
