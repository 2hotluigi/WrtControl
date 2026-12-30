package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.ubus.UbusJson
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject

/*
 * Protección contra amenazas con banIP (luci-app-banip): el router baja listas públicas de
 * direcciones maliciosas y corta lo que va a ellas desde casa o llega de ellas. Comprobado en la VM
 * con banIP 1.9.2 (25.12) y leyendo el código de la 1.5.6 (24.10):
 *
 * - Pone sus reglas en una tabla propia de nftables (`inet banIP`): no toca la de fw4 ni las del
 *   control parental. Si algo falla (no hay internet al arrancar, no bajan las listas) no bloquea nada.
 * - De serie trae cosas que en una casa dan problemas, y la app las apaga ([threatOptions]):
 *   - Bloquea para siempre a quien falle la contraseña de LuCI o de SSH (`ban_logterm`): el teléfono
 *     del dueño se quedaría fuera por equivocarse. Con `ban_loglimit 0` no mira el registro.
 *   - Límites de conexiones nuevas desde internet para toda la casa (10 por segundo): cortarían un
 *     servidor propio con visitas. fw4 ya trae el suyo contra inundaciones.
 * - Las direcciones de los móviles se comparten y alguna puede estar en una lista: el puerto de
 *   WireGuard se deja siempre abierto (`ban_allowflag`) para no perder el acceso desde fuera.
 *   WireGuard no contesta a quien no tiene clave.
 * - Con `ban_logoutbound`, cada bloqueo de salida queda en el registro con el aparato y el destino.
 *   Solo desde 25.12: en 24.10 el límite de apuntes va en la misma regla que corta, y lo que pasa de
 *   10 conexiones por segundo no se cortaría.
 * - En 24.10 quita los repetidos entre todas las listas sin mirar su sentido: una dirección de una
 *   lista de salida desaparecería de una de entrada. Con `ban_deduplicate 0` se queda en las dos.
 * - En 24.10 `hagezi` solo mira los puertos de la web; con `ban_feedreset`, todos, como en 25.12.
 * - En 24.10, si no tiene apuntada la tarjeta de red de internet (`ban_dev`, la primera vez), lee su
 *   configuración dos veces sin vaciarla y procesa cada lista dos veces a la vez, sobre los mismos
 *   ficheros: `hagezi` podía quedarse vacía. La app la deja apuntada; si cambia, banIP la corrige.
 * - Mientras carga las listas (y 5 s más) no acepta `restart`: sale con error y sigue con lo de
 *   antes. `stop` sí lo acepta siempre, así que se para y se arranca.
 * - No actualiza las listas solo: lo hace una línea del crontab, una vez al día. Esa línea también
 *   arregla un cambio a medias: si el router deshizo la configuración pero banIP seguía en marcha,
 *   al ver que está apagado quita sus reglas.
 * - `nft get element` y `banip report` tardan muchos segundos con listas grandes. Los contadores se
 *   leen del resumen de reglas (`nft --terse`), que no trae las direcciones y sale en 0,1 s.
 */

internal const val BANIP_PACKAGE = "luci-app-banip"
internal const val BANIP_SERVICE = "banip"
internal const val BANIP_CONFIG = "banip"
internal const val BANIP_FEEDS = "/etc/banip/banip.feeds"

/** Marca la configuración que puso la app (banIP no hace caso de las opciones que no conoce). */
internal const val BANIP_MARK = "wrtc"

internal const val MIB = 1024L * 1024

/** banIP no admite routers de menos de 256 MB; el sistema da siempre algo menos de lo que hay. */
internal const val BANIP_MIN_MEMORY = 200L * MIB

/** Lo que ocupa con sus dependencias (gawk y sus bibliotecas) en 25.12 es 1,7 MB: con algo de margen. */
internal const val BANIP_SPACE_KIB = 3_000L

/** Qué corta una lista: lo que sale de casa hacia esas direcciones, lo que llega de ellas, o las dos cosas. */
enum class ThreatDirection(val option: String) { In("ban_feedin"), Out("ban_feedout"), Both("ban_feedinout") }

/**
 * Las listas que usa la app, con los nombres que les da banIP (el de 25.12 y, si cambia, el de 24.10).
 * Pocas y con pocos errores: con 207 direcciones de 96 sitios corrientes no bloqueaban ninguna.
 */
enum class ThreatList(val names: List<String>, val direction: ThreatDirection) {
    /** Servidores que controlan equipos infectados. */
    Feodo(listOf("feodo"), ThreatDirection.Both),

    /** Redes enteras en manos de delincuentes. */
    Spamhaus(listOf("spamhaus", "drop"), ThreatDirection.Both),
    EmergingThreats(listOf("threat"), ThreatDirection.Both),

    /** Virus, estafas y suplantaciones: solo importa que nadie de casa vaya. */
    Hagezi(listOf("hagezi"), ThreatDirection.Out),

    /** Quien va atacando por internet: solo importa que no entre. */
    CinsScore(listOf("cinsscore"), ThreatDirection.In),
    DShield(listOf("dshield"), ThreatDirection.In),
}

/** Lo que cuentan las reglas de banIP cargadas en el router. */
data class ThreatCounters(
    /** Las listas que ya tienen reglas (sin las propias de banIP, `allowlist` y `blocklist`). */
    val lists: Set<String>,
    /** Paquetes cortados que iban de casa a una dirección maliciosa. */
    val outgoing: Long,
    /** Paquetes cortados que llegaban de una. */
    val incoming: Long,
)

