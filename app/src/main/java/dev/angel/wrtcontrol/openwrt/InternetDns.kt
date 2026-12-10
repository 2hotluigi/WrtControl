package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.Txt
import dev.angel.wrtcontrol.UserFacingException
import dev.angel.wrtcontrol.parental.applySafely
import dev.angel.wrtcontrol.parental.ensureNoPendingApply
import dev.angel.wrtcontrol.raw
import dev.angel.wrtcontrol.txt
import dev.angel.wrtcontrol.ubus.UbusCaller
import dev.angel.wrtcontrol.ubus.UbusClient
import dev.angel.wrtcontrol.ubus.UbusException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/*
 * El DNS de internet de la casa: a quién pregunta el router los nombres que no conoce. Lo de serie
 * es el DNS del proveedor de internet (lo que dio la WAN, en /tmp/resolv.conf.d). Se cambia en la
 * instancia principal de dnsmasq, como en LuCI (Red → DHCP y DNS → Reenvíos): `noresolv` para no
 * usar el del proveedor y una línea `server` por servidor. No hace falta reiniciar la WAN, y los
 * perfiles del control parental sin DNS para familias, que suben sus consultas a esta instancia,
 * salen por el mismo sitio.
 *
 * Lo que había antes se guarda en la propia sección (`wrtc_dns_noresolv` y `wrtc_dns_server`, como
 * hace https-dns-proxy con sus `doh_backup_*`) para dejarlo igual al volver al del proveedor. Los
 * `server` con dominio (`/lan.casa/192.168.1.5`, reenvíos que puso alguien) no se tocan.
 *
 * Solo IPv4: los servidores contestan también las preguntas de direcciones IPv6, y así no depende de
 * que el router tenga salida por IPv6.
 *
 * Esto no cifra nada: si el proveedor intercepta el puerto 53 (lo que se puede comprobar con
 * [InternetDnsApi.interception]), seguirá contestando él.
 */

/** Servicios de DNS que se pueden elegir. */
enum class DnsProvider(val id: String, val title: Txt, val summary: Txt, val servers: List<String>) {
    Cloudflare("cloudflare", raw("Cloudflare"), txt(R.string.dns_cloudflare_summary), listOf("1.1.1.1", "1.0.0.1")),
    Google("google", raw("Google"), txt(R.string.dns_google_summary), listOf("8.8.8.8", "8.8.4.4")),
    Quad9("quad9", raw("Quad9"), txt(R.string.dns_quad9_summary), listOf("9.9.9.9", "149.112.112.112")),
    AdGuard("adguard", raw("AdGuard"), txt(R.string.dns_adguard_summary), listOf("94.140.14.14", "94.140.15.15")),
}

/** A quién pregunta el router. */
sealed interface DnsChoice {
    /** El del proveedor de internet (lo de serie). */
    data object Isp : DnsChoice

    data class Provider(val provider: DnsProvider) : DnsChoice

    /** Otros servidores, puestos fuera de la app (en LuCI, a mano o por otro paquete). */
    data class Other(val servers: List<String>) : DnsChoice
}

/** El DNS de internet del router, o null si no tiene dnsmasq o el ACL no deja leerlo. */
data class InternetDns(val choice: DnsChoice)

/** ¿El proveedor de internet contesta él las consultas de DNS, vayan a donde vayan? */
enum class Interception {
    /** Contestó una pregunta mandada a una dirección donde no hay ningún servidor de DNS. */
    Intercepted,
    NotIntercepted,

    /** El router no tiene internet ahora: no se puede saber. */
    Unknown,
}

/** Dominio estable para comprobar que el DNS contesta (el mismo que usa el control parental). */
internal const val UPSTREAM_PROBE = "openwrt.org"

internal const val DNS_MARK = "wrtc_dns"
internal const val DNS_BACKUP_NORESOLV = "wrtc_dns_noresolv"
internal const val DNS_BACKUP_SERVER = "wrtc_dns_server"

/**
 * Dirección de documentación (RFC 5737): nadie contesta DNS ahí. Si llega respuesta, alguien entre
 * el router e internet se quedó con la pregunta.
 */
internal const val NO_DNS_SERVER = "192.0.2.1"

/** La instancia principal de dnsmasq: la primera que no es de la app (las de los perfiles son `wrtc_*`). */
internal fun mainDnsmasq(dhcp: List<UciSection>): UciSection? =
    dhcp.firstOrNull { it.type == "dnsmasq" && !it.name.startsWith("wrtc_") }

/** Un `server` que reenvía todo (sin `/dominio/` delante) es el DNS de internet. */
private fun isUpstream(server: String) = !server.startsWith("/")

/** Lo que dice la sección principal de dnsmasq. */
internal fun dnsChoiceOf(section: UciSection): DnsChoice {
    val upstream = section.items("server").filter(::isUpstream)
    val provider = DnsProvider.entries.firstOrNull { it.id == section.text(DNS_MARK) }
    return when {
        provider != null && upstream == provider.servers -> DnsChoice.Provider(provider)
        section.text("noresolv") == "1" && upstream.isNotEmpty() -> DnsChoice.Other(upstream)
        // Con servidores pero sin `noresolv`, dnsmasq usa los dos: también es otra cosa.
        upstream.isNotEmpty() -> DnsChoice.Other(upstream)
        else -> DnsChoice.Isp
    }
}

