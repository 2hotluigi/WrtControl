package dev.angel.wrtcontrol.data

import dev.angel.wrtcontrol.Txt
import dev.angel.wrtcontrol.addons.AddonsState
import dev.angel.wrtcontrol.addons.inUse
import dev.angel.wrtcontrol.addons.publicAddresses
import dev.angel.wrtcontrol.describeError
import dev.angel.wrtcontrol.openwrt.BoardInfo
import dev.angel.wrtcontrol.openwrt.Capabilities
import dev.angel.wrtcontrol.openwrt.Device
import dev.angel.wrtcontrol.openwrt.DeviceRecorder
import dev.angel.wrtcontrol.openwrt.Feature
import dev.angel.wrtcontrol.openwrt.FlowReading
import dev.angel.wrtcontrol.openwrt.HomeLayout
import dev.angel.wrtcontrol.openwrt.InstalledPackages
import dev.angel.wrtcontrol.openwrt.InternetDns
import dev.angel.wrtcontrol.openwrt.NetInterface
import dev.angel.wrtcontrol.openwrt.NetTraffic
import dev.angel.wrtcontrol.openwrt.OpenWrtApi
import dev.angel.wrtcontrol.openwrt.Recorder
import dev.angel.wrtcontrol.openwrt.Recovery
import dev.angel.wrtcontrol.openwrt.RouterLights
import dev.angel.wrtcontrol.openwrt.Steering
import dev.angel.wrtcontrol.openwrt.SystemInfo
import dev.angel.wrtcontrol.openwrt.ThreatActivity
import dev.angel.wrtcontrol.openwrt.ThreatGuard
import dev.angel.wrtcontrol.openwrt.ThreatSites
import dev.angel.wrtcontrol.openwrt.UsageHistory
import dev.angel.wrtcontrol.openwrt.WanLink
import dev.angel.wrtcontrol.openwrt.WanUsage
import dev.angel.wrtcontrol.openwrt.WifiState
import dev.angel.wrtcontrol.parental.ParentalSnapshot
import dev.angel.wrtcontrol.parental.inUse
import dev.angel.wrtcontrol.parental.routerDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Quien tiene la sesión con el router: [RouterRepository] en la app, uno de pega en las pruebas. */
interface RouterAccess {
    suspend fun <T> use(block: suspend (OpenWrtApi) -> T): T
}

/** Lo que enseña "Estado": el aparato, cómo va de carga y memoria, y sus redes. */
data class StatusData(
    val board: BoardInfo,
    val info: SystemInfo,
    val interfaces: List<NetInterface>,
    /** Lo recibido y enviado por cada red desde que se encendió el router, por su nombre. */
    val traffic: Map<String, NetTraffic> = emptyMap(),
)

/** [link] null: la salida a internet no va por una tarjeta de red con enlace que mirar. */
data class WanLinkState(val link: WanLink?)

/**
 * [sinceBoot] null: no hay salida a internet que mirar o el router no deja ver sus contadores.
 * [recorder]: si el router guarda lo gastado por horas y días (vnStat); null si no se sabe.
 * [devices]: si cuenta lo de cada aparato (nlbwmon); null si no se sabe.
 * [atRisk]: las carpetas de historial que se perderían al actualizar OpenWrt.
 */
data class UsageState(
    val sinceBoot: WanUsage?,
    val recorder: Recorder? = null,
    val devices: DeviceRecorder? = null,
    val atRisk: List<String> = emptyList(),
) {
    val history: UsageHistory? get() = (recorder as? Recorder.Ready)?.history
}

/** [recorder] null: no hay salida a internet que mirar. [atRisk]: el historial que se perdería al actualizar OpenWrt. */
data class RecorderState(val recorder: Recorder?, val atRisk: List<String> = emptyList())

/** [installed] null: el router no deja listar ni instalar paquetes desde la app. */
data class PackageListing(val installed: InstalledPackages?)

/** El DNS de internet, o null si el router no tiene dnsmasq o no deja leerlo. */
data class DnsReading(val value: InternetDns?)

