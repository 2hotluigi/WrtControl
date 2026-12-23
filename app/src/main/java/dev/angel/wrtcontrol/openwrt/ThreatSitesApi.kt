package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.Txt
import dev.angel.wrtcontrol.UserFacingException
import dev.angel.wrtcontrol.parental.applySafely
import dev.angel.wrtcontrol.parental.ensureNoPendingApply
import dev.angel.wrtcontrol.txt
import dev.angel.wrtcontrol.ubus.UbusCaller
import dev.angel.wrtcontrol.ubus.UbusClient
import dev.angel.wrtcontrol.ubus.UbusException
import dev.angel.wrtcontrol.ubus.UbusSession
import dev.angel.wrtcontrol.ubus.callAs
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.random.Random

/** El bloqueo de sitios peligrosos del router (ver ThreatSites.kt). */
class ThreatSitesApi internal constructor(
    private val ubus: UbusClient,
    private val writeLock: Mutex = Mutex(),
    private val updateMinute: () -> Int = { Random.nextInt(MINUTES_PER_HOUR) },
) {
    /** null: el router no tiene dnsmasq o no deja leerlo. */
    suspend fun read(): ThreatSites? {
        val section = ifAvailable { mainDnsmasq(ubus.uciSections("dhcp", "dnsmasq")) } ?: return null
        val on = section.text(SITES_MARK) == "1"
        val memory = ubus.callAs<SystemInfo>("system", "info").memory.total
        return if (!on && memory in 1 until BANIP_MIN_MEMORY) {
            ThreatSites.LowMemory
        } else {
            ThreatSites.Ready(on, sites = if (on) ubus.sitesLoaded(section) else null, allowed = section.items(SITES_ALLOW))
        }
    }

    /** Enciende o apaga el bloqueo, con reversión. Encenderlo se da por bueno cuando la lista está cargada y hay DNS. */
    suspend fun set(on: Boolean) = writeLock.withLock {
        val tx = ubus.openSession()
        val section = tx.mainSection()
        if (on) {
            // Antes de aplicar: sin la marca en dnsmasq, el script no hace nada.
            install(section)
            // Si se deshace, la línea se queda: en la próxima vuelta, el script quita la lista si llegó a ponerla.
            apply(tx, section, R.string.sites_error_not_applied, mapOf(SITES_MARK to "1")) {
                tx.sitesLoaded(section) != null && tx.resolvesNames(section)
            }
        } else {
            apply(tx, section, R.string.sites_error_not_stopped, mapOf(SITES_MARK to null)) {
                tx.sitesLoaded(section) == null && tx.resolvesNames(section)
            }
            withContext(NonCancellable) { ifAvailable { uninstall() } }
        }
    }

    /** Deja abrir [site] y lo que cuelga de él (con [allow]) o lo vuelve a bloquear. */
    suspend fun permit(site: String, allow: Boolean) = writeLock.withLock {
        val name = siteName(site) ?: throw UserFacingException(txt(R.string.sites_error_name))
        val tx = ubus.openSession()
        val section = tx.mainSection()
        if (section.text(SITES_MARK) != "1") throw UserFacingException(txt(R.string.sites_error_off))
        val before = section.items(SITES_ALLOW)
        val after = if (allow) (before + name).distinct() else before - name
        if (after == before) return@withLock
        install(section)
        apply(tx, section, R.string.sites_error_permit, mapOf(SITES_ALLOW to after)) {
            // La lista nueva ya está puesta cuando el nombre responde como toca; volver a bloquear puede no notarse.
            tx.sitesLoaded(section) != null && tx.resolvesNames(section) &&
                (!allow || tx.resolveAt(section, name).status != Lookup.NxDomain)
        }
    }

    private suspend fun apply(
        tx: UbusSession,
        section: UciSection,
        failure: Int,
        changes: Map<String, Any?>,
        isLive: suspend () -> Boolean,
    ) {
        for ((option, value) in changes) tx.stage(section, option, value)
        tx.applySafely(
            failure = txt(failure),
            isReverted = { fresh -> mainDnsmasq(fresh.uciSections("dhcp", "dnsmasq")) == section },
            rollbackSeconds = SITES_ROLLBACK_SECONDS,
            verifyTimeoutMs = SITES_TIMEOUT_MS,
            isLive = isLive,
        )
    }

    private suspend fun install(section: UciSection) {
        val before = ubus.crontab(txt(R.string.sites_error_cron_denied))
        val after = withSitesLine(before, on = true)
        // Si ya estaba, con su minuto: solo se cambia al encender.
        if (after != before || ubus.fileRead(SITES_SCRIPT).isNullOrEmpty()) {
            val port = section.text("port")?.toIntOrNull() ?: DEFAULT_DNS_PORT
            ubus.fileWrite(SITES_SCRIPT, threatSitesScript(section.name, port, updateMinute()), mode = OWNER_ONLY)
        }
        if (after != before) {
            ubus.fileWrite(CRONTAB, after, mode = OWNER_ONLY)
            ubus.initAction("cron", "enable")
            ubus.initAction("cron", "restart")
        }
    }

    private suspend fun uninstall() {
        val before = ubus.crontab(txt(R.string.sites_error_cron_denied))
        val after = withSitesLine(before, on = false)
        if (after != before) {
            ubus.fileWrite(CRONTAB, after, mode = OWNER_ONLY)
            ubus.initAction("cron", if (hasCronJobs(after)) "restart" else "stop")
        }
        ubus.fileRemove(SITES_SCRIPT)
    }
}

private const val DEFAULT_DNS_PORT = 53

/** cron lo lanza cada minuto y bajar y cargar la lista tarda 17 s en la VM; en un router lento, más. */
private const val SITES_TIMEOUT_MS = 180_000L
private const val SITES_ROLLBACK_SECONDS = 210

/** rw------- */
private const val OWNER_ONLY = 0x180

private suspend fun UbusSession.mainSection(): UciSection {
    ensureNoPendingApply()
    return mainDnsmasq(uciSections("dhcp", "dnsmasq")) ?: throw UserFacingException(txt(R.string.dns_error_no_dnsmasq))
}

private suspend fun UbusSession.stage(section: UciSection, option: String, value: Any?) {
    when {
        value is String -> uciSet("dhcp", section.name, mapOf(option to value))
        value is List<*> && value.isNotEmpty() -> uciSetList("dhcp", section.name, option, value.map { it.toString() })
        section.options[option] != null -> uciDeleteOption("dhcp", section.name, option)
    }
}

private suspend fun UbusCaller.crontab(denied: Txt): String = fileRead(CRONTAB) ?: throw UserFacingException(denied)

private suspend fun UbusCaller.resolveAt(section: UciSection, name: String): Resolution =
    resolve(name, section.text("port")?.toIntOrNull() ?: DEFAULT_DNS_PORT)

private suspend fun UbusCaller.resolvesNames(section: UciSection): Boolean = resolveAt(section, UPSTREAM_PROBE).status == Lookup.Resolved

/** Cuántos sitios tiene cargados dnsmasq, o null si ninguno. */
private suspend fun UbusCaller.sitesLoaded(section: UciSection): Int? =
    resolveAt(section, SITES_CANARY).addresses.firstNotNullOfOrNull(::sitesCount)
