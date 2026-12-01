package dev.angel.wrtcontrol.data

import android.annotation.SuppressLint
import java.net.InetSocketAddress
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/*
 * HTTPS con la web del router por el acceso del relay. El certificado del router es suyo
 * (autofirmado, lo crea px5g), así que no lo firma nadie de fuera: se fija su huella SHA-256 al dar
 * de alta el acceso, en casa, y después solo se habla con un servidor que tenga exactamente ese
 * certificado, vaya directo o por el relay. Sin huella fijada, la confianza de siempre del sistema.
 *
 * Por eso los X509TrustManager propios (lint los marca): la configuración de seguridad de red de
 * Android solo fija certificados conocidos al compilar, y el del router se conoce al darlo de alta.
 * No aflojan nada: con huella, solo vale ese certificado exacto.
 */

/** Huella SHA-256 (hex) de un certificado. */
fun certSha256(cert: X509Certificate): String =
    MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02x".format(it) }

/** Comprueba el certificado contra la huella de [pin] (si la hay) o, si no, como siempre. */
@SuppressLint("CustomX509TrustManager") // ver arriba
class PinnedTrust(private val pin: () -> String?) : X509TrustManager {
    private val system: X509TrustManager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        .apply { init(null as KeyStore?) }
        .trustManagers.filterIsInstance<X509TrustManager>().first()

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val expected = pin() ?: return system.checkServerTrusted(chain, authType)
        if (chain.isEmpty() || certSha256(chain[0]) != expected) {
            throw CertificateException("El certificado no es el del router")
        }
    }

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
        system.checkClientTrusted(chain, authType)

    override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers

    /** Para OkHttp: el SSLSocketFactory con esta confianza. */
    val socketFactory: SSLSocketFactory by lazy {
        SSLContext.getInstance("TLS").apply { init(null, arrayOf(this@PinnedTrust), null) }.socketFactory
    }

    /**
     * Con huella fijada, el nombre da igual (el certificado del router no lleva el de la dirección
     * por la que se le habla): vale si es el certificado fijado. Sin ella, como siempre.
     */
    val hostnameVerifier = HostnameVerifier { host, session ->
        val expected = pin()
        if (expected == null) {
            HttpsURLConnection.getDefaultHostnameVerifier().verify(host, session)
        } else {
            (session.peerCertificates.firstOrNull() as? X509Certificate)?.let(::certSha256) == expected
        }
    }
}

/** El certificado se apuntó y el saludo se cortó a propósito (ver [fetchCertSha256]). */
private class Captured : CertificateException("certificado apuntado")

/**
 * La huella del certificado que da la web HTTPS de [host]:[port], o null si no contesta por HTTPS.
 * No se fía de él ni manda nada: apunta el certificado durante el saludo y lo corta. Se usa en
 * casa, al dar de alta el acceso, contra la dirección por la que la app ya habla con el router.
 */
fun fetchCertSha256(host: String, port: Int, timeoutMs: Int): String? {
    var seen: X509Certificate? = null

    @SuppressLint("CustomX509TrustManager") // rechaza siempre: solo apunta el certificado
    val recorder = object : X509TrustManager {
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            seen = chain.firstOrNull()
            throw Captured()
        }

        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = throw CertificateException()

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
    val factory = SSLContext.getInstance("TLS").apply { init(null, arrayOf(recorder), null) }.socketFactory
    try {
        (factory.createSocket() as SSLSocket).use { socket ->
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            socket.soTimeout = timeoutMs
            socket.startHandshake()
        }
    } catch (_: SSLException) {
        // Lo esperado: el saludo se cortó al apuntar el certificado.
    } catch (_: java.io.IOException) {
        return null
    }
    return seen?.let(::certSha256)
}
