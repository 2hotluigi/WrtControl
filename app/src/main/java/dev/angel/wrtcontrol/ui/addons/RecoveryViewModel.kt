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

/** Encender y apagar que el router recupere internet solo (ver openwrt/Recovery.kt). */
class RecoveryViewModel(private val router: RouterAccess, private val monitor: RouterMonitor) : ViewModel() {
    private val changes = ChangeRunner(viewModelScope)

    val progress: ChangeProgress? get() = changes.current

    var error: Txt?
        get() = changes.error
        set(value) {
            changes.error = value
        }

    fun set(on: Boolean) {
        changes.run(txt(if (on) R.string.recover_busy_on else R.string.recover_busy_off), onFinished = { monitor.recovery.refresh() }) {
            router.use { it.recovery.set(on) }
        }
    }
}
