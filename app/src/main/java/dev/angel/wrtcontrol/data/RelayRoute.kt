package dev.angel.wrtcontrol.data

import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.txt
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

/** El cliente del relay (tunnel/relay.go); las pruebas usan uno falso. */
interface RelayEngine {
    /** Entra en el relay como este teléfono y abre el puerto local hacia la web del router. */
    fun start(config: RelayConfig): RelayHandle
}

interface RelayHandle {
    /** Puerto de 127.0.0.1 que lleva, por el relay, a la web del router. */
    val localPort: Int

    /** Falla (con el texto del relay) si ahora no se llega a la web del router por él. */
    fun check()

    fun stop()
}

/**
 * Por dónde van las conexiones al router con el acceso del relay (ver RelayConfig.kt): en casa,
 * directas; si el router no contesta en su dirección de casa (o el teléfono no está en una red
 * local), por el relay. Las dos van por HTTPS con el certificado del router fijado (PinnedTls.kt),
 * así que en casa también se comprueba que es nuestro router.
 *
 * Saber si el router está en casa cuesta una conexión: el resultado se recuerda [homeCacheMs].
 */
class RelayRoute(
    private val engine: RelayEngine?,
    private val onLocalNetwork: () -> Boolean,
    private val homeTimeoutMs: Int = HOME_TIMEOUT_MS,
    private val homeCacheMs: Long = HOME_CACHE_MS,
    private val idleMs: Long = IDLE_MS,
    private val now: () -> Long = System::currentTimeMillis,
    /** ¿Contesta algo en esa dirección? (las pruebas lo simulan). */
    private val reachable: (InetSocketAddress, Int) -> Boolean = ::tcpReachable,
) {
    @Volatile
    var config: RelayConfig? = null
        set(value) {
            if (field != value) {
                field = value
                stop()
            }
        }

    @Volatile
    private var handle: RelayHandle? = null

    @Volatile
    private var lastUse = 0L

    /** La dirección de casa y si contestó, con cuándo se miró. */
    @Volatile
    private var home: Triple<InetSocketAddress, Boolean, Long>? = null

    private val lock = Any()

    /** ¿Va ahora por el relay? */
    val viaRelay: Boolean get() = handle != null

    /**
     * A dónde conectar para llegar a [endpoint] (la dirección de casa del router): ella misma si
     * contesta, o el puerto local del relay. Falla con [TunnelUnavailableException] si tampoco hay
     * relay. [directOnly]: solo directo (al quitar el acceso desde este teléfono).
     */
    fun route(endpoint: InetSocketAddress, directOnly: Boolean): InetSocketAddress {
        val cfg = config
        if (cfg != null && !directOnly) lastUse = now()
        return when {
            cfg == null || directOnly -> endpoint
            onLocalNetwork() && atHome(endpoint) -> endpoint
            else -> InetSocketAddress(RouterTransport.LOOPBACK_V4, start(cfg).localPort)
        }
    }

    private fun atHome(endpoint: InetSocketAddress): Boolean {
        val cached = home
        if (cached != null && cached.first == endpoint && now() - cached.third < homeCacheMs) return cached.second
        val ok = !endpoint.isUnresolved && reachable(endpoint, homeTimeoutMs)
        home = Triple(endpoint, ok, now())
        return ok
    }

    private fun start(cfg: RelayConfig): RelayHandle = synchronized(lock) {
        handle?.let { return it }
        val engine = engine ?: throw TunnelUnavailableException(txt(R.string.router_tunnel_missing))
        val h = try {
            engine.start(cfg)
        } catch (e: IOException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            throw TunnelUnavailableException(relayFailure(e.message)).apply { initCause(e) }
        }
        if (config != cfg) {
            runCatching { h.stop() }
            throw TunnelUnavailableException(txt(R.string.router_tunnel_changed))
        }
        handle = h
        h
    }

    /**
     * ¿Se llega a la web del router por el relay? Abre la conexión con el relay si no la hay y
     * falla con el motivo si no (ver RelayHandle.check). Sin relay configurado, no hace nada.
     */
    fun check() {
        val cfg = config ?: return
        lastUse = now()
        start(cfg).check()
    }

    /** Se olvida si el router estaba en casa (p. ej. cambió la red del teléfono). */
    fun forgetHome() {
        home = null
    }

    /** Quita la conexión con el relay si lleva [idleMs] sin usarse. */
    fun stopIfIdle() {
        if (handle != null && now() - lastUse > idleMs) stop()
    }

    fun stop() {
        val h = synchronized(lock) { handle.also { handle = null } }
        runCatching { h?.stop() }
        home = null
    }

    companion object {
        /** Lo que se espera a que conteste el router en casa antes de ir por el relay. */
        const val HOME_TIMEOUT_MS = 1_200
        const val HOME_CACHE_MS = 30_000L
        const val IDLE_MS = 90_000L
    }
}

private fun tcpReachable(address: InetSocketAddress, timeoutMs: Int): Boolean = try {
    Socket().use { it.connect(address, timeoutMs) }
    true
} catch (_: IOException) {
    false
}

/** Lo que dice el cliente del relay al fallar (sus textos son estables, ver tunnel/relay.go). */
internal fun relayFailure(message: String?) = when {
    message == null -> txt(R.string.relay_unavailable)
    "relay_host_key" in message -> txt(R.string.relay_error_phone_host_key)
    "relay_rejected" in message -> txt(R.string.relay_error_phone_rejected)
    "relay_router_offline" in message -> txt(R.string.relay_error_router_offline)
    "relay_invalid_code" in message -> txt(R.string.relay_error_code)
    "relay_invalid_key" in message -> txt(R.string.relay_error_key)
    else -> txt(R.string.relay_unavailable)
}
