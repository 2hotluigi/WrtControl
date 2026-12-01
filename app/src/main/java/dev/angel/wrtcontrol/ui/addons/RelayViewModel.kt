package dev.angel.wrtcontrol.ui.addons

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.Txt
import dev.angel.wrtcontrol.UserFacing
import dev.angel.wrtcontrol.data.RelayClient
import dev.angel.wrtcontrol.data.RelayConfig
import dev.angel.wrtcontrol.data.RelayEngine
import dev.angel.wrtcontrol.data.RelayLink
import dev.angel.wrtcontrol.data.RouterRepository
import dev.angel.wrtcontrol.data.relayFailure
import dev.angel.wrtcontrol.txt
import dev.angel.wrtcontrol.ui.ChangeProgress
import dev.angel.wrtcontrol.ui.ChangeRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Resultado de "Comprobar": se llega al router por el relay, o por qué no. */
sealed interface RelayCheck {
    data object Running : RelayCheck

    data object Ok : RelayCheck

    data class Failed(val text: Txt) : RelayCheck
}

/**
 * La tarjeta del acceso por el servidor intermedio (relay/). [client] y [engine]: el cliente del
 * relay (null si la librería nativa no se carga: la tarjeta lo dice).
 */
class RelayViewModel(
    private val repo: RouterRepository,
    private val client: RelayClient?,
    private val engine: RelayEngine?,
    private val phoneName: String,
) : ViewModel() {

    val config: StateFlow<RelayConfig?> = repo.relay

    /** Un enlace de alta abierto con la app, esperando a que se confirme o se descarte. */
    val offer: StateFlow<RelayLink?> = repo.relayOffer

    val available: Boolean get() = client != null && engine != null

    private val changes = ChangeRunner(viewModelScope)

    val progress: ChangeProgress? get() = changes.current

    val busy: Boolean get() = changes.busy != null

    var error: Txt?
        get() = changes.error
        set(value) {
            changes.error = value
        }

    var check by mutableStateOf<RelayCheck?>(null)
        private set

    /** Da de alta el acceso con el enlace [link] (ver RouterRepository.enableRelay). */
    fun enable(link: RelayLink) {
        val client = client ?: return
        val engine = engine ?: return
        check = null
        changes.run(txt(R.string.relay_busy_enabling, link.host)) { repo.enableRelay(link, client, engine, phoneName) }
    }

    fun disable() {
        check = null
        changes.run(txt(R.string.relay_busy_disabling)) { repo.disableRelay() }
    }

    fun dismissOffer() = repo.offerRelay(null)

    /** ¿Se llega ahora a la web del router por el relay? (abre la conexión con el relay si no la hay). */
    fun runCheck() {
        val route = repo.transport?.relay ?: return
        check = RelayCheck.Running
        viewModelScope.launch {
            check = try {
                withContext(Dispatchers.IO) { route.check() }
                RelayCheck.Ok
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                RelayCheck.Failed((e as? UserFacing)?.text ?: relayFailure(e.message))
            }
        }
    }
}
