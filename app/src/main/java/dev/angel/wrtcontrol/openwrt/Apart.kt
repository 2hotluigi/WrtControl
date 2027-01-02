package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.addons.ipv4Range

/*
 * Apartar aparatos: los que el usuario elige reciben una dirección de otra red del router (con la
 * casa en 192.168.8.x, la 192.168.9.x) sin cambiarlos de Wi-Fi ni de cable. Sirve aunque el Wi-Fi
 * lo emitan otros puntos de acceso: lo único que cambia es la dirección que reparte el router.
 *
 * - network: la interfaz `wrtcapart`, una segunda dirección del router sobre el mismo puente de la
 *   red de casa. No es otra red física: comparte cable y Wi-Fi.
 * - dhcp: su reparto `wrtcapart_pool`, solo para direcciones reservadas (`dynamicdhcp 0`): nadie
 *   entra en esa red sin que el usuario lo elija. Cada aparato apartado es la reserva de siempre
 *   (sección `host`, ver DeviceRecords.kt) con una dirección de esa red.
 * - firewall: nada. fw4 agrupa por dispositivo y el puente ya es de la zona de casa, así que los
 *   apartados salen a internet y les valen las mismas reglas (control parental incluido).
 *
 * De momento solo separa la numeración: lo que va de un apartado a uno de casa pasa por el router
 * en vez de ir directo, pero el router lo deja pasar. Tampoco es un aislamiento de seguridad: un
 * aparato que se ponga a mano una dirección de casa sigue hablando directo con los demás.
 *
 * El aparato cambia de red cuando vuelve a pedir dirección (al reconectarse o al renovar). Al
 * devolver a casa el último apartado se quitan la interfaz y el reparto.
 */

const val APART_INTERFACE = "wrtcapart"
internal const val APART_POOL = "wrtcapart_pool"
private const val APART_MASK = 24
private const val APART_NETMASK = "255.255.255.0"
private const val OCTET_MAX = 255

/** Cuántas redes seguidas a la de casa se prueban antes de buscar en otro sitio. */
private const val NEARBY = 8

/** Direcciones que se dan a los apartados dentro de su red: de la .10 a la .249. */
private val APART_HOSTS = 10..249

/** La red apartada que hay en el router (la dirección del router en ella), o null si no hay. */
fun apartNetwork(interfaces: List<NetInterface>): IpAddress? =
    interfaces.firstOrNull { it.name == APART_INTERFACE }?.ipv4?.firstOrNull()

/** ¿Es [ip] una dirección de la red apartada? */
fun isApart(ip: String?, interfaces: List<NetInterface>): Boolean {
    val net = apartNetwork(interfaces)
    return ip != null && net != null && ipv4InSubnet(ip, net)
}

/**
 * La dirección del router (.1) en una /24 libre para los apartados: la siguiente a la de casa
 * ([home], su dirección allí) que no choque con ninguna red del router y, si no hay, otra privada.
 */
internal fun freeApartAddress(interfaces: List<NetInterface>, home: String?): String {
    val taken = interfaces.filter { it.name != APART_INTERFACE }.flatMap { it.ipv4 }.map { ipv4Range(it.address, it.mask) }
    val parts = home?.split('.')?.mapNotNull { it.toIntOrNull() }?.takeIf { it.size == 4 }
    val nearby = parts?.let { (a, b, c) -> (c + 1..minOf(c + NEARBY, OCTET_MAX)).map { "$a.$b.$it" } }.orEmpty()
    val candidates = nearby + (89 downTo 80).map { "192.168.$it" } + (89 downTo 80).map { "10.89.$it" }
    val free = candidates.first { c ->
        val range = ipv4Range("$c.0", APART_MASK)
        taken.none { it.first <= range.last && range.first <= it.last }
    }
    return "$free.1"
}

/** Una dirección libre de la red apartada de [router] (su .1) que no esté en [taken], o null si no queda. */
internal fun freeApartIp(router: String, taken: Set<String>): String? {
    val base = router.substringBeforeLast('.')
    return APART_HOSTS.map { "$base.$it" }.firstOrNull { it !in taken }
}

/** La interfaz de la red apartada: [address] del router sobre [device], el puente de la red de casa. */
internal fun apartInterface(address: String, device: String): UciSection =
    uciSection(APART_INTERFACE, "interface", "proto" to "static", "device" to device, "ipaddr" to address, "netmask" to APART_NETMASK)

/**
 * Su reparto de direcciones: solo las reservadas. `dhcpv4 server` va escrito: desde OpenWrt
 * snapshot (finales de 2026) un reparto sin esa opción cuenta como apagado y dnsmasq lo ignora; en
 * 24.10 y 25.12 no cambia nada.
 */
internal fun apartPool(): UciSection = uciSection(
    APART_POOL, "dhcp",
    "interface" to APART_INTERFACE, "start" to APART_HOSTS.first.toString(), "limit" to APART_HOSTS.count().toString(),
    "leasetime" to "12h", "dynamicdhcp" to "0", "dhcpv4" to "server",
)
