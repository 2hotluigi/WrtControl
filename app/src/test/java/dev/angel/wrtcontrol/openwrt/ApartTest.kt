package dev.angel.wrtcontrol.openwrt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Apartar aparatos: qué red se elige, qué se crea en el router y cómo se ven en la lista. */
class ApartTest {

    private fun net(name: String, address: String, device: String = "br-lan") =
        NetInterface(name, up = true, device = device, ipv4 = listOf(IpAddress(address, 24)))

    private val lan = net("lan", "192.168.8.1")

    @Test
    fun `la red apartada es la siguiente a la de casa`() {
        assertEquals("192.168.9.1", freeApartAddress(listOf(lan), "192.168.8.1"))
        assertEquals("10.0.1.1", freeApartAddress(listOf(net("lan", "10.0.0.1")), "10.0.0.1"))
    }

    @Test
    fun `si la siguiente ya es de otra red del router, la que sigue`() {
        val interfaces = listOf(lan, net("iot", "192.168.9.1", "br-iot"), net("wan", "192.168.10.5", "eth1"))
        assertEquals("192.168.11.1", freeApartAddress(interfaces, "192.168.8.1"))
    }

    @Test
    fun `sin sitio al lado de la de casa, otra red privada libre`() {
        assertEquals("192.168.89.1", freeApartAddress(listOf(net("lan", "192.168.255.1")), "192.168.255.1"))
        assertEquals("192.168.89.1", freeApartAddress(emptyList(), null))
    }

    @Test
    fun `la que ya tiene la red apartada no cuenta como ocupada`() {
        assertEquals("192.168.9.1", freeApartAddress(listOf(lan, net(APART_INTERFACE, "192.168.9.1")), "192.168.8.1"))
    }

    @Test
    fun `cada apartado recibe una direccion libre de esa red`() {
        assertEquals("192.168.9.10", freeApartIp("192.168.9.1", emptySet()))
        assertEquals("192.168.9.12", freeApartIp("192.168.9.1", setOf("192.168.9.10", "192.168.9.11", "192.168.8.12")))
        assertNull(freeApartIp("192.168.9.1", (10..249).map { "192.168.9.$it" }.toSet()))
    }

    @Test
    fun `lo que crea - una direccion mas sobre el puente de casa y un reparto solo de reservas`() {
        val iface = apartInterface("192.168.9.1", "br-lan")
        assertEquals(APART_INTERFACE, iface.name)
        assertEquals(listOf("static", "br-lan", "192.168.9.1"), listOf(iface.text("proto"), iface.text("device"), iface.text("ipaddr")))
        val pool = apartPool()
        assertEquals(APART_INTERFACE, pool.text("interface"))
        assertEquals("nadie entra sin que lo elijan", "0", pool.text("dynamicdhcp"))
        assertEquals("en OpenWrt nuevo, sin esto el reparto está apagado", "server", pool.text("dhcpv4"))
        // El control parental borra las secciones `wrtc_` que no reconoce: estas no lo son.
        assertFalse(iface.name.startsWith("wrtc_") || pool.name.startsWith("wrtc_"))
    }

    @Test
    fun `un aparato esta apartado si su direccion reservada es de la red apartada`() {
        val interfaces = listOf(lan, net(APART_INTERFACE, "192.168.9.1"))
        assertTrue(isApart("192.168.9.10", interfaces))
        assertFalse(isApart("192.168.8.10", interfaces))
        assertFalse(isApart(null, interfaces))
        assertFalse("sin red apartada, nadie lo está", isApart("192.168.9.10", listOf(lan)))
    }

    @Test
    fun `los apartados siguen en la lista de aparatos, marcados`() {
        val interfaces = listOf(lan, net(APART_INTERFACE, "192.168.9.1"))
        // La red apartada no está en ninguna zona del cortafuegos: aun así es de casa.
        val layout = HomeLayout(listOf("lan"), setOf("lan"))
        val tv = "02:00:00:00:00:A1"
        val phone = "02:00:00:00:00:B2"
        val hints = mapOf(tv to HostHint(ipaddrs = listOf("192.168.9.10")), phone to HostHint(ipaddrs = listOf("192.168.8.20")))
        val records = listOf(DeviceRecord("host_0200000000a1", tv, "Tele", "192.168.9.10"))

        val devices = buildDeviceList(hints, DhcpLeases(), interfaces, records, layout = layout).associateBy { it.mac }

        assertEquals(listOf("192.168.9.10"), devices.getValue(tv).ipv4)
        assertTrue(devices.getValue(tv).apart)
        assertFalse(devices.getValue(phone).apart)
    }
}
