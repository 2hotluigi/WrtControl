package dev.angel.wrtcontrol.ui.addons

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.Txt
import dev.angel.wrtcontrol.data.RouterAccess
import dev.angel.wrtcontrol.data.RouterMonitor
import dev.angel.wrtcontrol.openwrt.DnsProvider
import dev.angel.wrtcontrol.openwrt.Interception
import dev.angel.wrtcontrol.txt
import dev.angel.wrtcontrol.ui.ChangeProgress
import dev.angel.wrtcontrol.ui.ChangeRunner
import dev.angel.wrtcontrol.ui.userMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Resultado de "¿Mi proveedor intercepta el DNS?". */
sealed interface InterceptionCheck {
    data object Running : InterceptionCheck

    data class Done(val result: Interception) : InterceptionCheck

    data class Failed(val text: Txt) : InterceptionCheck
}

/** Cambiar el DNS de internet de la casa (ver openwrt/InternetDns.kt). */
class DnsViewModel(private val router: RouterAccess, private val monitor: RouterMonitor) : ViewModel() {
    private val changes = ChangeRunner(viewModelScope)

    val progress: ChangeProgress? get() = changes.current

    var error: Txt?
        get() = changes.error
        set(value) {
            changes.error = value
        }

    var check by mutableStateOf<InterceptionCheck?>(null)
        private set

    /** [target] null: volver al DNS del proveedor de internet. */
    fun set(target: DnsProvider?) {
        val busy = target?.let { txt(R.string.dns_busy_provider, it.title) } ?: txt(R.string.dns_busy_isp)
        changes.run(busy, onFinished = { monitor.internetDns.refresh() }) {
            router.use { it.internetDns.set(target) }
        }
    }

    fun runCheck() {
        check = InterceptionCheck.Running
        viewModelScope.launch {
            check = try {
                router.use { it.internetDns.interception() }?.let { InterceptionCheck.Done(it) }
                    ?: InterceptionCheck.Failed(txt(R.string.dns_check_unavailable))
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                InterceptionCheck.Failed(e.userMessage())
            }
        }
    }
}
