package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.ubus.UbusJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import java.time.LocalDate
import java.time.LocalDateTime

/*
 * nlbwmon (luci-app-nlbwmon): cuenta lo que gasta cada aparato de casa, por periodos (de serie,
 * meses que empiezan el día 1). Mira las conexiones del cortafuegos (conntrack), no la tarjeta:
 * suma lo que pasa entre la red de casa y fuera. Lo que la app necesita de él, comprobado en 24.10
 * y 25.12:
 *
 * - Su ACL deja `nlbwmon-action download -g mac,ip`: una fila por aparato y dirección, con lo
 *   recibido (`rx_bytes`, lo que baja el aparato) y lo enviado. El propio router sale como un
 *   aparato más (con la IP de su WAN) y se quita. Lo que no se sabe de quién es sale con la MAC
 *   00:00:...: no es un aparato, pero su dirección puede decir de qué red es (ver NetworkUsage.kt).
 * - Cuenta en RAM y lo guarda en `database_directory` cada `commit_interval` (24 h de serie) y al
 *   apagarse. De serie es /var/lib/nlbwmon, también RAM: al reiniciar se pierde todo. A diferencia
 *   de vnStat, se cambia por UCI (su ACL deja escribir la config `nlbwmon`) y el servicio se recarga
 *   solo. Al cambiarlo empieza de cero: se hace al instalar.
 * - Tarda hasta `refresh_interval` (30 s) en contar una conexión abierta.
 * - Solo cuenta las conexiones con un lado en `local_network` y el otro fuera (si los dos son
 *   locales o ninguno, las descarta). De serie son los rangos privados de IPv4 y la red `lan`, que
 *   su init traduce a sus subredes, también las de IPv6. Con el IPv6 en relay (odhcpd reparte en
 *   casa el prefijo del proveedor tal cual), la `lan` solo tiene la ULA: las direcciones públicas
 *   de los aparatos no son de ninguna red local y todo su IPv6 se pierde. La app añade ese prefijo
 *   ([relayPrefixes]) y lo anota en [NLBW_OWN_NETWORKS] para cambiarlo si el proveedor lo cambia.
 * - Puede quedarse parado: sigue encendido pero deja de apuntar (visto en una casa tras diez días
 *   encendido, con "Netlink receive failure: Out of memory" en el registro; al cambiar de mes el
 *   periodo nuevo quedó vacío del todo). Reiniciar el servicio lo arregla y no pierde lo guardado.
 *   La app lo nota solo cuando el periodo lleva un rato empezado y no tiene ni una fila
 *   ([nlbwStalled]): ni siquiera la del propio router, que siempre habla con internet. Si se para
 *   a mitad de periodo las cifras se quedan quietas y desde aquí no se distingue de una casa vacía.
 */

internal const val NLBW_ACTION = "/usr/libexec/nlbwmon-action"

/** Lo que se instala: trae nlbwmon y el permiso de LuCI para usarlo desde la app. */
const val NLBW_PACKAGE = "luci-app-nlbwmon"

/** Donde la app deja la base de nlbwmon: en la flash, para que no se pierda al reiniciar. */
const val NLBW_DIR = "/etc/wrtc_nlbwmon"

/** Cada cuánto guarda en la flash: una vez por hora, como vnStat (de serie, una vez al día). */
internal const val NLBW_COMMIT_INTERVAL = "1h"

/** Lo que la app ha añadido a `local_network` (lista en la misma sección), para poder quitarlo luego. */
internal const val NLBW_OWN_NETWORKS = "wrtc_local_network"

/** Lo que ocupa con lo que necesita (unos 250 KB), con margen. */
const val NLBW_SPACE_KIB = 1024L

/** Cuánto lleva empezado un periodo sin una sola fila para dar a nlbwmon por parado. */
internal const val NLBW_STALL_HOURS = 1L

/**
 * ¿Está nlbwmon parado? El periodo que empezó el día [periodStart] no tiene ninguna fila ([rows])
 * y, por el reloj del router ([now]), lleva empezado más de [NLBW_STALL_HOURS]. Sin saber cuándo
 * empezó o qué hora es en el router, no se dice nada.
 */
