package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.UserFacingException
import dev.angel.wrtcontrol.parental.ChangeRevertedException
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

/** La protección contra amenazas del router (ver Threats.kt): leerla, instalarla, encenderla y apagarla. */
class ThreatsApi internal constructor(
    private val ubus: UbusClient,
    private val writeLock: Mutex = Mutex(),
    private val pollMs: Long = POLL_MS,
    /** Minuto de la madrugada en que se actualizan las listas: al azar, para no ir todos a la vez a por ellas. */
    private val updateMinute: () -> Int = { Random.nextInt(MINUTES_PER_HOUR) },
) {
    suspend fun read(): ThreatGuard {
        val section = ifAvailable { ubus.threatSection() }
        if (section == null) {
            val info = ubus.callAs<SystemInfo>("system", "info")
            return when {
                info.memory.total in 1 until BANIP_MIN_MEMORY -> ThreatGuard.LowMemory
                else -> ThreatGuard.Missing(fits = info.root?.let { it.avail >= BANIP_SPACE_KIB } ?: true)
            }
        }
        val counters = ifAvailable { ubus.threatCounters() }
        val enabled = section.text("ban_enabled") == "1"
        return if (foreignThreats(section)) {
            ThreatGuard.Foreign(enabled, counters)
        } else {
            // Con reglas puestas está bloqueando, diga lo que diga la configuración: que se pueda apagar.
            ThreatGuard.Ready(on = enabled || counters != null, counters, missingThreatLists(section, counters))
        }
    }

    /** Instala banIP. Se queda apagado: hay que encenderlo con [set]. */
    suspend fun install() = writeLock.withLock {
        val tool = ubus.installedPackages()?.tool ?: throw UserFacingException(txt(R.string.threats_error_cannot_install))
        ubus.installPackages(tool, listOf(BANIP_PACKAGE))
        ubus.awaitAfterInstall(BANIP_CONFIG, pollMs)
    }

    /** Enciende o apaga la protección, con reversión: se da por buena si carga alguna lista y el router sigue con internet. */
    suspend fun set(on: Boolean) = writeLock.withLock {
        if (on) turnOn() else turnOff()
    }

    /**
     * Si la protección está encendida y han cambiado los puertos de WireGuard, los vuelve a dejar
     * abiertos (ver Threats.kt). Se llama al dar acceso remoto.
     */
    suspend fun syncVpnPorts() = writeLock.withLock {
        val section = ifAvailable { ubus.threatSection() } ?: return@withLock
        val on = ownsThreats(section) && section.text("ban_enabled") == "1"
        if (on && !allowsPorts(section, wireGuardPorts(ubus.uciSections("network")))) turnOn()
    }

    private suspend fun turnOn() {
        val tx = ubus.openSession()
        tx.ensureNoPendingApply()
        val before = stageOn(tx)
        // Antes de aplicar: si el cambio se queda a medias, esta línea lo arregla (ver Threats.kt).
        ubus.scheduleThreats(updateMinute())
        var restarted = false
        try {
            tx.applySafely(
                failure = txt(R.string.threats_error_not_applied),
                isReverted = { fresh -> fresh.threatSection()?.sameSwitch(before) == true },
                afterApply = {
                    runTolerant("enable")
                    relaunch()
                    restarted = true
                },
                afterRevert = { if (before.enabled) relaunch() else stopAndDisable() },
                rollbackSeconds = LOAD_ROLLBACK_SECONDS,
                verifyTimeoutMs = LOAD_TIMEOUT_MS,
                // Si ya estaba encendida, las reglas de antes no dicen que valga la configuración nueva.
                isLive = { (restarted || !before.enabled) && tx.threatCounters()?.lists?.isNotEmpty() == true && tx.hasDns() },
            )
        } catch (e: ChangeRevertedException) {
            // Solo si se sabe que quedó parada: en la duda, la línea es la que lo arregla.
            if (!before.enabled) withContext(NonCancellable) { dropUpdatesIfStopped(tx) }
            throw e
        }
    }

    /** Deshaciendo un cambio: si esto falla, lo que hay que contar es por qué se deshizo. */
    private suspend fun dropUpdatesIfStopped(tx: UbusSession) {
        try {
            if (tx.threatCounters() == null) ubus.scheduleThreats(null)
        } catch (_: UbusException) {
            // La línea que se queda no hace daño: con banIP apagado, solo comprueba que no haya reglas.
        }
    }

    /** Prepara en [tx] la configuración de la app, sin aplicarla, y devuelve la sección como estaba. */
    private suspend fun stageOn(tx: UbusSession): UciSection {
        val before = tx.threatSection()
        val wan = tx.callAs<InterfaceDump>("network.interface", "dump").interfaces.filter { it.hasDefaultRoute && it.up }
        val options = threatOptions(
            feeds = parseThreatFeeds(tx.fileRead(BANIP_FEEDS).orEmpty()),
            wan = wan.map { it.name },
            vpnPorts = wireGuardPorts(tx.uciSections("network")),
            // Si banIP ya la tiene apuntada, la suya.
            wanDevices = before?.items("ban_dev").orEmpty().ifEmpty { wan.mapNotNull { it.l3Device ?: it.device }.distinct() },
        )
        val problem = when {
            before == null -> R.string.threats_error_missing
            foreignThreats(before) -> R.string.threats_error_foreign
            options.lists.getValue("ban_feed").isEmpty() -> R.string.threats_error_no_lists
            else -> null
        }
        if (before == null || problem != null) throw UserFacingException(txt(problem ?: R.string.threats_error_missing))
        tx.stageThreats(before, options)
        return before
    }

    private suspend fun turnOff() {
        val tx = ubus.openSession()
        tx.ensureNoPendingApply()
        val before = tx.threatSection() ?: return
        if (foreignThreats(before)) throw UserFacingException(txt(R.string.threats_error_foreign))
        if (before.enabled) {
            tx.uciSet(BANIP_CONFIG, before.name, mapOf("ban_enabled" to "0"))
            tx.applySafely(
                failure = txt(R.string.threats_error_not_stopped),
                isReverted = { fresh -> fresh.threatSection()?.sameSwitch(before) == true },
                // Sin desactivarlo aún: si el router lo deshace, tiene que poder volver a arrancar.
                afterApply = { ubus.banipAction("stop") },
                afterRevert = { relaunch() },
                isLive = { tx.threatCounters() == null },
            )
        }
        stopAndDisable()
        if (tx.threatCounters() != null) throw UserFacingException(txt(R.string.threats_error_not_stopped))
        ifAvailable { ubus.dropNightlyPermits() }
        ubus.scheduleThreats(null)
    }

    /** Vuelve a arrancar banIP aunque esté a medias de cargar (ver Threats.kt). */
    private suspend fun relaunch() {
        // Si el router tarda en contestar, hace el trabajo igual: que no se quede sin arrancar.
        runTolerant("stop")
        try {
            ubus.banipAction("start")
        } catch (_: UbusException.Network) {
            // Quizá solo se perdió la respuesta. Si ya está arrancando, pedirlo otra vez no hace nada.
            ubus.banipAction("start")
        }
    }

    /** En 24.10, con banIP apagado en su configuración, estas órdenes acaban en error aunque hagan su trabajo. */
    private suspend fun stopAndDisable() {
        runTolerant("stop")
        runTolerant("disable")
    }

    private suspend fun runTolerant(action: String) {
        try {
            ubus.banipAction(action)
        } catch (_: UbusException.Refused) {
            // Se comprueba después si quedan reglas puestas.
        } catch (_: UbusException.Status) {
            // Igual, por `rc init`.
        } catch (_: UbusException.Network) {
            // Tarda más de lo que espera la app, o se cortó: lo mismo.
        }
    }
}

