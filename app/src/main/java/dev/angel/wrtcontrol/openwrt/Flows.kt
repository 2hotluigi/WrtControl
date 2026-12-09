package dev.angel.wrtcontrol.openwrt

import kotlinx.serialization.Serializable

/*
 * Flujos por dispositivo: con qué direcciones de fuera habla cada aparato de casa y cuánto
 * intercambia con cada una. Sale de `luci getConntrackList`, que el ACL de la página de estado de
 * LuCI (luci-mod-status) ya deja llamar: no hay que instalar nada en el router.
 *
 * Lo que da y lo que no, leído de su código (/usr/share/ucode/luci/sys.uc en 25.12.6):
 *
 * - Lee /proc/net/nf_conntrack y, si no está, `conntrack -L -o extended`.
 * - `src`, `dst`, `sport` y `dport` son los de la tupla original, porque se queda con el primer
 *   valor que ve de cada uno: `src` es el aparato de casa y `dst` la dirección de fuera de verdad,
 *   la de antes del NAT.
 * - `bytes` y `packets` los suma de los dos sentidos, así que **no se puede separar** lo que baja
 *   de lo que sube: aquí solo se habla de total.
 * - Se salta los flujos en TIME_WAIT, o sea los que acaban de cerrarse.
 * - `layer4` es el nombre del protocolo según /etc/protocols ("tcp", "udp"...) o "unknown", y
 *   `layer3` es "ipv4" o "ipv6".
 *
 * Así que esto no cuenta el gasto (para eso están vnStat y nlbwmon, que suman por periodos): es la
 * foto de con quién habla cada aparato ahora mismo. Hay que leerlo cada pocos segundos y, aun así,
 * lo que empieza y acaba entre dos lecturas no se ve: la pantalla no puede dar a entender que sea
 * una cuenta exacta.
 */

/** Lo que responde `luci getConntrackList`. */
@Serializable
internal data class ConntrackList(val result: List<ConntrackEntry> = emptyList())

/** Un flujo vivo del cortafuegos, con los campos que se usan (ver arriba qué significan). */
@Serializable
internal data class ConntrackEntry(
    val src: String = "",
    val dst: String = "",
    val sport: Int = 0,
    val dport: Int = 0,
    val layer3: String = "",
    val layer4: String = "",
    val bytes: Long = 0,
    val packets: Long = 0,
)

/** Una dirección de fuera con la que habla un aparato, y lo que llevan intercambiado. */
data class FlowTarget(
    val address: String,
    /** El puerto del otro lado: el del servicio al que se llama. */
    val port: Int,
    /** "tcp", "udp"... o "unknown" si el router no sabe de qué protocolo es. */
    val protocol: String,
    /** Los dos sentidos juntos, que es como lo da el router. */
    val totalBytes: Long,
    val packets: Long,
    /** Cuántos flujos vivos hay ahora mismo con esa dirección y ese puerto. */
    val flows: Int,
    /** Lo que el DNS del router dice de [address] al revés, si lo sabe. */
    val name: String? = null,
)

/** Con qué habla un aparato, de más a menos tráfico. */
data class DeviceFlows(val mac: String, val targets: List<FlowTarget>) {
    val totalBytes: Long get() = targets.sumOf { it.totalBytes }
}

/** Con quién habla la casa ahora mismo. */
sealed interface FlowReading {
    /**
     * El router no deja verlo: le falta el ACL de la página de estado de LuCI. No es lo mismo que
     * no haya tráfico, así que la pantalla lo dice en vez de enseñar una lista vacía (como pasó con
     * los paquetes cuando el gestor desapareció del router).
     */
    data object NotAllowed : FlowReading

    /**
     * Los aparatos que hablan con fuera, de más a menos tráfico. [hardwareOffload]: el router tiene
     * la descarga de flujos por hardware, y lo que va por ella no pasa por la CPU, así que los bytes
     * de cada flujo pueden quedarse cortos (por software sí cuentan: fw4 crea la flowtable con
     * `counter`).
     */
    data class Ready(val devices: List<DeviceFlows>, val hardwareOffload: Boolean = false) : FlowReading
}

/** Un destino visto desde toda la casa: lo que hablan con él todos los aparatos juntos. */
data class HouseTarget(
    val address: String,
    val port: Int,
    val protocol: String,
    val totalBytes: Long,
    val flows: Int,
    /** Cuántos aparatos de casa están hablando con él ahora. */
    val devices: Int,
    val name: String? = null,
)

/** Como mucho, cuántos destinos se enseñan de toda la casa juntos. */
const val HOUSE_TARGETS = 10

/**
 * Los destinos de toda la casa, de más tráfico a menos, juntando lo de cada aparato. La misma
 * dirección y puerto desde dos aparatos es una sola fila, que dice cuántos son.
 *
 * Ojo: cada aparato trae como mucho sus [TARGETS_PER_DEVICE] destinos de más tráfico, así que esto
 * es el top de lo que ya viene recortado, no la cuenta de toda la red.
 */
