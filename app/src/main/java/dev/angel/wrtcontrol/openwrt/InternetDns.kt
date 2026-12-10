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
import dev.angel.wrtcontrol.ubus.UbusSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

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
 * El DNS normal no va cifrado: si el proveedor intercepta el puerto 53 (lo que se puede comprobar
 * con [InternetDnsApi.interception]), seguirá contestando él. Para eso está el DNS cifrado (ver
 * EncryptedDns.kt): un programa en el router (https-dns-proxy) habla con el proveedor por HTTPS y
 * escucha en 127.0.0.1, y dnsmasq le pregunta a él como a un servidor más.
 */

/** Servicios de DNS que se pueden elegir. [dohUrl]: su dirección de DNS sobre HTTPS (RFC 8484). */
enum class DnsProvider(val id: String, val title: Txt, val summary: Txt, val servers: List<String>, val dohUrl: String) {
    Cloudflare(
        "cloudflare", raw("Cloudflare"), txt(R.string.dns_cloudflare_summary), listOf("1.1.1.1", "1.0.0.1"),
        "https://cloudflare-dns.com/dns-query",
    ),
    Google("google", raw("Google"), txt(R.string.dns_google_summary), listOf("8.8.8.8", "8.8.4.4"), "https://dns.google/dns-query"),
    Quad9(
        "quad9", raw("Quad9"), txt(R.string.dns_quad9_summary), listOf("9.9.9.9", "149.112.112.112"),
        "https://dns.quad9.net/dns-query",
    ),
    AdGuard(
        "adguard", raw("AdGuard"), txt(R.string.dns_adguard_summary), listOf("94.140.14.14", "94.140.15.15"),
        "https://dns.adguard-dns.com/dns-query",
    ),
}

/** Cómo viajan las preguntas hasta el proveedor. */
enum class DnsProtocol(val id: String?) {
    /** Sin cifrar, al puerto 53: lo puede leer o contestar cualquiera por el camino. */
    Plain(null),

    /** Cifrado por HTTPS (DoH), con https-dns-proxy en el router. */
    Https("https"),
}

/** A quién pregunta el router. */
sealed interface DnsChoice {
    /** El del proveedor de internet (lo de serie). */
    data object Isp : DnsChoice

    data class Provider(val provider: DnsProvider, val protocol: DnsProtocol = DnsProtocol.Plain) : DnsChoice {
        /** A quién pregunta dnsmasq: el proveedor, o el programa del router que cifra. */
        val servers: List<String>
            get() = when (protocol) {
                DnsProtocol.Plain -> provider.servers
                DnsProtocol.Https -> listOf(DOH_SERVER)
            }
    }

    /** Otros servidores, puestos fuera de la app (en LuCI, a mano o por otro paquete). */
    data class Other(val servers: List<String>) : DnsChoice
}

/**
 * El DNS de internet del router. [fallback]: el DNS cifrado dejó de contestar y el vigilante volvió
 * al de antes hasta que vuelva. [dohInstalled]: está https-dns-proxy (si no, hay que instalarlo).
 */
data class InternetDns(val choice: DnsChoice, val fallback: Boolean = false, val dohInstalled: Boolean = false)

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
internal const val DNS_PROTO = "wrtc_dns_proto"

/** Lo pone el vigilante (ver EncryptedDns.kt) cuando vuelve al DNS de antes. */
internal const val DNS_FALLBACK = "wrtc_dns_fallback"

/**
 * Dirección de documentación (RFC 5737): nadie contesta DNS ahí. Si llega respuesta, alguien entre
 * el router e internet se quedó con la pregunta.
 */
internal const val NO_DNS_SERVER = "192.0.2.1"

/** La instancia principal de dnsmasq: la primera que no es de la app (las de los perfiles son `wrtc_*`). */
internal fun mainDnsmasq(dhcp: List<UciSection>): UciSection? =
    dhcp.firstOrNull { it.type == "dnsmasq" && !it.name.startsWith("wrtc_") }

/** Un `server` que reenvía todo (sin `/dominio/` delante) es el DNS de internet. */
internal fun isUpstream(server: String) = !server.startsWith("/")

/** ¿El vigilante volvió al DNS de antes porque el cifrado no contestaba? */
internal fun inFallback(section: UciSection): Boolean = section.text(DNS_FALLBACK) == "1" && section.text(DNS_PROTO) != null