internal const val MINUTES_PER_HOUR = 60

/** Bajar y cargar las listas tarda 15 s en la VM; en un router lento o con una mala conexión, más. */
private const val LOAD_TIMEOUT_MS = 150_000L
private const val LOAD_ROLLBACK_SECONDS = 180

internal val UciSection.enabled: Boolean get() = text("ban_enabled") == "1"

/** banIP escribe en su configuración (la WAN que encuentra) al arrancar: se compara solo lo que cambia la app. */
private fun UciSection.sameSwitch(other: UciSection): Boolean =
    enabled == other.enabled && ownsThreats(this) == ownsThreats(other) && items("ban_allowflag") == other.items("ban_allowflag")

internal suspend fun UbusCaller.threatSection(): UciSection? = uciSections(BANIP_CONFIG).firstOrNull { it.type == "banip" }

private suspend fun UbusSession.stageThreats(section: UciSection, options: ThreatOptions) {
    uciSet(BANIP_CONFIG, section.name, options.values)
    for ((name, values) in options.lists) {
        when {
            values.isNotEmpty() -> uciSetList(BANIP_CONFIG, section.name, name, values)
            section.items(name).isNotEmpty() -> uciDeleteOption(BANIP_CONFIG, section.name, name)
        }
    }
}

/** Las reglas de banIP cargadas, con el mismo comando que la página de estado de LuCI; null si no hay. */
private suspend fun UbusCaller.threatCounters(): ThreatCounters? {
    val result = exec("/usr/sbin/nft", listOf("--terse", "--json", "list", "ruleset"))
    if (result.code != 0) throw UbusException.Protocol("nft terminó con código ${result.code}")
    return parseThreatCounters(result.stdout)
}

/** ¿El router resuelve nombres de internet? Sin nslookup no se puede saber: sí. */
private suspend fun UbusCaller.hasDns(): Boolean = lookup(UPSTREAM_PROBE).let { it == Lookup.Resolved || it == Lookup.Unavailable }

/** Lo que puede faltar (paquete sin instalar, sin permiso): null en vez de error. Si no se llega al router, sí falla. */
internal suspend fun <T> ifAvailable(block: suspend () -> T): T? = try {
    block()
} catch (_: UbusException.AccessDenied) {
    null
} catch (_: UbusException.Status) {
    null
} catch (_: UbusException.Protocol) {
    null
}
