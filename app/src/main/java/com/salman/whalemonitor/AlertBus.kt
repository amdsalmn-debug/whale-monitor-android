package com.salman.whalemonitor

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** Servis ile ekran arasinda uyari metinlerini tasiyan basit kanal. */
object AlertBus {
    private val _events = MutableSharedFlow<String>(replay = 30, extraBufferCapacity = 30)
    val events = _events.asSharedFlow()

    suspend fun emit(text: String) {
        _events.emit(text)
    }
}
