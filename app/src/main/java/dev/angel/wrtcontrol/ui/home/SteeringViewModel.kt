package dev.angel.wrtcontrol.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.Txt
import dev.angel.wrtcontrol.data.RouterAccess
import dev.angel.wrtcontrol.data.RouterMonitor
import dev.angel.wrtcontrol.openwrt.Steering
import dev.angel.wrtcontrol.txt
import dev.angel.wrtcontrol.ui.ChangeProgress
import dev.angel.wrtcontrol.ui.ChangeRunner

/** Cambiar cuánto reparte el router el tráfico entre los núcleos (ver openwrt/PacketSteering.kt). */
class SteeringViewModel(private val router: RouterAccess, private val monitor: RouterMonitor) : ViewModel() {
    private val changes = ChangeRunner(viewModelScope)

    val progress: ChangeProgress? get() = changes.current

    val error: Txt? get() = changes.error

    fun set(value: Steering) {
        changes.run(txt(R.string.steering_busy), onFinished = { monitor.steering.refresh() }) {
            router.use { it.steering.set(value) }
        }
    }
}
