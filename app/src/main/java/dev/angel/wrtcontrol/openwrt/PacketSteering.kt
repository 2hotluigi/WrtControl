package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.parental.applySafely
import dev.angel.wrtcontrol.parental.ensureNoPendingApply
import dev.angel.wrtcontrol.txt
import dev.angel.wrtcontrol.ubus.UbusCaller
import dev.angel.wrtcontrol.ubus.UbusClient
import dev.angel.wrtcontrol.ubus.UbusException
import dev.angel.wrtcontrol.ubus.callAs
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/*
 * Reparto del tráfico entre los núcleos del procesador (`packet_steering` en la sección `globals`
 * de /etc/config/network), como en LuCI (Red → Interfaces → Opciones globales). Lo aplica
 * /etc/init.d/packet_steering, que se recarga solo cuando cambia `network`. Sin la opción es "1"
 * (lo de serie); "2" usa todos los núcleos, lo que recomienda la página del GL-MT6000 en
 * openwrt.org para routers de 4 núcleos, sobre todo con SQM. Con la descarga de flujos por hardware
 * no importa: el tráfico no pasa por la CPU.
 */

/** Cuánto reparte el router el tráfico entre los núcleos. */
enum class Steering(val uci: String) {
    Off("0"),
    Default("1"),
    AllCpus("2"),
}

/** Lo que dice la sección `globals` (sin ella o sin la opción, lo de serie). */
internal fun steeringOf(globals: UciSection?): Steering = when (globals?.text("packet_steering")) {
    Steering.Off.uci -> Steering.Off
    Steering.AllCpus.uci -> Steering.AllCpus
    else -> Steering.Default
}

class PacketSteeringApi(private val ubus: UbusClient, private val writeLock: Mutex = Mutex()) {

    /** Cómo está, o null si el ACL no deja leer `network`. */
    suspend fun read(): Steering? = try {
        steeringOf(ubus.uciSections("network", "globals").firstOrNull())
    } catch (_: UbusException.AccessDenied) {
        null
    }

    /**
     * Lo cambia a [value], con reversión: se da por bueno si las redes que estaban levantadas lo
     * siguen (netifd se recarga con el cambio, aunque no debería tocarlas).
     */
    suspend fun set(value: Steering) = writeLock.withLock {
        val tx = ubus.openSession()
        tx.ensureNoPendingApply()
        val before = tx.uciSections("network", "globals")
        val globals = before.firstOrNull()
        if (steeringOf(globals) == value) return@withLock
        if (globals == null) {
            tx.uciAdd("network", uciSection("globals", "globals", "packet_steering" to value.uci))
        } else {
            tx.uciSet("network", globals.name, mapOf("packet_steering" to value.uci))
        }
        val up = tx.upInterfaces()
        tx.applySafely(
            failure = txt(R.string.steering_error_not_applied),
            isReverted = { fresh -> fresh.uciSections("network", "globals") == before },
            isLive = { tx.upInterfaces().containsAll(up) },
        )
    }

    private suspend fun UbusCaller.upInterfaces(): Set<String> =
        callAs<InterfaceDump>("network.interface", "dump").interfaces.filter { it.up }.map { it.name }.toSet()
}
