package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.UserFacingException
import dev.angel.wrtcontrol.addons.routerLog
import dev.angel.wrtcontrol.txt
import dev.angel.wrtcontrol.ubus.UbusCaller
import dev.angel.wrtcontrol.ubus.UbusException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.random.Random

/** Lo que la protección contra amenazas ha cortado y lo que deja pasar (ver ThreatLog.kt). */
class ThreatPermitsApi internal constructor(
    private val ubus: UbusCaller,
    private val writeLock: Mutex = Mutex(),
    private val pollMs: Long = POLL_MS,
    private val updateMinute: () -> Int = { Random.nextInt(MINUTES_PER_HOUR) },
) {
    private val reloader = BanipReload(ubus, pollMs)

    /** Lo último que cortó y lo que se deja pasar, o null si la app no gestiona la protección de este router. */
    suspend fun read(): ThreatActivity? {
        val section = ifAvailable { ubus.threatSection() }?.takeIf(::ownsThreats) ?: return null
        val recorded = section.text("ban_logoutbound") == "1"
        return ThreatActivity(
            recorded,
            blocks = if (recorded) parseThreatBlocks(ubus.routerLog(LOG_LINES).orEmpty()) else emptyList(),
            permits = parsePermits(ubus.fileRead(BANIP_ALLOWLIST).orEmpty()),
        )
    }

    /** Deja pasar una dirección aunque esté en las listas; si ya se dejaba, cambia hasta cuándo. */
    suspend fun allow(permit: ThreatPermit) = writeLock.withLock {
        require(isIpAddress(permit.address)) { "No es una dirección" }
        ensureOn()
        // La línea que retira los permisos de un día.
        ubus.scheduleThreats(updateMinute())
        change { withPermits(it, permit) { old -> old.address == permit.address } }
    }

    /** Vuelve a cortar una dirección permitida. */
    suspend fun revoke(address: String) = writeLock.withLock {
        ensureOn()
        change { withPermits(it) { old -> old.address == address } }
    }

    private suspend fun ensureOn() {
        val section = ubus.threatSection()
        if (section == null || !ownsThreats(section) || !section.enabled) throw UserFacingException(txt(R.string.threats_error_off))
        // En 24.10 su ACL no deja leer cómo va la carga, y sin bloqueos apuntados no hay qué permitir.
        if (section.text("ban_logoutbound") != "1") throw UserFacingException(txt(R.string.threats_blocked_unrecorded))
    }

    /**
     * Escribe la lista y la carga. Si banIP no llega a empezar, la deja como estaba; si empezó, ya la
     * ha leído (es lo primero que carga) y volver atrás dejaría el fichero distinto de lo que vale.
     */
    private suspend fun change(edit: (String) -> String) {
        reloader.awaitIdle()
        val before = ubus.fileRead(BANIP_ALLOWLIST) ?: throw UserFacingException(txt(R.string.threats_error_permit_denied))
        val after = edit(before)
        if (after == before) return
        ubus.fileWrite(BANIP_ALLOWLIST, after)
        var started = false
        try {
            started = reloader.start()
        } finally {
            if (!started) withContext(NonCancellable) { restore(before) }
        }
        val problem = when {
            !started -> R.string.threats_error_permit
            !reloader.finished() -> R.string.threats_error_permit_slow
            else -> return
        }
        throw UserFacingException(txt(problem))
    }

    private suspend fun restore(before: String) = try {
        ubus.fileWrite(BANIP_ALLOWLIST, before)
    } catch (_: UbusException) {
        // Sin llegar al router no hay más que hacer: la próxima lectura dirá qué quedó.
    }
}

/** De sobra para unas horas; el registro de serie (128 KB) guarda unas 1.000. */
private const val LOG_LINES = 2_000

/** Quita los permisos que acababan de madrugada, sin recargar: al apagar la protección ya no hay tarea que los quite. */
internal suspend fun UbusCaller.dropNightlyPermits() {
    val before = fileRead(BANIP_ALLOWLIST) ?: return
    val after = withPermits(before) { it.untilNight }
    if (after != before) fileWrite(BANIP_ALLOWLIST, after)
}
