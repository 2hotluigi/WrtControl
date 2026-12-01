package dev.angel.wrtcontrol.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RelayLinkTest {

    private val fp = "SHA256:q18FsyWIhxArjW1vlvZX/Ec7YxMyl7vqtuyx8gUd/78"
    private val good = "wrtc-relay://relay.example.org:443?c=ZS89-NS4T-TKTB&k=SHA256%3Aq18FsyWIhxArjW1vlvZX%2FEc7YxMyl7vqtuyx8gUd%2F78"

    @Test
    fun `lee el enlace que da wrtc-relay invite`() {
        assertEquals(RelayLink("relay.example.org", 443, "ZS89-NS4T-TKTB", fp), parseRelayLink(good))
        assertEquals("relay.example.org:443", parseRelayLink(good)?.address)
        // La huella sin codificar también vale (la cámara a veces la deja así).
        assertEquals(fp, parseRelayLink("wrtc-relay://203.0.113.7:2443?c=ZS89-NS4T-TKTB&k=$fp")?.fingerprint)
        assertEquals(443, parseRelayLink(good.replace("wrtc-relay", "WRTC-RELAY"))?.port)
    }

    @Test
    fun `rechaza lo que no se puede usar tal cual`() {
        val bad = listOf(
            null,
            "",
            "https://relay.example.org:443?c=ZS89-NS4T-TKTB&k=$fp", // otro esquema
            "wrtc-relay://relay.example.org?c=ZS89-NS4T-TKTB&k=$fp", // sin puerto
            "wrtc-relay://relay.example.org:0?c=ZS89-NS4T-TKTB&k=$fp",
            "wrtc-relay://relay.example.org:443?k=$fp", // sin código
            "wrtc-relay://relay.example.org:443?c=ZS89-NS4T-TKTB", // sin huella
            "wrtc-relay://relay.example.org:443?c=ZS89;reboot&k=$fp",
            "wrtc-relay://relay.example.org:443?c=ZS89-NS4T-TKTB&k=MD5:aa",
            "wrtc-relay://[2001:db8::1]:443?c=ZS89-NS4T-TKTB&k=$fp", // IPv6: el router no la escribe en el script
            "wrtc-relay://-oProxy:443?c=ZS89-NS4T-TKTB&k=$fp",
            "wrtc-relay://relay..example.org:443?c=ZS89-NS4T-TKTB&k=$fp", // etiqueta vacía
        )
        bad.forEach { assertNull(it, parseRelayLink(it)) }
    }
}
