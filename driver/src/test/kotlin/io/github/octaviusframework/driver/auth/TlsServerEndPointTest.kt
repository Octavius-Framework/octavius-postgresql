package io.github.octaviusframework.driver.auth

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.*

/**
 * Checks the `tls-server-end-point` hash against OpenSSL rather than against itself.
 *
 * Every expected value below came out of:
 *
 * ```
 * openssl x509 -in cert-sha256.pem -outform DER | openssl dgst -sha256 -binary | openssl base64
 * ```
 *
 * which is the whole point of the exercise: OpenSSL is the implementation sitting on the other
 * side of a real exchange, and a hash the two sides disagree on is an authentication failure with
 * nothing in the message to explain it.
 */
class TlsServerEndPointTest {

    private fun hashOf(fixture: String): String? {
        val certificate = javaClass.getResourceAsStream("/channelbinding/$fixture").use {
            CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate
        }
        return TlsServerEndPoint.hash(certificate)?.let { Base64.getEncoder().encodeToString(it) }
    }

    @Test
    fun `hashes a certificate with the digest of its signature, and with SHA-256 where that is SHA-1`() {
        val expected = mapOf(
            "cert-sha256.pem" to "VWQeR6oRgqHibz2BzADLIdeGhNiVU0W1MgFbfHcA7kI=",
            "cert-sha384.pem" to "7cvrOQqIpK1ScAnsT+3P3MYkbYCUtGjBmBs06sV7PPCcX4wzfTnOSWtFRRFfs3/u",
            // RFC 5929 refuses to bind to a broken digest.
            "cert-sha1.pem" to "X15PMexD/8hx+ptNQ0sEptqE7H3+cibkLUL4uDnI8b8=",
            // The name is RSASSA-PSS whatever the digest; which one is in the parameters.
            "cert-rsapss-sha384.pem" to "+bFn/O05XsOY2qZaUl6oU4FAQfpCiVpqvb3/2t6O+E9XacTVGhtHztlnBMT4Zamq",
            // Parameters left empty, which RFC 4055 reads as SHA-1.
            "cert-rsapss-sha1.pem" to "XM2GiVjJ3Pc32fTyeR4bgil6m4S0HwlIIRBblKe4ke0=",
            // JSSE refuses such a certificate in the handshake, while the server binds to it when a client does.
            "cert-sha3-384.pem" to "B9OvAdDfHLzVwetqPnr00CV9uMRB/h8aJ0+VG1hJDCk6fVvVFGAIgMG/BHLWBUaz"
        )
        assertEquals(expected, expected.keys.associateWith { hashOf(it) })
    }

    @Test
    fun `has no hash for a signature made without a digest`() {
        // Ed25519 and Ed448 sign the message itself rather than a digest of it, and RFC 5929
        // leaves the binding undefined there. The server has no digest to hash with either.
        assertNull(hashOf("cert-ed25519.pem"))
        assertNull(hashOf("cert-ed448.pem"))
    }
}
