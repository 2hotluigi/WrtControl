package dev.angel.wrtcontrol.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Lo que el teléfono guarda para entrar al router por el servidor intermedio (relay/). Va cifrado
 * con el Keystore, como la contraseña: lleva la llave del teléfono, que no sale de él.
 *
 * [routerId] es el router para el que se creó (modelo y MAC de la LAN), como en [TunnelConfig]: si
 * en la misma dirección aparece otro, no se usa.
 */
@Serializable
data class RelayConfig(
    val routerId: String,
    /** Nombre y puerto del relay, y su llave (la línea `ssh-ed25519 …`), fijada. */
    val host: String,
    val port: Int,
    val hostKey: String,
    /** El ID del router en el relay (no es el de arriba: lo da el relay al darlo de alta). */
    val relayRouterId: String,
    /** La llave del teléfono: los 64 bytes de ed25519 (semilla y pública), en base64. */
    val phoneKey: String,
    /** Puerto de la web HTTPS del router (uhttpd), en casa y por el relay. */
    val httpsPort: Int,
    /** Huella SHA-256 (hex) del certificado de la web del router: solo se habla con ese. */
    val certSha256: String,
) {
    /** "nombre:puerto" del relay. */
    val address: String get() = "$host:$port"
}

private val RelayJson = Json { ignoreUnknownKeys = true }

internal fun RelayConfig.toJson(): String = RelayJson.encodeToString(RelayConfig.serializer(), this)

internal fun parseRelayConfig(json: String?): RelayConfig? =
    json?.let { runCatching { RelayJson.decodeFromString(RelayConfig.serializer(), it) }.getOrNull() }
