package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.R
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

/** Que el router recupere internet solo (ver Recovery.kt): leerlo, encenderlo y apagarlo. */
class RecoveryApi internal constructor(
    private val ubus: UbusClient,
    private val writeLock: Mutex = Mutex(),
) {
    /** null: el router no deja leerlo. */
    suspend fun read(): Recovery? {
        val sections = ifAvailable { ubus.uciSections("system") }
        val crontab = ifAvailable { ubus.fileRead(CRONTAB) }
        if (sections == null || crontab == null) return null
        val own = sections.ours()
        return Recovery(
            // Sin su línea no lo lanza nadie, diga lo que diga la configuración.
            on = own != null && RECOVER_MARK in crontab,
            outages = own?.items("event").orEmpty().mapNotNull(::parseOutage).sortedByDescending { it.start },
            downSince = own?.text("down")?.toLongOrNull(),
        )
    }

    /** Lo enciende o lo apaga, con reversión. Encenderlo se da por bueno cuando el router comprueba que tiene internet. */
    suspend fun set(on: Boolean) = writeLock.withLock {
        val tx = ubus.openSession()
        tx.ensureNoPendingApply()
        if (on) turnOn(tx) else turnOff(tx)
    }

    private suspend fun turnOn(tx: UbusSession) {
        val layout = tx.homeLayout()
        val home = layout.inside ?: layout.home.toSet()
        val out = tx.callAs<InterfaceDump>("network.interface", "dump").interfaces.filter { it.up && it.hasDefaultRoute }
        // Un punto de acceso sale a internet por la red de casa: reiniciarla la cortaría entera.
        if (out.isNotEmpty() && out.all { it.name in home }) throw UserFacingException(txt(R.string.recover_error_access_point))
        val existed = tx.uciSections("system").ours() != null
        var done = false
        try {
            // Antes de aplicar: sin la sección, el script no hace nada.
            install()
            // Si estaba la sección pero no la línea, ya está arreglado.
            if (!existed) {
                tx.uciAdd("system", uciSection(RECOVER_MARK, RECOVER_MARK, "home" to home.sorted()))
                tx.apply(R.string.recover_error_not_applied, wasOn = false) { it?.text("ready") == "1" }
            }
            done = true
        } finally {
            // También si se cancela: que no se quede cron lanzándolo para nada.
            if (!done) withContext(NonCancellable) { cleanUp() }
        }
    }

    private suspend fun turnOff(tx: UbusSession) {
        val section = tx.uciSections("system").ours()
        if (section != null) {
            tx.uciDelete("system", section.name)
            tx.apply(R.string.recover_error_not_stopped, wasOn = true) { it == null }
        }
        withContext(NonCancellable) { uninstall() }
    }

    private suspend fun UbusSession.apply(failure: Int, wasOn: Boolean, isLive: (UciSection?) -> Boolean) = applySafely(
        failure = txt(failure),
        isReverted = { fresh -> (fresh.uciSections("system").ours() != null) == wasOn },
        rollbackSeconds = RECOVER_ROLLBACK_SECONDS,
        verifyTimeoutMs = RECOVER_TIMEOUT_MS,
        isLive = { isLive(uciSections("system").ours()) },
    )

    /** Lo que importa contar es por qué no se encendió: si esto falla, el script se quita solo (no hace nada sin su sección). */
    private suspend fun cleanUp() {
        try {
            uninstall()
        } catch (_: UbusException) {
            // El router no contesta.
        }
    }

    private suspend fun install() {
        val before = ubus.crontab()
        ubus.fileWrite(RECOVER_SCRIPT, recoverScript(), mode = OWNER_ONLY)
        val after = withRecoverLine(before, on = true)
        if (after != before) {
            ubus.fileWrite(CRONTAB, after, mode = OWNER_ONLY)
            ubus.initAction("cron", "enable")
            ubus.initAction("cron", "restart")
        }
    }

    private suspend fun uninstall() {
        val before = ubus.crontab()
        val after = withRecoverLine(before, on = false)
        if (after != before) {
            ubus.fileWrite(CRONTAB, after, mode = OWNER_ONLY)
            ubus.initAction("cron", if (hasCronJobs(after)) "restart" else "stop")
        }
        ifAvailable { ubus.fileRemove(RECOVER_SCRIPT) }
    }
}

/** cron lo lanza cada minuto, y la primera comprobación puede tardar unos segundos más. */
private const val RECOVER_TIMEOUT_MS = 100_000L
private const val RECOVER_ROLLBACK_SECONDS = 130

/** rw------- */
private const val OWNER_ONLY = 0x180

private fun List<UciSection>.ours(): UciSection? = firstOrNull { it.type == RECOVER_MARK }

private suspend fun UbusCaller.crontab(): String = fileRead(CRONTAB) ?: throw UserFacingException(txt(R.string.recover_error_cron_denied))
