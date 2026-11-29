package com.enterprise.syncpro.network

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.enterprise.syncpro.data.PairingToken
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Calendar
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory

/** The QR supplies the hub's trust anchor and a secret shared only by paired senders. */
internal object PairedTransport {
    private const val ALIAS = "aurasync.hub.tls.ec.v2"
    private val secretFormat = Regex("[0-9a-fA-F]{64}")
    private val hubStore: KeyStore by lazy {
        KeyStore.getInstance("AndroidKeyStore").apply {
            load(null)
            if (!containsAlias(ALIAS)) {
                val expiry = Calendar.getInstance().apply { add(Calendar.YEAR, 20) }
                val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    // Android 10 Conscrypt passes the already-hashed TLS transcript to the signer.
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256,
                        KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                    .setCertificateNotAfter(expiry.time)
                    .build()
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                    initialize(spec)
                    generateKeyPair()
                }
            }
        }
    }

    fun certificateForQr(): String =
        Base64.encodeToString(hubStore.getCertificate(ALIAS).encoded, Base64.NO_WRAP)

    fun serverSocket(): SSLServerSocket {
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        keys.init(hubStore, null)
        val context = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
        return context.serverSocketFactory.createServerSocket() as SSLServerSocket
    }

    private fun hubCertificate(token: PairingToken): X509Certificate {
        require(secretFormat.matches(token.e2eeSharedSecretHex)) { "Invalid pairing secret" }
        require(token.hubCertificate.isNotBlank()) { "Scan the hub QR code again" }
        val data = Base64.decode(token.hubCertificate, Base64.DEFAULT)
        return (CertificateFactory.getInstance("X.509").generateCertificate(data.inputStream()) as X509Certificate)
            .also { it.checkValidity() }
    }

    fun validToken(token: PairingToken): Boolean =
        runCatching { hubCertificate(token); token.port in 1..65535 }.getOrDefault(false)

    private fun credential(secret: String): ByteArray {
        require(secretFormat.matches(secret))
        return MessageDigest.getInstance("SHA-256")
            .digest(("AuraSync/paired-client/v1:" + secret).toByteArray(Charsets.UTF_8))
    }

    fun acceptClient(socket: SSLSocket, secret: String): Boolean {
        socket.soTimeout = 6000
        socket.startHandshake()
        val expected = credential(secret)
        val received = ByteArray(expected.size)
        DataInputStream(socket.inputStream).readFully(received)
        if (!MessageDigest.isEqual(expected, received)) return false
        socket.outputStream.write(1)
        socket.outputStream.flush()
        return true
    }

    fun connect(token: PairingToken, host: String, port: Int, timeout: Int): SSLSocket {
        val pinned = hubCertificate(token)
        val anchors = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setCertificateEntry("pairedHub", pinned)
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(anchors) }
        val context = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
        val socket = context.socketFactory.createSocket() as SSLSocket
        try {
            socket.soTimeout = timeout
            socket.connect(InetSocketAddress(host, port), timeout)
            socket.startHandshake()
            if (socket.session.peerCertificates.first() != pinned) throw IOException("Unexpected hub certificate")
            socket.outputStream.write(credential(token.e2eeSharedSecretHex))
            socket.outputStream.flush()
            if (socket.inputStream.read() != 1) throw IOException("Hub rejected pairing")
            return socket
        } catch (e: Exception) {
            socket.close()
            throw e
        }
    }
}