/** Lo que cortó la protección contra amenazas, o null si la app no la gestiona en este router. */
data class ThreatsReading(val value: ThreatActivity?)

/** El bloqueo de sitios peligrosos, o null si el router no tiene dnsmasq o no deja leerlo. */
data class ThreatSitesReading(val value: ThreatSites?)

/** Si recupera internet solo y los últimos cortes, o null si el router no deja leerlo. */
data class RecoveryReading(val value: Recovery?)

/** El reparto entre núcleos, o null si el router no deja leerlo. */
data class SteeringReading(val value: Steering?)

/**
 * Todo lo que la app lee del router para enseñarlo, en un solo sitio. Cada lectura ([Feed]) se
 * comparte: la pide una vez aunque la miren varias pantallas, y las que se apoyan en otra (los
 * equipos necesitan las redes) aprovechan la que ya está leída en vez de repetirla.
 *
 * Aquí solo se lee. Lo que la app apunta a partir de lo leído va aparte, en [followRouter].
 */
class RouterMonitor(
    private val scope: CoroutineScope,
    private val router: RouterAccess,
    private val describe: (Throwable) -> Txt = ::describeError,
    private val now: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
) {
    private val feeds = ArrayList<Feed<*>>()

    /** Modelo, nombre y versión: casi nunca cambian. */
    val board: Feed<BoardInfo> = feed { router.use { it.board() } }

    /** Carga, memoria y tiempo encendido. */
    val system: Feed<SystemInfo> = feed { router.use { it.systemInfo() } }

    /** Las redes del router (WAN, LAN, invitados…) y sus direcciones. */
    val interfaces: Feed<List<NetInterface>> = feed { router.use { it.interfaces() } }

    /** Cuál es la red de casa (del cortafuegos): casi nunca cambia. */
    val layout: Feed<HomeLayout> = feed { router.use { it.homeLayout() } }

    val status: Feed<StatusData> = feed {
        coroutineScope {
            val about = async { board.fresh(STABLE_MAX_AGE) }
            val info = async { system.fresh() }
            val networks = async { interfaces.fresh(SHARED_MAX_AGE) }
            val traffic = async { router.use { it.usage.byNetwork(networks.await()) } }
            StatusData(about.await(), info.await(), networks.await(), traffic.await())
        }
    }

    /** Los nombres averiguados preguntando a los aparatos que no lo dicen por DHCP. */
    private val names = LearnedNames(now)

    /** La ronda de preguntas en marcha, si la hay. */
    @Volatile
    private var asking: Job? = null

    /** Cambia con cada [reset]: lo que se leyó en otra sesión no sirve para preguntar en esta. */
    @Volatile
    private var session = 0

    /** Los equipos de casa, con los nombres que se hayan averiguado ya ([askNames]). */
    val devices: Feed<List<Device>> = feed {
        val mine = session
        val (known, home) = coroutineScope {
            val networks = async { interfaces.fresh(SHARED_MAX_AGE) }
            val split = async { layout.fresh(STABLE_MAX_AGE) }
            networks.await() to split.await()
        }
        val list = router.use { it.devices(known, home) }
        if (mine == session) askNames(list)
        names.named(list)
    }

    /**
     * Pregunta su nombre por mDNS a los aparatos de [list] que no tienen ninguno, aparte: tarda
     * (un segundo por cada uno que no contesta) y la lista no espera. Si alguno contesta, la lista
     * se vuelve a leer y ya lo trae.
     */
    private fun askNames(list: List<Device>) {
        val pending = names.pending(list)
        if (pending.isEmpty() || asking?.isActive == true) return
        asking = scope.launch {
            val found = pending.map { (mac, ip) -> async { askName(mac, ip) } }.awaitAll()
            if (found.any { it }) devices.refresh()
        }
    }

    /**
     * Pregunta a [mac] en [ip] y apunta lo que conteste; devuelve si es un nombre nuevo. Es un
     * extra: si no se llega al router no se apunta nada (no es que el aparato callase) y se le
     * vuelve a preguntar en la siguiente lectura.
     */
    private suspend fun askName(mac: String, ip: String): Boolean = try {
        names.learned(mac, ip, router.use { it.mdnsName(ip) })
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
        false
    }

    /** Cómo está el cable de la salida a internet; `link` null si no hay tarjeta que mirar. */
    val wanLink: Feed<WanLinkState> = feed {
        val known = interfaces.fresh(SHARED_MAX_AGE)
        router.use { WanLinkState(it.wanLink(known)) }
    }

    /** Cuánto internet se ha gastado (ver Usage.kt). */
    val usage: Feed<UsageState> = feed {
        val (known, info) = coroutineScope {
            val networks = async { interfaces.fresh(SHARED_MAX_AGE) }
            val about = async { system.fresh(SHARED_MAX_AGE) }
            networks.await() to about.await()
        }
        router.use { UsageState(it.usage.sinceBoot(known, info.uptime)) }
    }

    /** Si el router guarda el consumo por horas y días, y lo guardado. Cambia cada hora: se mira poco. */
    val usageRecorder: Feed<RecorderState> = feed {
        val (known, info) = coroutineScope {
            val networks = async { interfaces.fresh(SHARED_MAX_AGE) }
            val about = async { system.fresh(STABLE_MAX_AGE) }
            networks.await() to about.await()
        }
        router.use { api ->
            val recorder = api.usage.recorder(known, info.root?.avail)
            RecorderState(recorder, api.upgradeKeep.atRisk(recorder))
        }
    }

    /** Lo que gasta cada aparato este periodo (nlbwmon). Cuenta cada 30 s: se mira de minuto en minuto. */
    val deviceUsage: Feed<DeviceRecorder> = feed {
        val (known, info) = coroutineScope {
            val networks = async { interfaces.fresh(SHARED_MAX_AGE) }
            val about = async { system.fresh(STABLE_MAX_AGE) }
            networks.await() to about.await()
        }
        router.use { it.deviceUsage.recorder(known, info.root?.avail, info.localtime.takeIf { t -> t > 0 }?.let(::routerDateTime)) }
    }

    /**
     * Con quién habla cada aparato ahora mismo (ver Flows.kt). Son los flujos vivos del
     * cortafuegos, no una cuenta del gasto: se mira a menudo y, aun así, lo que empieza y acaba
     * entre dos lecturas no se ve.
     */
    val flows: Feed<FlowReading> = feed {
        val (known, home) = coroutineScope {
            val networks = async { interfaces.fresh(SHARED_MAX_AGE) }
            val equipment = async { devices.fresh(SHARED_MAX_AGE) }
            networks.await() to equipment.await()
        }
        router.use { it.flows.read(home, known) }
    }

    /** Qué router es (modelo y MAC de la red de casa). Se averigua una vez por sesión. */
    val identity: Feed<String> = feed {
        coroutineScope {
            val about = async { board.fresh(STABLE_MAX_AGE) }
            val networks = async { interfaces.fresh(STABLE_MAX_AGE) }
            val split = async { layout.fresh(STABLE_MAX_AGE) }
            val (knownBoard, knownInterfaces) = about.await() to networks.await()
            router.use { it.routerId(knownBoard, knownInterfaces, split.await()) }
        }
    }

    /** Qué puede hacer este router con la app. Cambia al instalar paquetes. */
    val capabilities: Feed<Capabilities> = feed {
        coroutineScope {
            val about = async { board.fresh(STABLE_MAX_AGE) }
            val info = async { system.fresh(STABLE_MAX_AGE) }
            val (knownBoard, knownInfo) = about.await() to info.await()
            router.use { it.capabilities(knownBoard, knownInfo) }
        }
    }

    /** El Wi-Fi de casa y quién está conectado a cada banda. */
    val wifi: Feed<WifiState> = feed { router.use { it.wifi.state() } }

    /** Perfiles, horarios y protección. */
    val parental: Feed<ParentalSnapshot> = feed { router.use { it.parental.load() } }

    /** Acceso remoto, DNS dinámico, SQM y UPnP. */
    val addons: Feed<AddonsState> = feed { router.use { it.addons.state() } }

    /** A quién pregunta el router los nombres de internet (null: no deja leerlo). */
    val internetDns: Feed<DnsReading> = feed { router.use { DnsReading(it.internetDns.read()) } }

    /** La protección contra amenazas del router y lo que lleva cortado. */
    val threats: Feed<ThreatGuard> = feed { router.use { it.threats.read() } }

    /** El bloqueo de sitios peligrosos por su nombre. */
    val threatSites: Feed<ThreatSitesReading> = feed { router.use { ThreatSitesReading(it.threatSites.read()) } }

    /** Qué aparatos quisieron ir a direcciones peligrosas, y qué direcciones se dejan pasar. */
    val threatActivity: Feed<ThreatsReading> = feed { router.use { ThreatsReading(it.threatPermits.read()) } }

    /** Si el router recupera internet solo cuando se cae, y los últimos cortes. */
    val recovery: Feed<RecoveryReading> = feed { router.use { RecoveryReading(it.recovery.read()) } }

    /** Cuánto reparte el router el tráfico entre los núcleos (null: no deja leerlo). */
    val steering: Feed<SteeringReading> = feed { router.use { SteeringReading(it.steering.read()) } }

    /** Las luces del router y si las apagó la app. */
    val lights: Feed<RouterLights> = feed { router.use { it.leds.read() } }

    /** Los paquetes instalados. Pesa cientos de KB: se mira de tarde en tarde. */
    val packages: Feed<PackageListing> = feed { router.use { PackageListing(it.addons.packages()) } }

    /** Otra sesión (otro router, o se salió): nada de lo leído vale. */
    fun reset() {
        session++
        asking?.cancel()
        names.clear()
        feeds.forEach { it.reset() }
    }

    private fun <T : Any> feed(load: suspend () -> T): Feed<T> = Feed(scope, describe, now, load).also { feeds += it }

    companion object {
        /** Una lectura hecha hace menos que esto vale para otra pantalla que la necesite ahora. */
        val SHARED_MAX_AGE = 2.seconds

        /** Para lo que casi nunca cambia: el modelo, el nombre, la tarjeta de la red de casa. */
        val STABLE_MAX_AGE = 1.minutes

        private const val NANOS_PER_MILLI = 1_000_000
    }
}

