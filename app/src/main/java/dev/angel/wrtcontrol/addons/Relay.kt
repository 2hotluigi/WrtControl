package dev.angel.wrtcontrol.addons

import dev.angel.wrtcontrol.openwrt.UciSection
import java.nio.ByteBuffer
import java.util.Base64

/*
 * Acceso remoto por el servidor intermedio (relay/): el router sale hacia el relay con `dbclient -R`
 * (Dropbear, que trae cualquier OpenWrt) y el teléfono entra por el relay hasta la web del router.
 * Sin instalar nada y sin abrir puertos en casa.
 *
 * El ACL de LuCI no deja ejecutar dbclient, pero sí escribir en /etc/luci-uploads/ y en el
 * crontab de root y reiniciar cron (comprobado en 24.10 y 25.12). Así que la app deja:
 *
 * - /etc/luci-uploads/wrtc-relay.key: la llave del router, en el formato de Dropbear (no lee la
 *   de OpenSSH). La crea el teléfono, que da de alta su parte pública en el relay.
 * - /etc/luci-uploads/wrtc-relay.sh: el script (resources/.../wrtc-relay.sh) que abre el túnel si
 *   no está abierto, con la llave del relay fijada.
 * - Un bloque propio en el crontab que lanza el script cada minuto:
 *
 *   # wrtcontrol: acceso remoto por el relay. Lo escribe la app WrtControl: cámbialo desde ella.
 *   # wrtcontrol relay relay.example.org 443
 *   * * * * * sh /etc/luci-uploads/wrtc-relay.sh
 *   # wrtcontrol: fin del relay
 *
 * Que el túnel se abrió se ve en el registro del router (dbclient escribe ahí con UseSyslog) y en
 * la lista de procesos (luci.getProcessList); para cerrarlo, /bin/kill. Los dos los deja el ACL.
 */

const val RELAY_KEY = "/etc/luci-uploads/wrtc-relay.key"
const val RELAY_SCRIPT = "/etc/luci-uploads/wrtc-relay.sh"

private const val ED25519 = "ssh-ed25519"
private const val ED25519_LEN = 32
private const val MAX_PORT = 65535
private const val MAX_HOST = 253
private val HOST = Regex("^([A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?\\.)*[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?$")
private val BASE64 = Regex("^[A-Za-z0-9+/]+={0,2}$")

/** Dónde está el relay y su llave (la línea `ssh-ed25519 AAAA…`), tal como la da el enlace de alta. */
data class RelayEndpoint(val host: String, val port: Int, val hostKey: String) {
    /** ¿Se puede escribir tal cual en el script? Nombre o IPv4, puerto válido y llave ed25519. */
    val isValid: Boolean
        get() = host.length <= MAX_HOST && HOST.matches(host) && port in 1..MAX_PORT && ed25519Key(hostKey) != null
}

/** Lo que la app ve del relay en el router: a dónde sale (del bloque del crontab). */
data class RelayTarget(val host: String, val port: Int)

/** La llave del router: semilla y parte pública de ed25519 (32 bytes cada una). */
class RelayRouterKey(private val seed: ByteArray, private val publicKey: ByteArray) {
    init {
        require(seed.size == ED25519_LEN && publicKey.size == ED25519_LEN) { "llave ed25519 de 32 bytes" }
    }

    /** La parte pública como en authorized_keys, para darla de alta en el relay. */
    val authorizedKey: String
        get() = "$ED25519 " + Base64.getEncoder().encodeToString(sshString(ED25519.toByteArray()) + sshString(publicKey))

    /** La llave privada en el formato de Dropbear: string "ssh-ed25519" + string(semilla + pública). */
    fun dropbear(): ByteArray = sshString(ED25519.toByteArray()) + sshString(seed + publicKey)
}

private fun sshString(b: ByteArray): ByteArray = ByteBuffer.allocate(Int.SIZE_BYTES + b.size).putInt(b.size).put(b).array()

/** Los 32 bytes de una llave `ssh-ed25519 AAAA…`, o null si no lo es. */
internal fun ed25519Key(line: String): ByteArray? {
    val parts = line.trim().split(' ')
    val blob = if (parts.size == 2 && parts[0] == ED25519 && BASE64.matches(parts[1])) {
        runCatching { Base64.getDecoder().decode(parts[1]) }.getOrNull()
    } else {
        null
    }
    val header = sshString(ED25519.toByteArray()) + ByteBuffer.allocate(Int.SIZE_BYTES).putInt(ED25519_LEN).array()
    return blob?.takeIf { it.size == header.size + ED25519_LEN && it.copyOf(header.size).contentEquals(header) }
        ?.copyOfRange(header.size, header.size + ED25519_LEN)
}

/**
 * A dónde manda el túnel lo que llega del teléfono: la web HTTPS del router según uhttpd
 * (`listen_https`), como `127.0.0.1:443`. Solo direcciones IPv4 (dbclient no entiende otras en
 * `-R`): "todas" (0.0.0.0) es 127.0.0.1. null si uhttpd no escucha por HTTPS en IPv4.
 */
internal fun relayTarget(uhttpd: List<UciSection>): String? =
    uhttpd.filter { it.type == "uhttpd" }.flatMap { it.items("listen_https") }.firstNotNullOfOrNull(::ipv4Target)

/** "0.0.0.0:443", "443" o "192.168.1.1:443" → a dónde conectar; null si es IPv6 o no se entiende. */
private fun ipv4Target(entry: String): String? {
    val host = entry.substringBeforeLast(':', "")
    val port = entry.substringAfterLast(':').toIntOrNull()?.takeIf { it in 1..MAX_PORT }
    return when {
        port == null || entry.startsWith("[") -> null
        host == "" || host == "0.0.0.0" -> "127.0.0.1:$port"
        host.split('.').size == IPV4_PARTS -> "$host:$port"
        else -> null
    }
}

private const val IPV4_PARTS = 4

/** El script del router con los datos de [endpoint] y [target] (ver resources/.../wrtc-relay.sh). */
internal fun relayScript(endpoint: RelayEndpoint, target: String): String {
    require(endpoint.isValid) { "relay no válido" }
    val template = checkNotNull(RelayEndpoint::class.java.getResourceAsStream("wrtc-relay.sh")) { "falta wrtc-relay.sh" }
        .bufferedReader().use { it.readText() }
    return template.replace("\r\n", "\n")
        .replace("@HOST@", endpoint.host)
        .replace("@PORT@", endpoint.port.toString())
        .replace("@HOSTKEY@", endpoint.hostKey.trim())
        .replace("@TARGET@", target)
}

/** PID de los túneles de la app en la lista de procesos (`dbclient …` con su llave, no otros). */
internal fun relayTunnels(processes: List<Pair<String, String>>): List<String> =
    processes.filter { (_, command) -> command.startsWith("dbclient ") && RELAY_KEY in command }.map { it.first }