/** Una opción de la sección: [value] null la quita. */
internal sealed interface DnsOption {
    data class Text(val name: String, val value: String?) : DnsOption

    data class Items(val name: String, val values: List<String>) : DnsOption
}

/** Lo que hay que cambiar en [section] para preguntar a [target] (null: al del proveedor). */
internal fun dnsChanges(section: UciSection, target: DnsProvider?): List<DnsOption> {
    val all = section.items("server")
    val scoped = all.filterNot(::isUpstream)
    val ours = section.text(DNS_MARK) != null
    return if (target != null) {
        buildList {
            if (!ours) {
                // Lo de antes, para dejarlo igual al volver.
                add(DnsOption.Text(DNS_BACKUP_NORESOLV, section.text("noresolv")))
                add(DnsOption.Items(DNS_BACKUP_SERVER, all.filter(::isUpstream)))
            }
            add(DnsOption.Text("noresolv", "1"))
            add(DnsOption.Items("server", scoped + target.servers))
            add(DnsOption.Text(DNS_MARK, target.id))
        }
    } else if (ours) {
        listOf(
            DnsOption.Text("noresolv", section.text(DNS_BACKUP_NORESOLV)),
            DnsOption.Items("server", scoped + section.items(DNS_BACKUP_SERVER)),
            DnsOption.Text(DNS_MARK, null),
            DnsOption.Text(DNS_BACKUP_NORESOLV, null),
            DnsOption.Items(DNS_BACKUP_SERVER, emptyList()),
        )
    } else {
        // Ya no era de la app: lo de serie es sin servidores propios y usando el del proveedor.
        listOf(DnsOption.Text("noresolv", null), DnsOption.Items("server", scoped))
    }
}

class InternetDnsApi(private val ubus: UbusClient, private val writeLock: Mutex = Mutex()) {

    /** Cómo está, o null si no hay dnsmasq o el ACL no deja leer `dhcp`. */
    suspend fun read(): InternetDns? = try {
        mainDnsmasq(ubus.uciSections("dhcp", "dnsmasq"))?.let { InternetDns(dnsChoiceOf(it)) }
    } catch (_: UbusException.AccessDenied) {
        null
    }

    /**
     * Pregunta a [NO_DNS_SERVER] desde el router: si contesta alguien, el proveedor intercepta el
     * DNS y elegir otro servidor no cambia nada (hace falta DNS cifrado). null si el router no deja
     * usar nslookup.
     */
    suspend fun interception(): Interception? {
        if (ubus.lookup(UPSTREAM_PROBE) == Lookup.Unavailable) return null
        return when (ubus.resolve(UPSTREAM_PROBE, server = NO_DNS_SERVER).status) {
            Lookup.Resolved, Lookup.NxDomain -> Interception.Intercepted
            Lookup.Unavailable -> null
            Lookup.Failed -> if (ubus.lookup(UPSTREAM_PROBE) == Lookup.Resolved) Interception.NotIntercepted else Interception.Unknown
        }
    }

    /**
     * Cambia el DNS de internet a [target] (null: el del proveedor), con reversión: se da por bueno
     * si el router sigue resolviendo nombres. Antes se comprueba que [target] contesta desde el
     * router, para no aplicar algo que se va a deshacer.
     */
    suspend fun set(target: DnsProvider?) = writeLock.withLock {
        val tx = ubus.openSession()
        tx.ensureNoPendingApply()
        val before = tx.uciSections("dhcp", "dnsmasq")
        val section = mainDnsmasq(before) ?: throw UserFacingException(txt(R.string.dns_error_no_dnsmasq))
        val current = dnsChoiceOf(section)
        if (current == (target?.let { DnsChoice.Provider(it) } ?: DnsChoice.Isp)) return@withLock
        if (target != null && !tx.answers(target)) {
            throw UserFacingException(txt(R.string.dns_error_unreachable, target.title))
        }
        for (change in dnsChanges(section, target)) tx.stage(section.name, change)
        tx.applySafely(
            failure = txt(R.string.dns_error_not_applied),
            isReverted = { fresh -> fresh.uciSections("dhcp", "dnsmasq") == before },
            isLive = { tx.lookup(UPSTREAM_PROBE).let { it == Lookup.Resolved || it == Lookup.Unavailable } },
        )
    }

    /** ¿Contesta alguno de sus servidores desde el router? Sin nslookup no se puede saber: sí. */
    private suspend fun UbusCaller.answers(provider: DnsProvider): Boolean = provider.servers.any { ip ->
        resolve(UPSTREAM_PROBE, server = ip).status.let { it == Lookup.Resolved || it == Lookup.Unavailable }
    }

    private suspend fun UbusCaller.stage(section: String, change: DnsOption) {
        when (change) {
            is DnsOption.Text -> if (change.value != null) {
                uciSet("dhcp", section, mapOf(change.name to change.value))
            } else {
                deleteOption(section, change.name)
            }
            is DnsOption.Items -> if (change.values.isNotEmpty()) {
                uciSetList("dhcp", section, change.name, change.values)
            } else {
                deleteOption(section, change.name)
            }
        }
    }

    /** Quitar una opción que no está da "no encontrado" en rpcd: da igual. */
    private suspend fun UbusCaller.deleteOption(section: String, option: String) {
        try {
            uciDeleteOption("dhcp", section, option)
        } catch (_: UbusException.Status) {
        }
    }
}
