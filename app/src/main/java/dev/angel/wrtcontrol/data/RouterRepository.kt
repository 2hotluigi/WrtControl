package dev.angel.wrtcontrol.data

import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.Txt
import dev.angel.wrtcontrol.UserFacingException
import dev.angel.wrtcontrol.describeError
import dev.angel.wrtcontrol.openwrt.Feature
import dev.angel.wrtcontrol.openwrt.OpenWrtApi
import dev.angel.wrtcontrol.txt
import dev.angel.wrtcontrol.ubus.Credentials
import dev.angel.wrtcontrol.ubus.UbusClient
import dev.angel.wrtcontrol.ubus.UbusException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import kotlin.time.Duration

sealed interface Connection {
    data object Loading : Connection

    /** Sin router conectado. Se rellenan los últimos datos usados para facilitar la reconexión. */
    data class SignedOut(
        val notice: Txt? = null,
        val lastAddress: String? = null,
        val lastUsername: String? = null,
    ) : Connection

    /**
     * [emptyPassword]: el router acepta entrar sin contraseña, así que cualquiera en la red puede cambiarlo.
     * [needsSetup]: es la primera vez que este teléfono entra en este router: toca la puesta en marcha.
     */
    data class SignedIn(
        val address: String,
        val username: String,
        val emptyPassword: Boolean = false,
        val needsSetup: Boolean = false,
    ) : Connection
}

