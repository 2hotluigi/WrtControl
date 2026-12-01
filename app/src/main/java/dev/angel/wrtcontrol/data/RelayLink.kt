package dev.angel.wrtcontrol.data

import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder

/*
 * El enlace de alta del servidor intermedio (relay/): `wrtc-relay://relay.example.org:443?c=CÓDIGO&k=HUELLA`.
 * Lo da `wrtc-relay invite` (o otro teléfono ya dado de alta) y lo abre la cámara del sistema con
 * la app, como el de emparejar (Pairing.kt).
 *
 * Un enlace así puede venir de cualquiera. Lo peor que puede hacer uno ajeno es llevar el router a
 * un relay que no es el tuyo, que vería la web del router (cifrada, pero podría probar contraseñas
 * contra ella). Por eso aquí solo se lee y se valida, y la pantalla enseña a qué servidor se va a
 * conectar el router y pide confirmarlo, desde casa. La huella (k) es la del relay: con ella el
 * teléfono comprueba que habla con ese servidor y no con quien conteste en su dirección.
 */

private const val SCHEME = "wrtc-relay"
private const val MAX_PORT = 65535
private const val MAX_HOST = 253
private val HOST = Regex("^([A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?\\.)*[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?$")

/** Un código del relay: base32 de Crockford en grupos (ver relay/store.go), sin más signos. */
private val CODE = Regex("^[0-9A-Za-z]{4}(-[0-9A-Za-z]{4}){2}$")

/** Huella SHA-256 de una llave SSH, como la escribe ssh-keygen: 43 caracteres de base64 sin relleno. */
private val FINGERPRINT = Regex("^SHA256:[A-Za-z0-9+/]{43}$")

/** Lo que trae un enlace de alta: dónde está el relay, el código de un solo uso y su huella. */
data class RelayLink(val host: String, val port: Int, val code: String, val fingerprint: String) {
    /** "nombre:puerto", como lo usa el cliente del relay. */
    val address: String get() = "$host:$port"
}

/** Lee un enlace de alta. null si no lo es o trae algo que no se puede usar tal cual. */
fun parseRelayLink(uri: String?): RelayLink? {
    val parsed = try {
        URI(uri.orEmpty().trim())
    } catch (_: URISyntaxException) {
        null
    }
    if (parsed == null || !SCHEME.equals(parsed.scheme, ignoreCase = true)) return null
    val query = parsed.rawQuery.orEmpty().split('&').mapNotNull { part ->
        runCatching { part.substringBefore('=') to URLDecoder.decode(part.substringAfter('=', ""), "UTF-8") }.getOrNull()
    }.toMap()
    val host = parsed.host.orEmpty()
    val link = RelayLink(host, parsed.port, query["c"].orEmpty(), query["k"].orEmpty())
    val valid = host.length <= MAX_HOST && HOST.matches(host) && link.port in 1..MAX_PORT &&
        CODE.matches(link.code) && FINGERPRINT.matches(link.fingerprint)
    return link.takeIf { valid }
}
