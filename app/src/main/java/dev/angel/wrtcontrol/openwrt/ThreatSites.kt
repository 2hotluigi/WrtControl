package dev.angel.wrtcontrol.openwrt

import java.net.IDN

/*
 * Bloqueo de sitios peligrosos por su nombre, para todo el que use el DNS de la casa. Completa a
 * Threats.kt, que corta direcciones: muchas estafas viven en direcciones que comparten con sitios
 * buenos y solo se distinguen por el nombre.
 *
 * No se instala nada. La app deja en el router un script (resources/.../wrtc-threat-sites.sh) y una
 * línea del crontab que lo lanza cada minuto, como el vigilante del DNS cifrado. El script baja una
 * lista pública en formato de dnsmasq, la deja en la memoria (el `conf-dir` del dnsmasq principal) y
 * lo reinicia. Si la lista no llega o dnsmasq no arranca con ella, la quita: no bloquea, pero hay DNS.
 *
 * Se probó antes adblock-fast: tarda 2 minutos en preparar la misma lista en la VM (el script, 17 s),
 * deja cambios de `dhcp` sin confirmar y pregunta por un dominio de su autor.
 *
 * Lo que se elige va en la sección de dnsmasq (`wrtc_threat_sites`, `wrtc_threat_allow`), así que se
 * aplica con reversión: si el router lo deshace, el script lo ve y quita la lista.
 */

internal const val SITES_MARK = "wrtc_threat_sites"
internal const val SITES_ALLOW = "wrtc_threat_allow"
internal const val SITES_SCRIPT = "/etc/luci-uploads/wrtc-threat-sites.sh"
internal const val SITES_CRON_LINE = "* * * * * sh $SITES_SCRIPT # $SITES_MARK"

/**
 * Hagezi "Threat Intelligence Feeds", la versión pequeña: 125.000 sitios de virus, estafas y
 * suplantaciones (no anuncios), unos 10 MB de memoria. Ninguno de 106 sitios corrientes estaba en ella.
 */
private const val SITES_URL = "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/dnsmasq/tif.mini.txt"

/** Con menos líneas, la lista no llegó entera; con más bytes, no es la que se espera. */
internal const val SITES_MIN = 10_000
private const val SITES_MAX_BYTES = 12_000_000

/** Nombre que solo resuelve con la lista cargada, a 10.x.y.z con el número de sitios. `.test` no existe fuera (RFC 6761). */
internal const val SITES_CANARY = "wrtc-threat-sites.test"

/** Cómo está el bloqueo de sitios peligrosos. */
sealed interface ThreatSites {
    /** El router tiene poca memoria para la lista. */
    data object LowMemory : ThreatSites

    /** [sites]: cuántos bloquea ahora; null si está apagado o aún no ha bajado la lista. [allowed]: los que se dejan pasar. */
    data class Ready(val on: Boolean, val sites: Int?, val allowed: List<String>) : ThreatSites
}

private val SECTION_NAME = Regex("^[A-Za-z0-9_]+$")
private const val UPDATE_HOUR = 4

/** El script para la sección [section] de dnsmasq, que atiende en [port]; de noche actualiza en el minuto [minute]. */
internal fun threatSitesScript(section: String, port: Int, minute: Int): String {
    require(SECTION_NAME.matches(section) && minute in 0 until MINUTES_PER_HOUR) { "sección o minuto no válidos" }
    val template = checkNotNull(ThreatSites::class.java.getResourceAsStream("wrtc-threat-sites.sh")) { "falta wrtc-threat-sites.sh" }
        .bufferedReader().use { it.readText() }
    val values = mapOf(
        "SECTION" to section,
        "URL" to SITES_URL,
        "ALLOW" to SITES_ALLOW,
        "MARK" to SITES_MARK,
        "TIME" to "%02d:%02d".format(java.util.Locale.ROOT, UPDATE_HOUR, minute),
        "MAX_BYTES" to SITES_MAX_BYTES.toString(),
        "MIN_LINES" to SITES_MIN.toString(),
        "CANARY" to SITES_CANARY,
        "PORT" to port.toString(),
    )
    return values.entries.fold(template.replace("\r\n", "\n")) { text, (name, value) -> text.replace("@$name@", value) }
}

/** [crontab] con la línea que lanza el script (una sola vez, con [on]) o sin ella; lo demás, como estaba. */
internal fun withSitesLine(crontab: String, on: Boolean): String {
    val lines = crontab.lines().filter { it.isNotBlank() && SITES_MARK !in it } + listOfNotNull(SITES_CRON_LINE.takeIf { on })
    return if (lines.isEmpty()) "" else lines.joinToString("\n") + "\n"
}

private const val COUNT_PREFIX = 10
private const val COUNT_BYTES = 3
private const val BYTE = 256

/** Cuántos sitios dice [address] (10.x.y.z) que hay en la lista, o null si no es la respuesta del script. */
internal fun sitesCount(address: String): Int? {
    val parts = address.split('.').mapNotNull { it.toIntOrNull()?.takeIf { n -> n in 0 until BYTE } }
    if (parts.size != COUNT_BYTES + 1 || parts.first() != COUNT_PREFIX) return null
    return parts.drop(1).fold(0) { n, part -> n * BYTE + part }
}

private val HOST = Regex("""^(?=.{4,253}$)([a-z0-9_]([a-z0-9_-]{0,61}[a-z0-9])?\.)+[a-z][a-z0-9-]{0,61}[a-z0-9]$""")

/**
 * El nombre del sitio que hay en [text], que puede ser una dirección entera copiada del navegador
 * ("https://www.ejemplo.com/algo" → "www.ejemplo.com"); null si no hay ninguno.
 */
fun siteName(text: String): String? {
    val host = text.trim().substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
        .substringAfter('@').substringBefore(':').trimEnd('.')
    val ascii = try {
        IDN.toASCII(host, IDN.ALLOW_UNASSIGNED).lowercase()
    } catch (_: IllegalArgumentException) {
        return null
    }
    return ascii.takeIf { HOST.matches(it) }
}