/** Lo que dice la sección principal de dnsmasq. */
internal fun dnsChoiceOf(section: UciSection): DnsChoice {
    val upstream = section.items("server").filter(::isUpstream)
    val provider = DnsProvider.entries.firstOrNull { it.id == section.text(DNS_MARK) }
    val protocol = DnsProtocol.entries.firstOrNull { it.id == section.text(DNS_PROTO) } ?: DnsProtocol.Plain
    val ours = provider?.let { DnsChoice.Provider(it, protocol) }
    return when {
        ours != null && (upstream == ours.servers || inFallback(section)) -> ours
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
internal fun dnsChanges(section: UciSection, target: DnsChoice.Provider?): List<DnsOption> {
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
            add(DnsOption.Text(DNS_MARK, target.provider.id))
            add(DnsOption.Text(DNS_PROTO, target.protocol.id))
            add(DnsOption.Text(DNS_FALLBACK, null))
        }
    } else if (ours) {
        listOf(
            DnsOption.Text("noresolv", section.text(DNS_BACKUP_NORESOLV)),
            DnsOption.Items("server", scoped + section.items(DNS_BACKUP_SERVER)),
            DnsOption.Text(DNS_MARK, null),
            DnsOption.Text(DNS_PROTO, null),
            DnsOption.Text(DNS_FALLBACK, null),
            DnsOption.Text(DNS_BACKUP_NORESOLV, null),
            DnsOption.Items(DNS_BACKUP_SERVER, emptyList()),
        )
    } else {
        // Ya no era de la app: lo de serie es sin servidores propios y usando el del proveedor.
        listOf(DnsOption.Text("noresolv", null), DnsOption.Items("server", scoped))
    }
}

