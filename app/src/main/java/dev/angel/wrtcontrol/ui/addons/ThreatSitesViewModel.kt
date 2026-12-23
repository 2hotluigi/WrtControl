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

/** Encender y apagar el bloqueo de sitios peligrosos, y dejar pasar alguno (ver openwrt/ThreatSites.kt). */
class ThreatSitesViewModel(private val router: RouterAccess, private val monitor: RouterMonitor) : ViewModel() {
    private val changes = ChangeRunner(viewModelScope)

    val progress: ChangeProgress? get() = changes.current

    var error: Txt?
        get() = changes.error
        set(value) {
            changes.error = value
        }

    fun set(on: Boolean) {
        changes.run(txt(if (on) R.string.sites_busy_on else R.string.sites_busy_off), onFinished = { monitor.threatSites.refresh() }) {
            router.use { it.threatSites.set(on) }
        }
    }

    fun permit(site: String, allow: Boolean) {
        val label = txt(if (allow) R.string.sites_busy_allow else R.string.sites_busy_revoke, site)
        changes.run(label, onFinished = { monitor.threatSites.refresh() }) { router.use { it.threatSites.permit(site, allow) } }
    }
}
