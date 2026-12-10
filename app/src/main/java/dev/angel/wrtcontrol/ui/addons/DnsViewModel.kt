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
import dev.angel.wrtcontrol.openwrt.DnsChoice
import dev.angel.wrtcontrol.openwrt.DnsProtocol
import dev.angel.wrtcontrol.openwrt.DnsProvider
import dev.angel.wrtcontrol.openwrt.Interception
import dev.angel.wrtcontrol.openwrt.PackageTool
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
    fun set(target: DnsChoice.Provider?) {
        val busy = when {
            target == null -> txt(R.string.dns_busy_isp)
            target.protocol == DnsProtocol.Https -> txt(R.string.dns_busy_https, target.provider.title)
            else -> txt(R.string.dns_busy_provider, target.provider.title)
        }
        changes.run(busy, onFinished = { monitor.internetDns.refresh() }) {
            router.use { it.internetDns.set(target) }
        }
    }

    /** Instala https-dns-proxy y, si sale bien, cifra el DNS con [provider]. */
    fun installDoh(tool: PackageTool, provider: DnsProvider) {
        changes.run(txt(R.string.dns_busy_installing), onFinished = { monitor.internetDns.refresh(); monitor.packages.refresh() }) {
            router.use {
                it.internetDns.installDoh(tool)
                it.internetDns.set(DnsChoice.Provider(provider, DnsProtocol.Https))
            }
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