/** Punto único de acceso al router: conexión, credenciales guardadas, API y lo que se lee de él. */
class RouterRepository(
    /** Vive lo que la app: en él se lee del router y se apunta lo que se va sabiendo. */
    scope: CoroutineScope,
    private val store: RouterStore,
    private val http: OkHttpClient,
    /** Camino hasta el router: directo en casa, por el acceso remoto fuera. */
    val transport: RouterTransport? = null,
    /** Para avisar al proveedor del DNS dinámico por internet (no por el túnel). */
    private val ddnsHttp: dev.angel.wrtcontrol.addons.DdnsHttp? = null,
    /** Los datos móviles, para probar el acceso remoto desde fuera sin salir de casa. */
    val outside: dev.angel.wrtcontrol.addons.OutsideNetwork? = null,
    /** Cómo se le cuenta al usuario un fallo al leer del router. */
    describe: (Throwable) -> Txt = ::describeError,
    /** Reloj en milisegundos que no retrocede. */
    clock: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
) : RouterAccess {
    private val _state = MutableStateFlow<Connection>(Connection.Loading)
    val state: StateFlow<Connection> = _state.asStateFlow()

    /** Lo que se lee del router para enseñarlo, compartido entre las pantallas. */
    val monitor = RouterMonitor(scope, this, describe, clock)

    private val _tunnel = MutableStateFlow<TunnelConfig?>(null)

    /** Acceso remoto de este teléfono al router conectado, si lo tiene y ya se sabe qué router es. */
    val tunnel: StateFlow<TunnelConfig?> = _tunnel.asStateFlow()

    private val _relay = MutableStateFlow<RelayConfig?>(null)

    /** Acceso por el servidor intermedio de este teléfono al router conectado, si lo tiene. */
    val relay: StateFlow<RelayConfig?> = _relay.asStateFlow()

    private val _relayOffer = MutableStateFlow<RelayLink?>(null)

    /** Un enlace de alta del relay que se abrió con la app, mientras no se use ni se descarte. */
    val relayOffer: StateFlow<RelayLink?> = _relayOffer.asStateFlow()

    private val _pairing = MutableStateFlow<PairingLink?>(null)

    /** El router que otro teléfono le pasó a este con su código QR, mientras no se haya entrado en él. */
    val pairing: StateFlow<PairingLink?> = _pairing.asStateFlow()

    @Volatile
    private var api: OpenWrtApi? = null

    @Volatile
    private var client: UbusClient? = null

    /**
     * Identificador del router conectado (modelo y MAC de la LAN), cuando se conoce. El acceso remoto
     * guardado solo se usa con el router para el que se creó.
     */
    @Volatile
    var routerId: String? = null
        private set

    init {
        // Aparte de las lecturas: qué router es y por dónde se llega a él desde fuera.
        scope.followRouter(
            monitor,
            onIdentified = ::rememberRouterId,
            onAddresses = ::refreshTunnelAddresses,
            onInUse = { features -> features.forEach { markVerified(it) } },
        )
    }

    /** Al arrancar la app: si hay un router guardado con contraseña, se entra directamente. */
    suspend fun restore() {
        val saved = store.load()
        if (saved?.password == null) {
            _state.value = Connection.SignedOut(lastAddress = saved?.address, lastUsername = saved?.username)
            return
        }
        // El login real se hace en la primera llamada (UbusClient renueva la sesión solo).
        routerId = saved.routerId
        // Ya hay un router guardado: un código escaneado no lo sustituye.
        _pairing.value = null
        useTunnel(tunnelFor(saved.address, saved.routerId))
        val relay = relayFor(saved.address, saved.routerId).also(::useRelay)
        open(UbusClient(endpointFor(saved.address, relay), http, Credentials(saved.username, saved.password)))
        // Quien ya venía usando la app con este router no necesita que se lo presenten.
        store.setSetupDone(saved.address)
        _state.value = Connection.SignedIn(saved.address, saved.username, saved.password.isEmpty())
    }

    /**
     * Otro teléfono le pasó a este la dirección de su router (ver Pairing.kt). Solo sirve para
     * rellenar la pantalla de conexión: si ya se está dentro de un router, no cambia nada.
     */
    fun offerPairing(link: PairingLink) {
        if (_state.value !is Connection.SignedIn) _pairing.value = link
    }

    /** Prueba las credenciales contra el router y, si funcionan, las guarda. */
    suspend fun connect(address: String, username: String, password: String) {
        // Si ya se conocía este router, se entra por su acceso remoto (que comprueba que es él).
        val known = store.load()?.takeIf { it.address == address.trim() }?.routerId
        useTunnel(tunnelFor(address.trim(), known))
        val endpoint = endpointFor(address, relayFor(address.trim(), known).also(::useRelay))
        val newClient = UbusClient(endpoint, http)
        newClient.login(Credentials(username, password))
        val id = try {
            OpenWrtApi(newClient).routerId()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        store.save(SavedRouter(address.trim(), username, password, id ?: known))
        routerId = id ?: known
        if (id != null && id != known) useTunnel(tunnelFor(address.trim(), id))
        open(newClient)
        val needsSetup = !store.setupDone(address.trim())
        _state.value = Connection.SignedIn(address.trim(), username, password.isEmpty(), needsSetup)
        // Después de entrar: si se quitara antes, la pantalla de conexión empezaría de nuevo un instante.
        _pairing.value = null
    }

    /** La puesta en marcha de este router ya está hecha (o el usuario la saltó): no se vuelve a ofrecer. */
    suspend fun finishSetup() {
        val signed = _state.value as? Connection.SignedIn ?: return
        store.setSetupDone(signed.address)
        _state.value = signed.copy(needsSetup = false)
    }

    suspend fun signOut(notice: Txt? = null) {
        useTunnel(null)
        useRelay(null)
        routerId = null
        client?.forget()
        client = null
        api = null
        monitor.reset()
        store.forgetPassword()
        val saved = store.load()
        _state.value = Connection.SignedOut(notice, saved?.address, saved?.username)
    }

    /**
     * El router conectado está volviendo a como salió de fábrica (ver openwrt/RouterPower.kt): lo
     * que este teléfono guardaba de él ya no vale. Se borra su acceso remoto (el router olvida su
     * lado), se vuelve a ofrecer la puesta en marcha y se sale con [notice]. La copia de los perfiles
     * se conserva: al volver a entrar, la app ofrece ponerlos otra vez.
     */
    suspend fun forgetAfterReset(notice: Txt) {
        val signed = _state.value as? Connection.SignedIn ?: return
        val id = routerId
        if (id != null) store.saveTunnel(signed.address, id, null)
        if (id != null) store.saveRelay(signed.address, id, null)
        store.forgetAfterReset(signed.address, verifiedKey = signed.address + "|" + id)
        signOut(notice)
    }

    /**
     * Ejecuta [block] con la API del router. Si el router ya no acepta las credenciales
     * guardadas (p. ej. cambiaron la contraseña), cierra la sesión y avisa al usuario.
     */
    override suspend fun <T> use(block: suspend (OpenWrtApi) -> T): T {
        val current = api ?: throw UbusException.SessionExpired()
        try {
            return block(current)
        } catch (e: UbusException) {
            // Solo si la sesión que falló sigue siendo la de ahora: una lectura que venía de la
            // anterior (se salió, o se entró en otro router) no cierra la nueva.
            val notice = when (e) {
                is UbusException.AuthFailed -> R.string.router_saved_password_rejected
                is UbusException.SessionExpired -> R.string.router_session_ended
                else -> null
            }
            if (notice != null && api === current) signOut(txt(notice))
            throw e
        }
    }

    /**
     * Pone [newPassword] al usuario conectado (luci.setPassword, como LuCI) y la guarda. La
     * sesión sigue abierta; los inicios de sesión siguientes usan la nueva.
     */
    suspend fun changePassword(newPassword: String) {
        val signed = _state.value as? Connection.SignedIn ?: throw UbusException.SessionExpired()
        val current = client ?: throw UbusException.SessionExpired()
        use { it.setPassword(signed.username, newPassword) }
        // En cuanto el router la acepta, se usa y se guarda: si lo siguiente falla, la app ya tiene la buena.
        current.updateCredentials(Credentials(signed.username, newPassword))
        store.save(SavedRouter(signed.address, signed.username, newPassword))
        _state.value = signed.copy(emptyPassword = newPassword.isEmpty())
        try {
            current.login(Credentials(signed.username, newPassword))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // La sesión actual sigue valiendo; el siguiente inicio de sesión ya usa la nueva.
        }
    }

    /** Copia de los perfiles de este router; [router] distingue routers con la misma dirección (el modelo). */
    suspend fun loadBackup(router: String): String? =
        (_state.value as? Connection.SignedIn)?.let { store.loadBackup(it.address + "|" + router) }

    suspend fun saveBackup(router: String, json: String?) {
        (_state.value as? Connection.SignedIn)?.let { store.saveBackup(it.address + "|" + router, json) }
    }

    /** ¿Hay una copia pendiente de restaurar o descartar? Mientras tanto no se sustituye. */
    suspend fun backupPending(router: String): Boolean =
        (_state.value as? Connection.SignedIn)?.let { store.backupPending(it.address + "|" + router) } ?: false

    suspend fun setBackupPending(router: String, pending: Boolean) {
        (_state.value as? Connection.SignedIn)?.let { store.setBackupPending(it.address + "|" + router, pending) }
    }

    /**
     * Apunta el identificador del router conectado (se averigua con la primera lectura de la
     * sesión). Si cambia, el acceso remoto que se use es el de este router.
     */
    suspend fun rememberRouterId(id: String) {
        val signed = _state.value as? Connection.SignedIn ?: return
        if (id == routerId) return
        routerId = id
        store.saveRouterId(id)
        useTunnel(tunnelFor(signed.address, id))
    }

    /**
     * Las funciones que se han visto funcionando en el router [router] (el de `monitor.identity`)
     * desde este teléfono: "funciona aquí" en Estado (ver [markVerified]).
     */
    fun verifiedFeatures(router: String): Flow<Set<Feature>> {
        val signed = _state.value as? Connection.SignedIn ?: return flowOf(emptySet())
        return store.verified(signed.address + "|" + router).map { names -> Feature.entries.filter { it.name in names }.toSet() }
    }

    /**
     * Apunta que [feature] funciona en el router conectado. Se llama cuando un cambio que la activa
     * terminó bien (el router lo aplicó, la app comprobó que funcionaba y lo confirmó) y cuando una
     * lectura la ve en marcha (ver addons/InUse.kt y parental/Verified.kt). Si no se sabe qué
     * router es, no se apunta (no es parte del cambio: nunca falla).
     */
    suspend fun markVerified(feature: Feature) {
        val signed = _state.value as? Connection.SignedIn ?: return
        try {
            store.addVerified(signed.address + "|" + monitor.identity.fresh(Duration.INFINITE), feature.name)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
            // Sin saber qué router es, mejor no apuntar nada que apuntarlo en otro.
        }
    }

    /** Acceso remoto de este teléfono al router conectado (ver [TunnelConfig]), si se sabe cuál es. */
    suspend fun loadTunnel(): TunnelConfig? {
        val signed = _state.value as? Connection.SignedIn ?: return null
        return tunnelFor(signed.address, routerId)
    }

    /** Guarda (o, con null, borra) el acceso remoto del router [routerId] conectado. */
    suspend fun saveTunnel(routerId: String, config: TunnelConfig?) {
        val signed = _state.value as? Connection.SignedIn ?: return
        require(config == null || config.routerId == routerId)
        store.saveTunnel(signed.address, routerId, config?.toJson())
        if (routerId == this.routerId) useTunnel(config)
    }

    /**
     * Mantiene al día dónde buscar el router fuera de casa: [endpoints], sus direcciones públicas de
     * ahora (vacío: no se cambian), y [hostname], el nombre del DNS dinámico (si [hostnameKnown]).
     */
    suspend fun refreshTunnelAddresses(endpoints: List<String>, hostname: String? = null, hostnameKnown: Boolean = false) {
        val id = routerId ?: return
        val tunnel = loadTunnel()?.takeIf { it.enabled } ?: return
        val updated = tunnel.copy(
            endpoints = endpoints.ifEmpty { tunnel.endpoints },
            hostname = if (hostnameKnown) hostname else tunnel.hostname,
        )
        if (updated != tunnel) saveTunnel(id, updated)
    }

    /** Se abrió un enlace de alta del relay (ver RelayLink.kt): se ofrece en la pantalla del acceso remoto. */
    fun offerRelay(link: RelayLink?) {
        _relayOffer.value = link
    }

    /**
     * Da de alta el acceso por el relay con [link] (ver RelaySetup) y pasa a usarlo: desde casa,
     * porque fija el certificado del router pidiéndolo a su dirección de casa.
     */
    suspend fun enableRelay(link: RelayLink, client: RelayClient, engine: RelayEngine, name: String) {
        val signed = signedInAtHome()
        val id = routerId ?: throw UserFacingException(txt(R.string.relay_error_unknown_router))
        val home = RouterAddress.endpoint(signed.address).host
        val config = use { RelaySetup(client, engine, it.relay).run(link, id, home, name) }
        store.saveRelay(signed.address, id, config.toJson())
        _relayOffer.value = null
        reopenWith(config)
    }

    /** Quita el acceso por el relay (el router deja de salir hacia él). Desde casa: si no, se cortaría a sí mismo. */
    suspend fun disableRelay() {
        val signed = signedInAtHome()
        use { it.relay.disable() }
        routerId?.let { store.saveRelay(signed.address, it, null) }
        reopenWith(null)
    }

    /** La sesión de ahora, si el teléfono habla con el router directamente (no por el acceso remoto). */
    private fun signedInAtHome(): Connection.SignedIn {
        val signed = _state.value as? Connection.SignedIn ?: throw UbusException.SessionExpired()
        if (transport?.link?.value == Link.Tunnel) throw UserFacingException(txt(R.string.relay_error_home_only))
        return signed
    }

    /** Vuelve a abrir la sesión con el camino nuevo: HTTPS con el relay, el de siempre sin él. */
    private suspend fun reopenWith(config: RelayConfig?) {
        val saved = store.load() ?: return
        useRelay(config)
        open(UbusClient(endpointFor(saved.address, config), http, Credentials(saved.username, saved.password.orEmpty())))
    }

    private suspend fun relayFor(address: String, id: String?): RelayConfig? =
        id?.let { parseRelayConfig(store.loadRelay(address, it))?.takeIf { r -> r.routerId == id } }

    private fun useRelay(config: RelayConfig?) {
        transport?.relay?.config = config
        _relay.value = config
    }

    /** La dirección de la API del router: con el relay, por HTTPS al puerto de su web. */
    private fun endpointFor(address: String, relay: RelayConfig?): HttpUrl {
        val base = RouterAddress.endpoint(address)
        return if (relay == null) base else base.newBuilder().scheme("https").port(relay.httpsPort).build()
    }

    private suspend fun tunnelFor(address: String, id: String?): TunnelConfig? =
        id?.let { parseTunnel(store.loadTunnel(address, it))?.takeIf { t -> t.routerId == id } }

    private fun useTunnel(config: TunnelConfig?) {
        transport?.config = config
        _tunnel.value = config
    }

    private fun open(newClient: UbusClient) {
        client?.forget()
        client = newClient
        api = OpenWrtApi(newClient, ddnsHttp)
        // Lo leído con la sesión anterior puede ser de otro router.
        monitor.reset()
    }

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000
    }
}
