package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.UserFacingException
import dev.angel.wrtcontrol.addons.routerLog
import dev.angel.wrtcontrol.txt
import dev.angel.wrtcontrol.ubus.UbusCaller
import dev.angel.wrtcontrol.ubus.UbusException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random

/** Lo que la protección contra amenazas ha cortado y lo que deja pasar (ver ThreatLog.kt). */
class ThreatPermitsApi internal constructor(
    private val ubus: UbusCaller,
    private val writeLock: Mutex = Mutex(),
    private val pollMs: Long = POLL_MS,
    private val updateMinute: () -> Int = { Random.nextInt(MINUTES_PER_HOUR) },
) {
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
    }

    /** Escribe la lista y la carga. Si banIP no llega a cargarla, la deja como estaba. */
    private suspend fun change(edit: (String) -> String) {
        awaitIdle()
        val before = ubus.fileRead(BANIP_ALLOWLIST) ?: throw UserFacingException(txt(R.string.threats_error_permit_denied))
        val after = edit(before)
        if (after == before) return
        ubus.fileWrite(BANIP_ALLOWLIST, after)
        var loaded = false
        try {
            loaded = reload()
        } finally {
            if (!loaded) withContext(NonCancellable) { restore(before) }
        }
        if (!loaded) throw UserFacingException(txt(R.string.threats_error_permit))
    }

    private suspend fun restore(before: String) = try {
        ubus.fileWrite(BANIP_ALLOWLIST, before)
    } catch (_: UbusException) {
        // Sin llegar al router no hay más que hacer: la próxima lectura dirá qué quedó.
    }

    private suspend fun awaitIdle() {
        withTimeoutOrNull(RELOAD_TIMEOUT_MS) { while (threatsIdle(runtime()) == false) delay(pollMs) }
            ?: throw UserFacingException(txt(R.string.threats_error_busy))
    }

    /**
     * Recarga y espera a que termine: su fichero de estado cambia (lleva la hora) y vuelve a "active".
     * Unos segundos después de cada carga banIP aún rechaza órdenes, y `rc init` no lo dice: si no se le
     * ve empezar, se insiste.
     */
    private suspend fun reload(): Boolean {
        val before = runtime()
        return withTimeoutOrNull(RELOAD_TIMEOUT_MS) {
            do {
                askReload()
            } while (!started(before))
            while (threatsIdle(runtime()) != true) delay(pollMs)
            true
        } ?: false
    }

    private suspend fun started(before: String): Boolean = withTimeoutOrNull(START_TIMEOUT_MS) {
        while (runtime() == before) delay(pollMs)
        true
    } ?: false

    private suspend fun askReload() {
        try {
            ubus.initAction(BANIP_SERVICE, "reload")
        } catch (_: UbusException.Refused) {
            // Aún ocupado: se vuelve a pedir.
        } catch (_: UbusException.Status) {
            // Igual, por `rc init`.
        }
    }

    private suspend fun runtime(): String = ubus.fileRead(BANIP_RUNTIME).orEmpty()
}

/** De sobra para unas horas; el registro de serie (128 KB) guarda unas 1.000. */
private const val LOG_LINES = 2_000

private const val RELOAD_TIMEOUT_MS = 120_000L

/** En la VM empieza en menos de un segundo. */
private const val START_TIMEOUT_MS = 5_000L

/** Quita los permisos que acababan de madrugada, sin recargar: al apagar la protección ya no hay tarea que los quite. */
internal suspend fun UbusCaller.dropNightlyPermits() {
    val before = fileRead(BANIP_ALLOWLIST) ?: return
    val after = withPermits(before) { it.untilNight }
    if (after != before) fileWrite(BANIP_ALLOWLIST, after)
}