class InternetDnsApi(
    private val ubus: UbusClient,
    private val writeLock: Mutex = Mutex(),
    /** Lo que se espera a que el router vuelva a contestar tras instalar (rpcd se recarga). */
    installWaitMs: Long = INSTALL_WAIT_MS,
    pollMs: Long = DNS_POLL_MS,
) {
    private val doh = DohRouter(ubus, installWaitMs, pollMs)

    /** Cómo está, o null si no hay dnsmasq o el ACL no deja leer `dhcp`. */
    suspend fun read(): InternetDns? = try {
        mainDnsmasq(ubus.uciSections("dhcp", "dnsmasq"))?.let {
            InternetDns(dnsChoiceOf(it), fallback = inFallback(it), dohInstalled = ubus.dohInstalled())
        }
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
     * Instala https-dns-proxy y lo deja parado, desactivado y sin poder tocar dnsmasq ni el
     * cortafuegos (ver EncryptedDns.kt): al instalarse arranca solo y cambia el DNS de toda la casa.
     */
    suspend fun installDoh(tool: PackageTool) = writeLock.withLock {
        ubus.installPackages(tool, listOf(DOH_PACKAGE))
        doh.awaitRouter()
        // `stop` devuelve dnsmasq a como estaba (sus doh_backup_*) y quita sus reglas del cortafuegos.
        doh.stop()
        val tx = ubus.openSession()
        tx.ensureNoPendingApply()
        val before = tx.uciSections(DOH_CONFIG)
        val changes = dohChanges(before, null)
        if (changes.isEmpty()) return@withLock
        changes.forEach { tx.stageDoh(it) }
        tx.applySafely(
            failure = txt(R.string.dns_error_not_applied),
            isReverted = { fresh -> fresh.uciSections(DOH_CONFIG) == before },
            isLive = { tx.resolves(DNS_PORT) },
        )
    }

    /**
     * Cambia el DNS de internet a [target] (null: el del proveedor), con reversión: se da por bueno
     * si el router sigue resolviendo nombres (y, con DoH, si contesta https-dns-proxy). Sin cifrar,
     * antes se comprueba que [target] contesta desde el router, para no aplicar algo que se va a
     * deshacer. Con el DNS cifrado se deja puesto el vigilante; sin él, se quita.
     */
    suspend fun set(target: DnsChoice.Provider?) = writeLock.withLock {
        val tx = ubus.openSession()
        tx.ensureNoPendingApply()
        val before = tx.uciSections("dhcp", "dnsmasq")
        val section = mainDnsmasq(before) ?: throw UserFacingException(txt(R.string.dns_error_no_dnsmasq))
        val current = dnsChoiceOf(section)
        if (current == (target ?: DnsChoice.Isp) && !inFallback(section)) return@withLock
        val plan = DnsPlan(before, section, target, wasDoh = (current as? DnsChoice.Provider)?.protocol == DnsProtocol.Https)
        if (plan.toDoh && !tx.dohInstalled()) throw UserFacingException(txt(R.string.dns_error_doh_missing))
        if (target != null && !plan.toDoh && !tx.answers(target.provider)) {
            throw UserFacingException(txt(R.string.dns_error_unreachable, target.provider.title))
        }
        apply(tx, plan)
        if (plan.wasDoh && !plan.toDoh) {
            optional { doh.stop() }
            doh.setWatch(null)
        }
    }

    /** Prepara el cambio en la sesión [tx]; devuelve cómo estaba https-dns-proxy si se va a tocar. */
    private suspend fun stage(tx: UbusSession, plan: DnsPlan): List<UciSection>? {
        for (change in dnsChanges(plan.section, plan.target)) tx.stageDns(plan.section.name, change)
        val provider = plan.target?.provider?.takeIf { plan.toDoh } ?: return null
        val dohBefore = tx.uciSections(DOH_CONFIG)
        dohChanges(dohBefore, provider).forEach { tx.stageDoh(it) }
        // El vigilante, antes de aplicar: no hace nada mientras dnsmasq no apunte al DNS cifrado.
        doh.setWatch(dnsWatchScript(plan.section.name, DOH_PORT, provider.servers.first()))
        return dohBefore
    }

    private suspend fun apply(tx: UbusSession, plan: DnsPlan) {
        val dohBefore = stage(tx, plan)
        try {
            tx.applySafely(
                failure = txt(if (plan.toDoh) R.string.dns_error_doh_not_applied else R.string.dns_error_not_applied),
                isReverted = { fresh ->
                    fresh.uciSections("dhcp", "dnsmasq") == plan.before && (dohBefore == null || fresh.uciSections(DOH_CONFIG) == dohBefore)
                },
                afterApply = { if (plan.toDoh) doh.start() },
                afterRevert = { if (plan.toDoh && !plan.wasDoh) doh.stop() },
                isLive = { tx.resolves(DNS_PORT) && (!plan.toDoh || tx.resolves(DOH_PORT)) },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            if (!plan.wasDoh) withContext(NonCancellable) { optional { doh.setWatch(null) } }
            throw e
        }
    }
}

/** Lo que se va a cambiar: de [section] (en [before]) a [target]. */
private class DnsPlan(val before: List<UciSection>, val section: UciSection, val target: DnsChoice.Provider?, val wasDoh: Boolean) {
    val toDoh: Boolean get() = target?.protocol == DnsProtocol.Https
}

private const val DNS_PORT = 53
private const val INSTALL_WAIT_MS = 45_000L
private const val DNS_POLL_MS = 1_000L

/** ¿Contesta alguno de sus servidores desde el router? Sin nslookup no se puede saber: sí. */
private suspend fun UbusCaller.answers(provider: DnsProvider): Boolean = provider.servers.any { ip ->
    resolve(UPSTREAM_PROBE, server = ip).status.let { it == Lookup.Resolved || it == Lookup.Unavailable }
}

/** ¿Resuelve el DNS del router en [port]? Sin nslookup no se puede saber: sí. */
private suspend fun UbusCaller.resolves(port: Int): Boolean =
    lookup(UPSTREAM_PROBE, port).let { it == Lookup.Resolved || it == Lookup.Unavailable }

private suspend fun UbusCaller.stageDns(section: String, change: DnsOption) {
    when (change) {
        is DnsOption.Text -> if (change.value != null) {
            uciSet("dhcp", section, mapOf(change.name to change.value))
        } else {
            deleteDhcpOption(section, change.name)
        }
        is DnsOption.Items -> if (change.values.isNotEmpty()) {
            uciSetList("dhcp", section, change.name, change.values)
        } else {
            deleteDhcpOption(section, change.name)
        }
    }
}

/** Quitar una opción que no está da "no encontrado" en rpcd: da igual. */
private suspend fun UbusCaller.deleteDhcpOption(section: String, option: String) {
    try {
        uciDeleteOption("dhcp", section, option)
    } catch (_: UbusException.Status) {
        // No estaba.
    }
}

/** Lo que el router puede no dejar hacer al deshacer o limpiar: no debe tapar el error de verdad. */
private suspend fun <T> optional(block: suspend () -> T): T? = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (@Suppress("TooGenericExceptionCaught", "SwallowedException") e: Exception) {
    null
}
