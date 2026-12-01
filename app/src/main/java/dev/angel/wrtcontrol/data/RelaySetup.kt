package dev.angel.wrtcontrol.data

import dev.angel.wrtcontrol.R
import dev.angel.wrtcontrol.Txt
import dev.angel.wrtcontrol.UserFacingException
import dev.angel.wrtcontrol.addons.RelayEndpoint
import dev.angel.wrtcontrol.addons.RelayRouterKey
import dev.angel.wrtcontrol.addons.RelayRouterSide
import dev.angel.wrtcontrol.txt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.util.Base64
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket

/** Lo que necesita el alta del cliente del relay (GoRelayEngine; las pruebas usan uno falso). */
interface RelayClient {
    /** Llave ed25519 nueva: 64 bytes, semilla y pública. */
    fun newKey(): ByteArray

    /** Alta en el relay con el código del enlace (sin [routerKey]: otro teléfono para el mismo router). */
    fun enroll(link: RelayLink, routerKey: ByteArray?, phoneKey: ByteArray, name: String): RelayEnrolled
}

/** Lo que contesta el relay al alta: el ID del router allí y su llave (para fijarla). */
data class RelayEnrolled(val relayRouterId: String, val hostKey: String)

private const val ED25519_SEED = 32
private const val CERT_TIMEOUT_MS = 5_000

/**
 * Da de alta el acceso por el relay del router conectado, desde casa:
 *
 * 1. La web HTTPS del router: su puerto (uhttpd) y la huella de su certificado, pidiéndola directo
 *    a la dirección de casa. Sin HTTPS no se sigue: que la configuración lo diga no basta.
 * 2. Llaves del router y del teléfono (las crea el teléfono) y alta en el relay con el código, que
 *    antes comprueba la huella del enlace.
 * 3. El router sale hacia el relay (RelayApi.enable, que espera a que se abra el túnel).
 * 4. El teléfono llega por el relay a la web del router y tiene el certificado fijado.
 *
 * Devuelve lo que hay que guardar. Si algo falla después de tocar el router, lo deshace.
 */
class RelaySetup(
    private val client: RelayClient,
    private val engine: RelayEngine,
    private val api: RelayRouterSide,
    private val fetchCert: (host: String, port: Int) -> String? = { h, p -> fetchCertSha256(h, p, CERT_TIMEOUT_MS) },
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    /** [routerId]: el del router conectado (modelo y MAC); [home]: su dirección de casa. */
    suspend fun run(link: RelayLink, routerId: String, home: String, name: String): RelayConfig = withContext(io) {
        val port = api.httpsPort() ?: throw UserFacingException(txt(R.string.relay_error_no_https))
        val cert = fetchCert(home.trim('[', ']'), port) ?: throw UserFacingException(txt(R.string.relay_error_no_https))
        val routerKey = client.newKey()
        val phoneKey = client.newKey()
        // Al dar de alta, otra huella quiere decir que el relay no es el del enlace.
        val enrolled = relayCall(hostKey = txt(R.string.relay_error_host_key)) { client.enroll(link, routerKey, phoneKey, name) }
        val config = RelayConfig(
            routerId = routerId,
            host = link.host,
            port = link.port,
            hostKey = enrolled.hostKey,
            relayRouterId = enrolled.relayRouterId,
            phoneKey = Base64.getEncoder().encodeToString(phoneKey),
            httpsPort = port,
            certSha256 = cert,
        )
        val endpoint = RelayEndpoint(link.host, link.port, enrolled.hostKey)
        api.enable(endpoint, RelayRouterKey(routerKey.copyOf(ED25519_SEED), routerKey.copyOfRange(ED25519_SEED, routerKey.size)))
        var done = false
        try {
            verifyThroughRelay(config)
            done = true
        } finally {
            if (!done) withContext(NonCancellable) { runCatching { api.disable() } }
        }
        config
    }

    /** Por el relay se llega a la web del router y su certificado es el de casa. */
    private fun verifyThroughRelay(config: RelayConfig) {
        val handle = relayCall { engine.start(config) }
        try {
            relayCall { handle.check() }
            val trust = PinnedTrust { config.certSha256 }
            try {
                (trust.socketFactory.createSocket() as SSLSocket).use { socket ->
                    socket.connect(InetSocketAddress(RouterTransport.LOOPBACK_V4, handle.localPort), CERT_TIMEOUT_MS)
                    socket.soTimeout = CERT_TIMEOUT_MS
                    socket.startHandshake()
                }
            } catch (_: SSLException) {
                throw UserFacingException(txt(R.string.relay_error_cert))
            }
        } finally {
            runCatching { handle.stop() }
        }
    }

    /** Las llamadas al cliente del relay: sus fallos, explicados (ver relayFailure). */
    private inline fun <T> relayCall(hostKey: Txt? = null, block: () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: UserFacingException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        val text = if (hostKey != null && e.message?.contains("relay_host_key") == true) hostKey else relayFailure(e.message)
        throw UserFacingException(text, e)
    }
}