/**
 * Lo que la app apunta del router según lo va leyendo: cuál es (para usar su acceso remoto y no el
 * de otro que esté en la misma dirección), por dónde se llega a él desde fuera y qué funciones se
 * ven funcionando en él ("funciona aquí" en Estado). Va aparte de las
 * lecturas: reacciona a lo que traen, las haya pedido la pantalla que las haya pedido. Antes de
 * apuntar direcciones se sabe de qué router son.
 */
internal fun CoroutineScope.followRouter(
    monitor: RouterMonitor,
    onIdentified: suspend (routerId: String) -> Unit,
    onAddresses: suspend (endpoints: List<String>, hostname: String?, hostnameKnown: Boolean) -> Unit,
    onInUse: suspend (features: Set<Feature>) -> Unit = {},
): Job = launch {
    suspend fun identify(): Boolean {
        val id = try {
            monitor.identity.fresh(Duration.INFINITE)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
            return false // se vuelve a intentar con la siguiente lectura
        }
        onIdentified(id)
        return true
    }
    launch {
        monitor.interfaces.state.mapNotNull { it.data }.collect { interfaces ->
            // Si mientras tanto cambió la sesión, estas redes son de otro router.
            if (identify() && monitor.interfaces.state.value.data === interfaces) onAddresses(publicAddresses(interfaces), null, false)
        }
    }
    launch {
        monitor.addons.state.mapNotNull { it.data }.collect { state ->
            if (identify() && monitor.addons.state.value.data === state) {
                onAddresses(state.publicAddresses, state.ddnsDomain, state.ddns != null)
                onInUse(state.inUse())
            }
        }
    }
    launch {
        monitor.parental.state.mapNotNull { it.data }.collect { snapshot ->
            if (identify() && monitor.parental.state.value.data === snapshot) onInUse(snapshot.inUse())
        }
    }
}