fun houseTargets(devices: List<DeviceFlows>, atMost: Int = HOUSE_TARGETS): List<HouseTarget> = devices
    .flatMap { device -> device.targets.map { device.mac to it } }
    .groupBy { (_, target) -> Triple(target.address, target.port, target.protocol) }
    .map { (key, group) ->
        val (address, port, protocol) = key
        HouseTarget(
            address = address,
            port = port,
            protocol = protocol,
            totalBytes = group.sumOf { (_, target) -> target.totalBytes },
            flows = group.sumOf { (_, target) -> target.flows },
            devices = group.map { (mac, _) -> mac }.distinct().size,
            name = group.firstNotNullOfOrNull { (_, target) -> target.name },
        )
    }
    .sortedWith(compareByDescending<HouseTarget> { it.totalBytes }.thenByDescending { it.devices }.thenBy { it.address })
    .take(atMost)

/** Como mucho, cuántas direcciones se guardan de cada aparato: las de más tráfico. */
const val TARGETS_PER_DEVICE = 20

private const val UNKNOWN_PROTOCOL = "unknown"

/** Un destino de un aparato: lo que se suma junto. */
private data class TargetKey(val mac: String, val address: String, val port: Int, val protocol: String)

/**
 * Agrupa [entries] por aparato y dirección de fuera, de más tráfico a menos. [devices] dice qué
 * dirección es de quién y [routerAddresses] cuáles son del propio router.
 *
 * Solo cuenta los flujos con un lado en casa y el otro fuera, como hace nlbwmon: si los dos son de
 * casa (una consulta al DNS del router, por ejemplo) no es tráfico con internet y llenaría la
 * lista. De un flujo que sale interesa el puerto de destino, el del servicio; de uno que entra, el
 * de origen.
 */
internal fun deviceFlows(
    entries: List<ConntrackEntry>,
    devices: List<Device>,
    routerAddresses: Set<String> = emptySet(),
    targetsPerDevice: Int = TARGETS_PER_DEVICE,
): List<DeviceFlows> {
    val owners = deviceAddresses(devices)
    val router = routerAddresses.map { it.lowercase() }.toSet()
    return entries
        .mapNotNull { entry -> targetKey(entry, owners, router)?.let { it to entry } }
        .groupBy({ (key, _) -> key }, { (_, entry) -> entry })
        .map { (key, group) -> key to target(key, group) }
        .groupBy({ (key, _) -> key.mac }, { (_, target) -> target })
        .map { (mac, targets) -> DeviceFlows(mac, targets.sortedWith(byTraffic).take(targetsPerDevice)) }
        .sortedWith(compareByDescending<DeviceFlows> { it.totalBytes }.thenBy { it.mac })
}

private val byTraffic = compareByDescending<FlowTarget> { it.totalBytes }
    .thenByDescending { it.flows }
    .thenBy { it.address }

private fun target(key: TargetKey, group: List<ConntrackEntry>) = FlowTarget(
    address = key.address,
    port = key.port,
    protocol = key.protocol,
    totalBytes = group.sumOf { it.bytes },
    packets = group.sumOf { it.packets },
    flows = group.size,
)

/**
 * Dirección de casa → MAC de quien la tiene. Si dos aparatos dicen tener la misma (una dirección
 * que acaba de cambiar de dueño), se queda con el primero de la lista.
 */
private fun deviceAddresses(devices: List<Device>): Map<String, String> = devices
    .flatMap { device -> (device.ipv4 + device.ipv6).map { it.trim().lowercase() to device.mac } }
    .filter { (address, _) -> address.isNotEmpty() }
    .groupBy({ (address, _) -> address }, { (_, mac) -> mac })
    .mapValues { (_, macs) -> macs.first() }

/** De qué aparato y con qué dirección de fuera es [entry], o null si no es tráfico de casa con fuera. */
private fun targetKey(entry: ConntrackEntry, owners: Map<String, String>, routerAddresses: Set<String>): TargetKey? {
    val src = entry.src.trim().lowercase()
    val dst = entry.dst.trim().lowercase()
    // El router no es un aparato de la casa, y lo que va o viene de él es tráfico de dentro.
    val inside = src.isEmpty() || dst.isEmpty() || src in routerAddresses || dst in routerAddresses
    if (inside) return null
    val protocol = entry.layer4.trim().ifEmpty { UNKNOWN_PROTOCOL }
    val from = owners[src]
    val to = owners[dst]
    return when {
        from != null && to == null -> TargetKey(from, dst, entry.dport, protocol)
        to != null && from == null -> TargetKey(to, src, entry.sport, protocol)
        else -> null
    }
}
