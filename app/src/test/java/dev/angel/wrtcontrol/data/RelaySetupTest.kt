package dev.angel.wrtcontrol.data

import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.UserFacingException
import dev.angel.wrtcontrol.addons.RelayEndpoint
import dev.angel.wrtcontrol.addons.RelayRouterKey
import dev.angel.wrtcontrol.addons.RelayRouterSide
import dev.angel.wrtcontrol.txt
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import kotlin.concurrent.thread

class RelaySetupTest {

    /** Una "web del router" por HTTPS con el certificado de prueba (resources/relay-router-test.p12). */
    private lateinit var web: SSLServerSocket
    private lateinit var webCert: X509Certificate

    @Before
    fun startWeb() {
        // Desde el classpath o, si las pruebas no lo llevan, desde el fichero (se ejecutan en app/).
        val p12 = javaClass.getResourceAsStream("/relay-router-test.p12")
            ?: java.io.File("src/test/resources/relay-router-test.p12").inputStream()
        val ks = KeyStore.getInstance("PKCS12").apply { p12.use { load(it, PASSWORD) } }
        webCert = checkNotNull(ks.getCertificate("router") as? X509Certificate) { "falta el certificado de prueba" }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, PASSWORD) }
        val ctx = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
        web = ctx.serverSocketFactory.createServerSocket(0, 0, InetAddress.getLoopbackAddress()) as SSLServerSocket
        thread(isDaemon = true) {
            while (!web.isClosed) {
                val s = runCatching { web.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { runCatching { s.use { it.inputStream.read() } } }
            }
        }
    }

    @After
    fun stopWeb() = web.close()

    private val link = RelayLink("relay.example.org", 443, "ZS89-NS4T-TKTB", "SHA256:" + "a".repeat(43))

    private class FakeClient(private val failWith: String? = null) : RelayClient {
        val enrolled = mutableListOf<RelayLink>()
        private var n = 0

        override fun newKey(): ByteArray = ByteArray(64) { (it + 64 * n).toByte() }.also { n++ }

        override fun enroll(link: RelayLink, routerKey: ByteArray?, phoneKey: ByteArray, name: String): RelayEnrolled {
            failWith?.let { throw IllegalStateException(it) }
            enrolled += link
            return RelayEnrolled("abcde12345", "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIP1DkTWzz3oEXrbtv7fT4RdAxKTowYhJ0sklsu39ngU6")
        }
    }

    /** El "relay": su puerto local lleva a [port] (la web de prueba, u otra). */
    private class FakeEngine(private val port: () -> Int) : RelayEngine {
        override fun start(config: RelayConfig) = object : RelayHandle {
            override val localPort get() = port()
            override fun check() = Unit
            override fun stop() = Unit
        }
    }

    private class FakeRouter(private val https: Int?) : RelayRouterSide {
        var enabled: Pair<RelayEndpoint, RelayRouterKey>? = null
        var disabled = 0

        override suspend fun httpsPort() = https

        override suspend fun enable(endpoint: RelayEndpoint, key: RelayRouterKey) {
            enabled = endpoint to key
        }

        override suspend fun disable() {
            disabled++
        }
    }

    @Test
    fun `da de alta, deja el router saliendo y fija el certificado de casa`() = runTest {
        val client = FakeClient()
        val router = FakeRouter(443)
        val setup = RelaySetup(client, FakeEngine { web.localPort }, router, fetchCert = { _, _ -> certSha256(webCert) }, io = StandardTestDispatcher(testScheduler))
        val config = setup.run(link, "Router|aa", "192.168.1.1", "Casa")

        assertEquals("abcde12345", config.relayRouterId)
        assertEquals(certSha256(webCert), config.certSha256)
        assertEquals("relay.example.org:443", config.address)
        assertEquals(443, config.httpsPort)
        assertEquals(64, Base64.getDecoder().decode(config.phoneKey).size)
        val (endpoint, key) = router.enabled!!
        assertEquals(RelayEndpoint("relay.example.org", 443, config.hostKey), endpoint)
        // La llave del router es la primera que se creó: semilla y pública, en formato de Dropbear.
        assertArrayEquals(ByteArray(64) { it.toByte() }.let { k -> RelayRouterKey(k.copyOf(32), k.copyOfRange(32, 64)).dropbear() }, key.dropbear())
        assertEquals(0, router.disabled)
    }

    @Test
    fun `sin HTTPS en el router no se da de alta nada`() = runTest {
        val client = FakeClient()
        for (setup in listOf(
            RelaySetup(client, FakeEngine { 0 }, FakeRouter(null), io = StandardTestDispatcher(testScheduler)),
            RelaySetup(client, FakeEngine { 0 }, FakeRouter(443), fetchCert = { _, _ -> null }, io = StandardTestDispatcher(testScheduler)),
        )) {
            try {
                setup.run(link, "Router|aa", "192.168.1.1", "Casa")
                fail("tenía que fallar")
            } catch (e: UserFacingException) {
                assertEquals(txt(R.string.relay_error_no_https), e.text)
            }
        }
        assertTrue("ni se llamó al relay", client.enrolled.isEmpty())
    }

    @Test
    fun `si el relay no es el del enlace, lo dice y no toca el router`() = runTest {
        val router = FakeRouter(443)
        try {
            RelaySetup(FakeClient("relay_host_key"), FakeEngine { 0 }, router, fetchCert = { _, _ -> "00" }, io = StandardTestDispatcher(testScheduler))
                .run(link, "Router|aa", "192.168.1.1", "Casa")
            fail("tenía que fallar")
        } catch (e: UserFacingException) {
            assertEquals(txt(R.string.relay_error_host_key), e.text)
        }
        assertNull(router.enabled)
    }

    @Test
    fun `si por el relay contesta otra web, lo deshace en el router`() = runTest {
        val router = FakeRouter(443)
        try {
            // La huella "de casa" no es la del certificado que se ve por el relay.
            RelaySetup(FakeClient(), FakeEngine { web.localPort }, router, fetchCert = { _, _ -> "00".repeat(32) }, io = StandardTestDispatcher(testScheduler))
                .run(link, "Router|aa", "192.168.1.1", "Casa")
            fail("tenía que fallar")
        } catch (e: UserFacingException) {
            assertEquals(txt(R.string.relay_error_cert), e.text)
        }
        assertEquals("se quitó del router", 1, router.disabled)
    }

    @Test
    fun `la confianza fijada solo acepta el certificado del router`() {
        val pinned = PinnedTrust { certSha256(webCert) }
        pinned.checkServerTrusted(arrayOf(webCert), "ECDHE_ECDSA")
        try {
            PinnedTrust { "00".repeat(32) }.checkServerTrusted(arrayOf(webCert), "ECDHE_ECDSA")
            fail("con otra huella tenía que rechazarlo")
        } catch (_: java.security.cert.CertificateException) {
        }
        assertEquals("la huella se lee de la web sin fiarse de ella", certSha256(webCert), fetchCertSha256("127.0.0.1", web.localPort, 5_000))
        assertNull("sin HTTPS no hay huella", fetchCertSha256("127.0.0.1", 1, 1_000))
        assertFalse(certSha256(webCert).isEmpty())
    }

    private companion object {
        val PASSWORD = "prueba".toCharArray()
    }
}
