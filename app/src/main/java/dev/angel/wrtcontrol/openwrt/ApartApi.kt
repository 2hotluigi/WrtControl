package dev.angel.wrtcontrol.openwrt

import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.UserFacingException
import dev.angel.wrtcontrol.parental.applySafely
import dev.angel.wrtcontrol.parental.ensureNoPendingApply
import dev.angel.wrtcontrol.parental.normalizeMac
import dev.angel.wrtcontrol.txt
import dev.angel.wrtcontrol.ubus.UbusCaller
import dev.angel.wrtcontrol.ubus.UbusClient
import dev.angel.wrtcontrol.ubus.UbusSession
import dev.angel.wrtcontrol.ubus.callAs
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Lo que hay en el router de la red apartada y las reservas de los aparatos. */
private data class ApartState(val network: UciSection?, val dhcp: List<UciSection>)

private suspend fun UbusCaller.apartState() = ApartState(
    uciSections("network").firstOrNull { it.name == APART_INTERFACE },
    uciSections("dhcp").filter { it.type == "host" || it.name == APART_POOL },
)

/** Aparta aparatos de la red de casa y los devuelve (ver Apart.kt). Con reversión automática. */
class ApartApi(private val ubus: UbusClient, private val writeLock: Mutex = Mutex()) {

    /**
     * Aparta el aparato [mac] ([on]) o lo devuelve a la red de casa. La primera vez crea la red
     * apartada; al devolver el último, la quita. Si ya está como se pide, no hace nada.
     */
    suspend fun set(mac: String, on: Boolean) = writeLock.withLock {
        val device = normalizeMac(mac) ?: throw UserFacingException(txt(R.string.devices_error_mac))
        val tx = ubus.openSession()
        tx.ensureNoPendingApply()
        val before = tx.apartState()
        // Si después del cambio tiene que haber red apartada; null, que no hay nada que cambiar.
        val network = (if (on) tx.apart(device, before) else tx.bringBack(device, before)) ?: return@withLock
        tx.applySafely(
            failure = txt(R.string.apart_error_not_applied),
            isReverted = { fresh -> fresh.apartState() == before },
            isLive = { tx.live(network) },
        )
    }

    /** Prepara la red apartada (si falta) y la reserva de [mac] en ella. Null si ya estaba. */
    private suspend fun UbusSession.apart(mac: String, state: ApartState): Boolean? {
        val router = state.network?.text("ipaddr")?.substringBefore('/') ?: newNetwork()
        val hosts = state.dhcp.filter { it.type == "host" }
        val records = parseDeviceRecords(hosts)
        val record = records.firstOrNull { it.mac == mac }
        val net = IpAddress(router, APART_MASK_BITS)
        val pool = state.dhcp.any { it.name == APART_POOL }
        if (record?.fixedIp?.let { ipv4InSubnet(it, net) } == true && state.network != null && pool) return null
        if (!pool) uciAdd("dhcp", apartPool())
        val ip = freeApartIp(router, records.mapNotNull { it.fixedIp }.toSet() + router)
            ?: throw UserFacingException(txt(R.string.apart_error_full))
        writeHost(hostChange(hosts, record, mac, record?.label, ip))
        return true
    }

    /** Crea la interfaz de la red apartada sobre el puente de la red de casa y devuelve su dirección. */
    private suspend fun UbusSession.newNetwork(): String {
        val interfaces = callAs<InterfaceDump>("network.interface", "dump").interfaces
        val home = interfaces.firstOrNull { it.name == homeLayout().main }
        val device = home?.device ?: throw UserFacingException(txt(R.string.apart_error_no_home))
        val address = freeApartAddress(interfaces, home.ipv4.firstOrNull()?.address)
        uciAdd("network", apartInterface(address, device))
        return address
    }

    /** Quita la reserva apartada de [mac] y, si era el último, la red (devuelve false). Null si no estaba apartado. */
    private suspend fun UbusSession.bringBack(mac: String, state: ApartState): Boolean? {
        val net = state.network?.text("ipaddr")?.substringBefore('/')?.let { IpAddress(it, APART_MASK_BITS) }
        val hosts = state.dhcp.filter { it.type == "host" }
        val apart = parseDeviceRecords(hosts).filter { r -> net != null && r.fixedIp?.let { ipv4InSubnet(it, net) } == true }
        val record = apart.firstOrNull { it.mac == mac } ?: return null
        writeHost(hostChange(hosts, record, mac, record.label, null))
        val last = apart.size == 1
        if (last) {
            if (state.dhcp.any { it.name == APART_POOL }) uciDelete("dhcp", APART_POOL)
            uciDelete("network", APART_INTERFACE)
        }
        return !last
    }

    /**
     * dnsmasq sigue contestando, la red de casa sigue levantada y la apartada está como debe
     * ([network]): con su dirección en el router o, si se quitó, ya sin ella.
     */
    private suspend fun UbusSession.live(network: Boolean): Boolean {
        val dns = serviceRunning("dnsmasq") != false && lookup("localhost") != Lookup.Failed
        val interfaces = callAs<InterfaceDump>("network.interface", "dump").interfaces
        val home = interfaces.any { it.name == homeLayout().main && it.up }
        val apart = interfaces.firstOrNull { it.name == APART_INTERFACE }
        return dns && home && if (network) apart?.up == true && apart.ipv4.isNotEmpty() else apart == null
    }

    private companion object {
        const val APART_MASK_BITS = 24
    }
}
