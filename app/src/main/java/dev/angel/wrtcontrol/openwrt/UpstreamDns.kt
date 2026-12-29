package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.ubus.UbusCaller
import dev.angel.wrtcontrol.ubus.UbusException

/*
 * ¿Llega el router a internet? Para saberlo no se pregunta a nadie nuevo (README: "la app habla con
 * tu router y con nadie más"): solo a los DNS de salida que el router ya usa, y con un nombre que él
 * mismo pregunta ya (el de sus paquetes). Es la misma regla que sigue en el router el vigilante de
 * "Recuperar internet solo" (wrtc-recover.sh), que además puede preguntar la hora.
 */

/** Un DNS de salida: a qué dirección y puerto pregunta el router. */
internal data class UpstreamDns(val address: String, val port: Int = DNS_PORT)

private const val DNS_PORT = 53

/** A cuántos se pregunta como mucho: Inicio lo repite a menudo. */
private const val MAX_SERVERS = 2

private val DOTTED = Regex("""(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})""")

/** Las IPv6 de internet empiezan por 2 o 3 (2000::/3); las de documentación, no. */
private val GLOBAL_IPV6 = Regex("""[23][0-9a-f]{3}:.*""", RegexOption.IGNORE_CASE)
private val DOC_IPV6 = Regex("""2001:0?db8:.*""", RegexOption.IGNORE_CASE)

/** ¿Es una dirección de internet? Ni de red local, ni reservada, ni de documentación. */
internal fun isInternetAddress(address: String): Boolean {
    val v4 = DOTTED.matchEntire(address)?.let(::octets)
    return if (v4 != null) isPublic(v4) else GLOBAL_IPV6.matches(address) && !DOC_IPV6.matches(address)
}

/**
 * Los DNS de salida que usa de verdad el dnsmasq del router: sus `server` (sin los de un solo dominio)
 * y, si no lleva `noresolv`, los que da el proveedor por las interfaces que salen a internet. Con
 * `noresolv` (DNS elegido o cifrado) al del proveedor no se le pregunta nada.
 */
internal fun upstreamDns(dhcp: List<UciSection>, interfaces: List<NetInterface>): List<UpstreamDns> {
    val main = mainDnsmasq(dhcp)
    val own = main?.items("server").orEmpty().filter(::isUpstream).map { server ->
        val address = server.substringBefore('@').substringBefore('#')
        UpstreamDns(address, server.substringBefore('@').substringAfter('#', "").toIntOrNull() ?: DNS_PORT)
    }
    val provider = if (main?.text("noresolv") == "1") {
        emptyList()
    } else {
        interfaces.filter { it.up && it.hasDefaultRoute }.flatMap { it.dns }.map { UpstreamDns(it) }
    }
    // Con salida por IPv4, testigos de IPv4: una IPv6 que funciona no dice nada de la otra.
    val ipv4Exit = interfaces.any { it.up && it.routes.any { route -> route.mask == 0 && ':' !in route.target } }
    return (own + provider).distinct().filter { !ipv4Exit || ':' !in it.address }
}

/**
 * Pregunta a los DNS de salida del router: true si alguno contesta con una dirección de internet (o,
 * si no, responde a un ping); false si se pudo probar y nadie contestó; null si no hay a quién
 * preguntar o el router no deja.
 */
internal suspend fun UbusCaller.internetProbe(interfaces: List<NetInterface>): Boolean? {
    var verdict: Boolean? = null
    for (server in upstreamServers(interfaces)) {
        verdict = reaches(server) ?: verdict
        if (verdict == true) break
    }
    return verdict
}

private suspend fun UbusCaller.upstreamServers(interfaces: List<NetInterface>): List<UpstreamDns> = try {
    upstreamDns(uciSections("dhcp"), interfaces).take(MAX_SERVERS)
} catch (_: UbusException.AccessDenied) {
    emptyList()
}

/** ¿Se llega a internet por [server]? null si el router no deja probarlo. */
private suspend fun UbusCaller.reaches(server: UpstreamDns): Boolean? {
    val answer = resolve(UPSTREAM_PROBE, server.port, server = server.address)
    val answered = answer.addresses.any(::isInternetAddress)
    val pinged = if (!answered && isInternetAddress(server.address)) pings(server.address) else null
    return if (answered || pinged == true) true else pinged ?: false.takeIf { answer.status != Lookup.Unavailable }
}

private suspend fun UbusCaller.pings(address: String): Boolean? = try {
    exec("/bin/ping", listOf("-c", "1", "-W", "2", address)).code == 0
} catch (_: UbusException.AccessDenied) {
    null
} catch (_: UbusException.Status) {
    null
}
