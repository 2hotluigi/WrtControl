package dev.angel.wrtcontrol.openwrt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpstreamDnsTest {
    private val wan = NetInterface(name = "wan", up = true, dns = listOf("203.0.113.53", "2001:db8::53"), routes = listOf(Route("0.0.0.0", 0)))
    private val lan = NetInterface(name = "lan", up = true, dns = listOf("192.168.1.1"))

    private fun dnsmasq(vararg options: Pair<String, Any?>) = listOf(uciSection("cfg01411c", "dnsmasq", *options))

    @Test
    fun `de serie se pregunta al DNS del proveedor, por la interfaz que sale a internet`() {
        assertEquals(listOf(UpstreamDns("203.0.113.53")), upstreamDns(dnsmasq(), listOf(lan, wan)))
    }

    @Test
    fun `con un DNS elegido no se le pregunta nada al del proveedor`() {
        val dhcp = dnsmasq("noresolv" to "1", "server" to listOf("/lan/192.168.1.1", "198.51.100.1", "127.0.0.1#5153"))
        assertEquals(listOf(UpstreamDns("198.51.100.1"), UpstreamDns("127.0.0.1", 5153)), upstreamDns(dhcp, listOf(wan)))
    }

    @Test
    fun `los dnsmasq de la app no cuentan y sin salida por IPv4 valen los de IPv6`() {
        val dhcp = listOf(uciSection("wrtc_kids", "dnsmasq", "server" to listOf("198.51.100.9"))) + dnsmasq()
        val wan6 = NetInterface(name = "wan6", up = true, dns = listOf("2001:db8::53"), routes = listOf(Route("::", 0)))
        assertEquals(listOf(UpstreamDns("2001:db8::53")), upstreamDns(dhcp, listOf(wan6)))
    }

    @Test
    fun `solo cuentan como internet las direcciones de internet`() {
        listOf("8.8.4.4", "100.128.0.1", "172.32.0.1", "2606:4700::1").forEach { assertTrue(it, isInternetAddress(it)) }
        listOf(
            "10.1.2.3", "100.64.0.1", "127.0.0.1", "169.254.1.1", "172.16.0.1", "192.168.1.1", "192.0.2.1", "198.18.0.1",
            "224.0.0.1", "0.0.0.0", "2001:db8::1", "fe80::1", "fd00::1", "::1", "no",
        ).forEach { assertFalse(it, isInternetAddress(it)) }
    }
}
