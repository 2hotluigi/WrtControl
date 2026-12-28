package dev.angel.wrtcontrol.openwrt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Lo que gasta cada red (ver NetworkUsage.kt), con las filas como las da nlbwmon en 25.12. */
class NetworkUsageTest {

    private val lan = NetInterface(
        "lan", up = true, ipv4 = listOf(IpAddress("192.168.1.1", 24)),
        ipv6Prefixes = listOf(PrefixAssignment("fd11:1d16:956f::", 60, IpAddress("fd11:1d16:956f::1", 60))),
    )
    private val wan = NetInterface("wan", up = true, ipv4 = listOf(IpAddress("10.0.2.15", 24)), routes = listOf(Route("0.0.0.0", 0)))
    private val iot = NetInterface("iot", up = true, ipv4 = listOf(IpAddress("192.168.50.1", 24)))
    private val vpn = NetInterface("wrtcvpn", up = true, ipv4 = listOf(IpAddress("10.88.0.1", 24)))
    private val loopback = NetInterface("loopback", up = true, ipv4 = listOf(IpAddress("127.0.0.1", 8)))
    private val layout = HomeLayout(listOf("lan"), setOf("lan", "iot", GUEST_INTERFACE))

    /** Los invitados están apagados: su dirección solo está en la configuración. */
    private val guestConfig = uciSection(GUEST_INTERFACE, "interface", "ipaddr" to "192.168.77.1", "netmask" to "255.255.255.0")
    private val networks = insideNetworks(listOf(loopback, lan, wan, iot, vpn), listOf(guestConfig), layout)

    private fun row(mac: String?, ip: String?, received: Long, sent: Long = 0) = NlbwRow(mac, ip, received, sent)

    @Test
    fun `las redes de dentro, tambien la que esta apagada, y no la salida a internet`() {
        assertEquals(
            mapOf("lan" to NetworkKind.Home, "iot" to NetworkKind.Other, GUEST_INTERFACE to NetworkKind.Guest, "wrtcvpn" to NetworkKind.Remote),
            networks.associate { it.name to it.kind },
        )
        assertEquals(listOf(IpAddress("192.168.77.1", 24)), networks.first { it.kind == NetworkKind.Guest }.ranges)
        val unread = insideNetworks(listOf(loopback, lan, wan, iot), emptyList(), HomeLayout.DEFAULT)
        assertEquals("sin poder leer el cortafuegos", listOf("lan", "iot"), unread.map { it.name })
    }

    @Test
    fun `lee la direccion de la configuracion en las dos formas y la de WireGuard`() {
        val config = listOf(
            uciSection("iot", "interface", "ipaddr" to listOf("192.168.50.1/24")),
            uciSection("wrtcvpn", "interface", "addresses" to listOf("10.88.0.1/24", "fd00::1/64")),
            uciSection("lan", "interface", "proto" to "dhcp"),
        )
        val found = insideNetworks(emptyList(), config, layout).associate { it.name to it.ranges }
        assertEquals(mapOf("iot" to listOf(IpAddress("192.168.50.1", 24)), "wrtcvpn" to listOf(IpAddress("10.88.0.1", 24))), found)
    }

    @Test
    fun `reparte por la direccion, de mas a menos, y el tunel suma sin aparatos`() {
        val usage = usageByNetwork(
            listOf(
                row("AA:01", "192.168.1.10", 100, 10),
                row("AA:02", "192.168.1.11", 500, 50),
                row("AA:03", "192.168.77.120", 2_000, 5),
                row(null, "10.88.0.2", 30, 3),
                row(null, "10.0.2.2", 9_999), // el módem: no es de casa
                row("AA:04", "192.168.50.4", 0),
            ),
            networks,
        )
        assertEquals(listOf(NetworkKind.Guest, NetworkKind.Home, NetworkKind.Remote), usage.map { it.kind })
        assertEquals(listOf(2_005L, 660L, 33L), usage.map { it.totalBytes })
        assertEquals(listOf(DeviceUsage("AA:02", 500, 50), DeviceUsage("AA:01", 100, 10)), usage[1].devices)
        assertEquals(emptyList<DeviceUsage>(), usage[2].devices)
        assertTrue(splitsByNetwork(usage))
    }

    @Test
    fun `el IPv6 va por su prefijo o a la red del aparato, y lo dudoso al final`() {
        val usage = usageByNetwork(
            listOf(
                row("AA:01", "fd11:1d16:956f:3::9", 1),
                row("AA:03", "192.168.77.120", 10),
                row("AA:03", "2001:db8::3", 40), // relay: el prefijo no dice la red, pero el aparato solo está en una
                row("AA:05", "192.168.1.5", 100),
                row("AA:05", "192.168.77.5", 200),
                row("AA:05", "2001:db8::5", 5_000), // estuvo en dos: no se sabe
                row("AA:06", "2001:db8::6", 7),
            ),
            networks,
        )
        assertEquals(
            listOf(NetworkKind.Guest to 250L, NetworkKind.Home to 101L, NetworkKind.Unknown to 5_007L),
            usage.map { it.kind to it.totalBytes },
        )
        assertEquals("no se pierde nada", 5_358L, usage.sumOf { it.totalBytes })
    }

    @Test
    fun `con una sola red no se reparte`() {
        val one = usageByNetwork(listOf(row("AA:01", "192.168.1.10", 100), row("AA:06", "2001:db8::6", 7)), networks)
        assertEquals(2, one.size)
        assertFalse(splitsByNetwork(one))
        assertFalse(splitsByNetwork(emptyList()))
    }

    @Test
    fun `una IPv6 esta en su red segun el prefijo`() {
        assertTrue(ipv6InSubnet("fd11:1d16:956f:f::1", IpAddress("fd11:1d16:956f::", 60)))
        assertFalse(ipv6InSubnet("fd11:1d16:956f:10::1", IpAddress("fd11:1d16:956f::", 60)))
        assertTrue(ipv6InSubnet("2001:db8::1", IpAddress("::", 0)))
        assertFalse(ipv6InSubnet("2001:db8::1", IpAddress("2001:db8::", 129)))
        assertFalse(ipv6InSubnet("192.168.1.1", IpAddress("2001:db8::", 64)))
    }
}
