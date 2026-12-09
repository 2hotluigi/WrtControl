package dev.angel.wrtcontrol.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.Txt
import dev.angel.wrtcontrol.data.RouterAccess
import dev.angel.wrtcontrol.data.RouterMonitor
import dev.angel.wrtcontrol.txt
import dev.angel.wrtcontrol.ui.ChangeProgress
import dev.angel.wrtcontrol.ui.ChangeRunner

/** Apagar o encender las luces del router (ver openwrt/Leds.kt). */
class LightsViewModel(private val router: RouterAccess, private val monitor: RouterMonitor) : ViewModel() {
    private val changes = ChangeRunner(viewModelScope)

    val progress: ChangeProgress? get() = changes.current

    val error: Txt? get() = changes.error

    fun set(on: Boolean) {
        val label = txt(if (on) R.string.lights_busy_on else R.string.lights_busy_off)
        changes.run(label, onFinished = { monitor.lights.refresh() }) {
            router.use { it.leds.set(off = !on) }
        }
    }
}
