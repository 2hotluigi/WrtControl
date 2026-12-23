package dev.angel.wrtcontrol.ui.addons

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.Txt
import dev.angel.wrtcontrol.data.RouterAccess
import dev.angel.wrtcontrol.data.RouterMonitor
import dev.angel.wrtcontrol.txt
import dev.angel.wrtcontrol.ui.ChangeProgress
import dev.angel.wrtcontrol.ui.ChangeRunner

/** Encender, apagar e instalar la protección contra amenazas (ver openwrt/Threats.kt). */
class ThreatsViewModel(private val router: RouterAccess, private val monitor: RouterMonitor) : ViewModel() {
    private val changes = ChangeRunner(viewModelScope)

    val progress: ChangeProgress? get() = changes.current

    var error: Txt?
        get() = changes.error
        set(value) {
            changes.error = value
        }

    fun set(on: Boolean) {
        changes.run(txt(if (on) R.string.threats_busy_on else R.string.threats_busy_off), onFinished = { monitor.threats.refresh() }) {
            router.use { it.threats.set(on) }
        }
    }

    /** Instala banIP y, si sale bien, lo enciende. */
    fun install() {
        val refresh = {
            monitor.threats.refresh()
            monitor.packages.refresh()
        }
        changes.run(txt(R.string.threats_busy_installing), onFinished = refresh) {
            router.use {
                it.threats.install()
                it.threats.set(true)
            }
        }
    }
}