/** Cómo está la protección contra amenazas. */
sealed interface ThreatGuard {
    /** El router tiene poca memoria para las listas. */
    data object LowMemory : ThreatGuard

    /** No está instalado. */
    data class Missing(val fits: Boolean) : ThreatGuard

    /** banIP ya estaba configurado sin la app: no se toca. */
    data class Foreign(val on: Boolean, val counters: ThreatCounters?) : ThreatGuard

    /**
     * [counters] null: el router no deja verlos o aún no ha cargado nada. [missing]: las listas
     * elegidas que no han cargado (no bajaron, o aún está en ello).
     */
    data class Ready(val on: Boolean, val counters: ThreatCounters?, val missing: Set<String> = emptySet()) : ThreatGuard {
        val loading: Boolean get() = on && counters?.lists.isNullOrEmpty()
    }
}

/** Opciones que solo tiene puestas quien usa banIP por su cuenta. */
private val FOREIGN_LISTS = listOf(
    "ban_feed", "ban_feedin", "ban_feedout", "ban_feedinout", "ban_country", "ban_region", "ban_asn", "ban_allowurl",
    "ban_vlanallow", "ban_vlanblock", "ban_allowflag",
)

internal fun ownsThreats(section: UciSection): Boolean = section.text(BANIP_MARK) == "1"

/** ¿Lo configuró alguien sin la app? Recién instalado viene apagado y sin listas. */
internal fun foreignThreats(section: UciSection): Boolean = !ownsThreats(section) && (
    section.text("ban_enabled") == "1" || section.text("ban_allowlistonly") == "1" ||
        FOREIGN_LISTS.any { section.items(it).isNotEmpty() }
    )

/**
 * De las listas elegidas en [section], las que faltan entre las cargadas ([counters]). Sin ninguna
 * cargada no falta una: está empezando. `feodo` no cuenta: hay días que viene vacía.
 */
internal fun missingThreatLists(section: UciSection, counters: ThreatCounters?): Set<String> {
    val loaded = counters?.lists.orEmpty()
    return if (loaded.isEmpty()) emptySet() else section.items("ban_feed").toSet() - loaded - ThreatList.Feodo.names.toSet()
}

/** Lo que hay en `banip.feeds`: las listas que conoce esta versión de banIP y si sabe apuntar sin dejar de cortar. */
internal data class ThreatFeeds(val names: Set<String>, val safeLog: Boolean)

/** Lee [json] (`banip.feeds`); sin listas si no se entiende. El formato de 24.10 separa `rule_4` y `rule_6`. */
internal fun parseThreatFeeds(json: String): ThreatFeeds {
    val feeds = try {
        UbusJson.parseToJsonElement(json) as? JsonObject
    } catch (_: SerializationException) {
        null
    }.orEmpty()
    return ThreatFeeds(feeds.keys, safeLog = feeds.values.none { "rule_4" in (it as? JsonObject).orEmpty() })
}

/** Lo que se escribe en la sección de banIP: opciones sueltas y listas (una vacía se quita). */
internal data class ThreatOptions(val values: Map<String, String>, val lists: Map<String, List<String>>)

/**
 * La configuración de la app. [feeds]: lo que trae esta versión de banIP; [wan]: las
 * interfaces de internet; [vpnPorts]: los puertos de WireGuard del router; [wanDevices]: las tarjetas
 * de red de internet (ver arriba).
 */
internal fun threatOptions(
    feeds: ThreatFeeds,
    wan: List<String>,
    vpnPorts: List<Int>,
    wanDevices: List<String> = emptyList(),
): ThreatOptions {
    val chosen = ThreatList.entries.mapNotNull { list -> list.names.firstOrNull { it in feeds.names }?.let { list to it } }
    return ThreatOptions(
        values = mapOf(
            BANIP_MARK to "1",
            "ban_enabled" to "1",
            "ban_autodetect" to "1",
            "ban_allowlistonly" to "0",
            "ban_loglimit" to "0",
            "ban_autoblocklist" to "0",
            "ban_synlimit" to "0",
            "ban_udplimit" to "0",
            "ban_icmplimit" to "0",
            "ban_nftcount" to "0",
            "ban_deduplicate" to "0",
            "ban_loginbound" to "0",
            "ban_logprerouting" to "0",
            "ban_logoutbound" to if (feeds.safeLog) "1" else "0",
            // Un aparato infectado insiste sin parar: que no llene el registro del router.
            "ban_logratelimit" to "1",
            "ban_nftloglevel" to "notice",
        ),
        lists = mapOf(
            "ban_feed" to chosen.map { it.second },
            "ban_feedreset" to chosen.filter { it.first == ThreatList.Hagezi }.map { it.second },
            "ban_trigger" to wan,
            "ban_dev" to wanDevices,
            "ban_allowflag" to vpnFlags(vpnPorts),
        ) +
            ThreatDirection.entries.associate { d -> d.option to chosen.filter { it.first.direction == d }.map { it.second } },
    )
}

private fun vpnFlags(ports: List<Int>): List<String> = if (ports.isEmpty()) emptyList() else listOf("udp") + ports.map { it.toString() }

/** Los puertos en los que escucha WireGuard, según /etc/config/network. */
internal fun wireGuardPorts(network: List<UciSection>): List<Int> =
    network.filter { it.type == "interface" && it.text("proto") == "wireguard" }
        .mapNotNull { it.text("listen_port")?.toIntOrNull() }.distinct().sorted()

/** Los puertos que banIP deja pasar siempre en [section]. */
internal fun allowsPorts(section: UciSection, ports: List<Int>): Boolean = section.items("ban_allowflag") == vpnFlags(ports)