internal fun nlbwStalled(rows: Int, periodStart: LocalDate?, now: LocalDateTime?): Boolean =
    rows == 0 && periodStart != null && now != null && now >= periodStart.atStartOfDay().plusHours(NLBW_STALL_HOURS)

/** Lo que ha gastado un aparato en el periodo en curso. */
data class DeviceUsage(val mac: String, val receivedBytes: Long, val sentBytes: Long) {
    val totalBytes: Long get() = receivedBytes + sentBytes
}

/** Si el router cuenta lo que gasta cada aparato (nlbwmon) y qué le falta. */
sealed interface DeviceRecorder {
    /** No está instalado. [freeKiB]: el espacio libre del router (null si no se sabe). */
    data class Missing(val freeKiB: Long?) : DeviceRecorder {
        val fits: Boolean get() = freeKiB == null || freeKiB >= NLBW_SPACE_KIB
    }

    /** Instalado, pero lo guarda en la RAM: se perdería al reiniciar. */
    data object NeedsSetup : DeviceRecorder

    /**
     * Cuenta y guarda: lo de cada aparato este periodo, de más a menos. [monthly]: el periodo es el
     * mes desde el día 1 (lo de serie); si no, el que se puso en LuCI. [missesIpv6]: con el IPv6 en
     * relay, aún no tiene el prefijo de casa (o el proveedor lo cambió) y no cuenta lo de IPv6.
     * [periods]: el día en que empieza cada periodo que tiene guardado, del más reciente (el de
     * ahora) al más antiguo; vacío si no se pudo preguntar. [networks]: lo de cada red. [hardwareOffload]:
     * con la descarga de flujos por hardware, las cifras pueden quedarse cortas. [stalled]: sigue
     * encendido pero no apunta nada ([nlbwStalled]); hay que reiniciarlo.
     */
    data class Ready(
        val devices: List<DeviceUsage>,
        val monthly: Boolean = true,
        val missesIpv6: Boolean = false,
        val periods: List<LocalDate> = emptyList(),
        val networks: List<NetworkUsage> = emptyList(),
        val hardwareOffload: Boolean = false,
        val stalled: Boolean = false,
    ) : DeviceRecorder
}

/** ¿Hay algo que ofrecer para que cuente bien? Instalarlo, configurarlo, reiniciarlo o ajustar el IPv6. */
val DeviceRecorder.needsSomething: Boolean get() = this !is DeviceRecorder.Ready || missesIpv6 || stalled

/** Lo que da `nlbwmon-action periods`: el día en que empieza cada periodo guardado. */
@Serializable
internal data class NlbwPeriods(val periods: List<String> = emptyList())

/** Los periodos de `nlbwmon-action periods`, del más reciente al más antiguo; lo que no es una fecha, fuera. */
internal fun parsePeriods(json: String): List<LocalDate> {
    val periods = try {
        UbusJson.decodeFromString(NlbwPeriods.serializer(), json).periods
    } catch (_: SerializationException) {
        emptyList()
    } catch (_: IllegalArgumentException) {
        emptyList()
    }
    return periods.mapNotNull { runCatching { LocalDate.parse(it) }.getOrNull() }.distinct().sortedDescending()
}

/** Lo que da `nlbwmon-action download`: el nombre de cada columna y las filas. */
@Serializable
internal data class NlbwJson(val columns: List<String> = emptyList(), val data: List<List<JsonPrimitive>> = emptyList())

private const val NO_MAC = "00:00:00:00:00:00"

/** Una fila de lo contado: lo de una dirección de un aparato. [mac] en mayúsculas; null si nlbwmon no la sabe. */
internal data class NlbwRow(val mac: String?, val ip: String?, val receivedBytes: Long, val sentBytes: Long)

