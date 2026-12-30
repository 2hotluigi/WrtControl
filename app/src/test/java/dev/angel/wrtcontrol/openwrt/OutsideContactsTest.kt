package dev.angel.wrtcontrol.openwrt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Privacidad (README: "la app habla con tu router y con nadie más"): cada dirección de internet que
 * nombra el código tiene que estar aquí, con quién la contacta y cuándo. Una nueva hace fallar la
 * prueba hasta que se declare, y lo declarado se cuenta en docs/como-funciona.md ("Con quién habla
 * el router y cuándo"). Mira direcciones web (`https://…`) y direcciones IP de internet; un nombre
 * suelto sin `https://` no lo ve.
 */
class OutsideContactsTest {

    private enum class Who {
        /** El router, y solo con la función encendida. */
        Router,

        /** El teléfono, y solo con la función encendida. */
        Phone,

        /** Los aparatos de un perfil, a los que el router manda allí en vez de a donde iban. */
        Devices,

        /** Nadie: se bloquea, es un ejemplo o no es una dirección. */
        Nobody,
    }

    private data class Contact(val who: Who, val feature: String, val values: List<String>)

    private val registry = listOf(
        Contact(Who.Router, "Sitios peligrosos: baja la lista cada madrugada", listOf("cdn.jsdelivr.net")),
        Contact(
            Who.Router,
            "DNS de internet: las preguntas de la casa van al servicio elegido",
            listOf(
                "cloudflare-dns.com", "dns.google", "dns.quad9.net", "dns.adguard-dns.com",
                "1.1.1.1", "1.0.0.1", "8.8.8.8", "8.8.4.4", "9.9.9.9", "149.112.112.112", "94.140.14.14", "94.140.15.15",
            ),
        ),
        Contact(
            Who.Router,
            "Filtro para familias de un perfil: las preguntas de sus aparatos van a Cloudflare o CleanBrowsing",
            listOf("1.1.1.3", "1.0.0.3", "185.228.168.168", "185.228.169.168"),
        ),
        Contact(
            Who.Devices,
            "Búsqueda segura de un perfil: Google y YouTube en su modo restringido",
            listOf("216.239.38.119", "216.239.38.120", "2001:4860:4802:32::77", "2001:4860:4802:32::78"),
        ),
        Contact(Who.Phone, "DNS dinámico: publica la dirección de casa (la excepción del README)", listOf("www.duckdns.org", "dynv6.com", "update.dedyn.io")),
        Contact(
            Who.Nobody,
            "DNS cifrado que el control parental corta (NftInclude.kt)",
            listOf(
                "1.0.0.2", "1.1.1.2", "9.9.9.0", "149.112.112.0", "45.90.28.0", "45.90.30.0", "76.76.2.0", "76.76.10.0",
                "94.140.14.0", "94.140.15.0", "146.112.41.2", "185.228.168.0", "185.228.169.0", "194.242.2.0", "208.67.220.0",
                "208.67.222.0", "2001:4860:4860::", "2606:4700:4700::", "2620:fe::", "2a07:a8c0::", "2a07:a8c1::", "2606:1a40::",
                "2606:1a40:1::", "2a10:50c0::", "2a0d:2a00:1::", "2a0d:2a00:2::", "2a07:e340::", "2620:119:35::", "2620:119:53::",
                "2620:119:fc::",
            ),
        ),
        Contact(Who.Nobody, "Ejemplos en comentarios", listOf("www.ejemplo.com")),
    )

    private val known = registry.flatMap { it.values }.toSet()

    private val url = Regex("""https?://([A-Za-z0-9.-]+)""")
    private val ipv4 = Regex("""(?<![\d.])(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})(?![\d.]*\.in-addr)(?!\d)""")

    /** Las IPv6 de internet empiezan por 2 o 3; `2000::/3` es el rango entero y `2001:db8`, documentación. */
    private val ipv6 = Regex("""(?<![0-9A-Fa-f:.])[23][0-9a-f]{3}:[0-9a-f:]*[0-9a-f:]""")
    private val notAnAddress = Regex("""^(2000::|2001:0?(db8.*)?)$""")

    /** Las direcciones de internet que nombra [text]. */
    private fun outside(text: String): List<String> {
        val hosts = url.findAll(text).map { it.groupValues[1].trimEnd('.') }.filter { '.' in it && it.any(Char::isLetter) }
        val v4 = ipv4.findAll(text).filter { m -> octets(m)?.let(::isPublic) == true }.map { it.value }
        val v6 = ipv6.findAll(text).map { it.value }.filterNot { notAnAddress.matches(it) }
        return (hosts + v4 + v6).toList()
    }

    private val sources = listOf("src/main", "app/src/main").map(::File).first { it.isDirectory }
        .let { main -> listOf(main.resolve("java"), main.resolve("resources")) }

    @Test
    fun `el codigo no nombra ninguna direccion de internet sin declarar`() {
        val files = sources.flatMap { dir -> dir.walkTopDown().filter { it.isFile }.toList() }
        assertTrue("no se encontró el código", files.size > MIN_FILES)
        val offenders = files.flatMap { file ->
            file.readLines().flatMapIndexed { i, line -> outside(line).filter { it !in known }.map { "${file.name}:${i + 1}: $it" } }
        }
        assertTrue(
            "Direcciones de internet sin declarar. Decláralas aquí (quién las contacta y cuándo) y en docs/como-funciona.md:\n" +
                offenders.joinToString("\n"),
            offenders.isEmpty(),
        )
    }

    @Test
    fun `lo declarado se sigue usando`() {
        val text = sources.flatMap { dir -> dir.walkTopDown().filter { it.isFile }.toList() }.joinToString("\n") { it.readText() }
        val unused = known.filter { it !in text }
        assertTrue("Declarado pero ya no está en el código: $unused", unused.isEmpty())
    }

    @Test
    fun `la comprobacion detecta lo que debe`() {
        assertEquals(listOf("lista.example.net"), outside("""val u = "https://lista.example.net/a.txt""""))
        assertEquals(listOf("5.6.7.8"), outside("""ping("5.6.7.8")"""))
        assertEquals(listOf("2606:4700::1111"), outside("""server=2606:4700::1111"""))
        val harmless = listOf(
            "192.168.1.1", "10.0.2.3", "127.0.0.1", "192.0.2.1", "20.1.168.192.in-addr.arpa", "2001:db8::1", "2000::/3", "fd00::1",
            "http://\$address", "OpenWrt 25.12.0", "12:30:45", "255.255.255.0",
        )
        for (text in harmless) assertEquals(text, emptyList<String>(), outside(text))
    }

    private companion object {
        const val MIN_FILES = 100
    }
}
