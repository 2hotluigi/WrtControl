package dev.angel.wrtcontrol.openwrt

/*
 * Cuánto internet gasta cada red del router (casa, invitados, IoT, acceso remoto). Sale de lo mismo
 * que lo de cada aparato (nlbwmon, ver Nlbwmon.kt): cada fila lleva la dirección del aparato, y la
 * dirección dice de qué red es. Comprobado en 25.12:
 *
 * - Los aparatos de una red de invitados salen con su MAC; los teléfonos del acceso remoto
 *   (WireGuard no tiene MAC) salen con 00:00:... y su dirección del túnel. Suman en su red, pero no
 *   son un aparato de la lista.
 * - Los periodos anteriores guardan las mismas direcciones: se reparten con las redes de ahora.
 * - Dos Wi-Fi de la misma red comparten direcciones: no se pueden separar.
 */

enum class NetworkKind {
    /** La red de casa principal. */
    Home,

    /** El Wi-Fi de invitados que crea la app. */
    Guest,

    /** El acceso remoto: teléfonos fuera de casa. */
    Remote,

    /** Otra red de dentro (IoT, cámaras...): se llama como en el router. */
    Other,

    /** Aparatos que no se sabe en qué red están: solo usan IPv6, o su red ya no existe. */
    Unknown,
}

/** Una red de dentro y sus direcciones, IPv4 e IPv6. [name]: su nombre en el router. */
internal data class InsideNetwork(val name: String, val kind: NetworkKind, val ranges: List<IpAddress>)

/** Lo que ha gastado una red en un periodo; [devices], lo de cada aparato en ella, de más a menos. */
data class NetworkUsage(
    val name: String,
    val kind: NetworkKind,
    val receivedBytes: Long,
    val sentBytes: Long,
    val devices: List<DeviceUsage> = emptyList(),
) {
    val totalBytes: Long get() = receivedBytes + sentBytes
}

/** Lo gastado en un periodo: por aparato y por red, de más a menos. */
data class PeriodUsage(val devices: List<DeviceUsage>, val networks: List<NetworkUsage> = emptyList())

/** ¿Vale la pena enseñarlo por red? Con una sola, repetiría el total. */
fun splitsByNetwork(networks: List<NetworkUsage>): Boolean = networks.count { it.kind != NetworkKind.Unknown } > 1

/**
 * Las redes de dentro con sus direcciones. Las de una red apagada (los invitados, p. ej.) no salen en
 * [interfaces]: se leen de su configuración ([network]), para no perder lo que gastó.
 */
internal fun insideNetworks(interfaces: List<NetInterface>, network: List<UciSection>, layout: HomeLayout): List<InsideNetwork> {
    val inside = layout.inside ?: interfaces.filter { !it.hasDefaultRoute && it.name != LOOPBACK }.map { it.name }.toSet()
    return (inside + REMOTE_ZONE).mapNotNull { name ->
        val live = interfaces.firstOrNull { it.name == name }
        val ipv4 = live?.ipv4.orEmpty().ifEmpty {
            network.firstOrNull { it.type == "interface" && it.name == name }?.let(::configuredRanges).orEmpty()
        }
        val ipv6 = live?.let { net -> net.ipv6 + net.ipv6Prefixes.map { IpAddress(it.address, it.mask) } }.orEmpty()
        InsideNetwork(name, networkKind(name, layout), ipv4 + ipv6).takeIf { it.ranges.isNotEmpty() }
    }
}

private const val LOOPBACK = "loopback"

private fun networkKind(name: String, layout: HomeLayout): NetworkKind = when (name) {
    layout.main -> NetworkKind.Home
    GUEST_INTERFACE -> NetworkKind.Guest
    REMOTE_ZONE -> NetworkKind.Remote
    else -> NetworkKind.Other
}

/** Las IPv4 de una red en /etc/config/network: `ipaddr` (con `netmask` o como 192.168.1.1/24) o, en WireGuard, `addresses`. */
private fun configuredRanges(section: UciSection): List<IpAddress> {
    val netmask = section.text("netmask")?.let(::ipv4ToLong)?.countOneBits()
    return (section.items("ipaddr") + section.items("addresses")).filter { ':' !in it }.mapNotNull { text ->
        val mask = if ('/' in text) text.substringAfter('/').toIntOrNull() else netmask
        mask?.let { IpAddress(text.substringBefore('/'), it) }
    }
}

/**
 * Reparte lo contado entre las redes, de más a menos y con lo dudoso al final. Una dirección es de
 * la red que la contiene; si no es de ninguna (el IPv6 del proveedor en relay es el mismo en todas),
 * de la red donde ese aparato tiene las demás, si es solo una.
 */
internal fun usageByNetwork(rows: List<NlbwRow>, networks: List<InsideNetwork>): List<NetworkUsage> {
    val direct = rows.map { row -> row to networkOf(row.ip, networks) }
    val networksOfMac = direct.filter { (row, net) -> row.mac != null && net != null }
        .groupBy({ it.first.mac }, { it.second }).mapValues { it.value.distinct() }
    return direct
        .mapNotNull { (row, net) ->
            val found = net ?: networksOfMac[row.mac]?.singleOrNull()
            // Sin MAC y fuera de las redes de dentro no es de nadie de casa: el módem, por ejemplo.
            if (found == null && row.mac == null) null else row to found
        }
        .groupBy({ it.second }, { it.first })
        .map { (net, mine) ->
            NetworkUsage(
                net?.name.orEmpty(), net?.kind ?: NetworkKind.Unknown,
                mine.sumOf { it.receivedBytes }, mine.sumOf { it.sentBytes }, usageByDevice(mine),
            )
        }
        .filter { it.totalBytes > 0 }
        .sortedWith(compareBy<NetworkUsage> { it.kind == NetworkKind.Unknown }.thenByDescending { it.totalBytes })
}

/** La red que contiene [ip]; si son varias, la más pequeña. */
private fun networkOf(ip: String?, networks: List<InsideNetwork>): InsideNetwork? {
    if (ip == null) return null
    return networks.flatMap { net -> net.ranges.filter { inRange(ip, it) }.map { net to it.mask } }.maxByOrNull { it.second }?.first
}

private fun inRange(ip: String, net: IpAddress): Boolean = when {
    (':' in ip) != (':' in net.address) -> false
    ':' in ip -> ipv6InSubnet(ip, net)
    else -> ipv4InSubnet(ip, net)
}