/** Las filas contadas, sin las del propio router (las de una de sus direcciones, [routerAddresses]). */
internal fun parseUsageRows(json: NlbwJson, routerAddresses: Set<String>): List<NlbwRow> {
    val mac = json.columns.indexOf("mac")
    val ip = json.columns.indexOf("ip")
    val rx = json.columns.indexOf("rx_bytes")
    val tx = json.columns.indexOf("tx_bytes")
    if (mac < 0 || rx < 0 || tx < 0) return emptyList()
    return json.data
        .filter { row -> row.size == json.columns.size }
        .map { row ->
            NlbwRow(
                mac = row[mac].contentOrNull?.uppercase()?.takeIf { it.isNotBlank() && it != NO_MAC },
                ip = if (ip < 0) null else row[ip].contentOrNull,
                receivedBytes = row[rx].longOrNull ?: 0,
                sentBytes = row[tx].longOrNull ?: 0,
            )
        }
        .filter { it.ip == null || it.ip !in routerAddresses }
}

/** Lo de cada aparato, de más a menos, sumando sus direcciones. Fuera lo que no tiene MAC. */
internal fun usageByDevice(rows: List<NlbwRow>): List<DeviceUsage> = rows
    .filter { it.mac != null }
    .groupBy { it.mac!! }
    .map { (mac, mine) -> DeviceUsage(mac, mine.sumOf { it.receivedBytes }, mine.sumOf { it.sentBytes }) }
    .filter { it.totalBytes > 0 }
    .sortedByDescending { it.totalBytes }

/** ¿Guarda nlbwmon donde lo deja la app, cada hora? Según su sección de /etc/config/nlbwmon. */
internal fun nlbwKeepsData(section: UciSection): Boolean =
    section.text("database_directory") == NLBW_DIR && section.text("commit_interval") == NLBW_COMMIT_INTERVAL

/** Las direcciones del propio router, para no contarlo como un aparato de casa. */
internal fun routerAddresses(interfaces: List<NetInterface>): Set<String> =
    interfaces.flatMap { it.ipv4 + it.routerIpv6 }.map { it.address }.toSet()

/**
 * ¿Reparte el router en casa el IPv6 del proveedor tal cual (relay)? Lo dice una sección de
 * /etc/config/dhcp que no sea la de la WAN (`master`) con `ra` o `ndp` en relay.
 */
internal fun ipv6Relay(dhcp: List<UciSection>): Boolean =
    dhcp.any { it.text("master") != "1" && (it.text("ra") == RELAY || it.text("ndp") == RELAY) }

private const val RELAY = "relay"

/**
 * Los prefijos IPv6 públicos de los aparatos con el IPv6 en relay: las rutas de la salida a
 * internet hacia su red (la /64 del proveedor, sin la ruta por defecto). Vacío sin relay.
 */
internal fun relayPrefixes(interfaces: List<NetInterface>, relay: Boolean): List<String> =
    if (!relay) {
        emptyList()
    } else {
        interfaces.filter { it.up && it.hasDefaultRoute }
            .flatMap { it.routes }
            .filter { it.mask in 1..MAX_IPV6_MASK && isGlobalIpv6(it.target) }
            .map { "${it.target.lowercase()}/${it.mask}" }
            .distinct()
    }

private const val MAX_IPV6_MASK = 128

/** Unicast global de IPv6 (2000::/3): lo que da el proveedor, no la ULA (fd..) ni la de enlace (fe80). */
private fun isGlobalIpv6(address: String): Boolean =
    ':' in address && address.substringBefore(':').toIntOrNull(radix = HEX)?.let { it in GLOBAL_FIRST..GLOBAL_LAST } == true

private const val HEX = 16
private const val GLOBAL_FIRST = 0x2000
private const val GLOBAL_LAST = 0x3fff

/**
 * Las redes locales de nlbwmon con los prefijos [wanted] y sin los que la app puso antes y ya no
 * valen. Lo que puso otro se queda.
 */
internal fun nlbwNetworks(section: UciSection, wanted: List<String>): List<String> {
    val stale = (section.items(NLBW_OWN_NETWORKS) - wanted.toSet()).toSet()
    val current = section.items("local_network")
    return (current - stale) + wanted.filter { it !in current }
}
