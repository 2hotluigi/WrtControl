package dev.angel.wrtcontrol.data

import dev.angel.wrtcontrol.go.wrtcvpn.Wrtcvpn

/** El túnel de verdad: la librería de tunnel/ (wireguard-go + netstack) compilada con gomobile. */
class GoTunnelEngine : TunnelEngine {
    override fun start(config: TunnelConfig, endpoint: String, target: String): TunnelHandle {
        val t = Wrtcvpn.start(
            config.privateKey, config.routerPublicKey, config.presharedKey,
            endpoint, config.phoneAddress, target, 0,
        )
        return object : TunnelHandle {
            override val localPort = t.localPort().toInt()

            override fun lastHandshake(): Long = t.lastHandshake()

            override fun stop() = t.stop()
        }
    }
}

/** El motor del túnel, o null si la librería nativa no se puede cargar (p. ej. otra arquitectura). */
fun tunnelEngine(): TunnelEngine? = try {
    Class.forName("dev.angel.wrtcontrol.go.wrtcvpn.Wrtcvpn")
    GoTunnelEngine()
} catch (_: Throwable) {
    null
}

/** Cuánto se espera al relay al entrar en él (saludo SSH y llaves). */
private const val RELAY_TIMEOUT_MS = 10_000L

/** El cliente del relay de verdad: tunnel/relay.go compilado con gomobile. */
class GoRelayEngine : RelayEngine, RelayClient {
    override fun start(config: RelayConfig): RelayHandle {
        val t = Wrtcvpn.startRelay(
            config.address, config.hostKey, java.util.Base64.getDecoder().decode(config.phoneKey),
            config.relayRouterId, RELAY_TIMEOUT_MS,
        )
        return object : RelayHandle {
            override val localPort = t.localPort().toInt()

            override fun check() = t.check()

            override fun stop() = t.stop()
        }
    }

    override fun newKey(): ByteArray = Wrtcvpn.newRelayKey()

    override fun enroll(link: RelayLink, routerKey: ByteArray?, phoneKey: ByteArray, name: String): RelayEnrolled {
        val e = Wrtcvpn.relayEnroll(link.address, link.fingerprint, link.code, routerKey ?: ByteArray(0), phoneKey, name, RELAY_TIMEOUT_MS)
        return RelayEnrolled(e.routerID, e.hostKey)
    }
}

/** El cliente del relay, o null si la librería nativa no se puede cargar. */
fun relayClient(): GoRelayEngine? = if (tunnelEngine() != null) GoRelayEngine() else null
