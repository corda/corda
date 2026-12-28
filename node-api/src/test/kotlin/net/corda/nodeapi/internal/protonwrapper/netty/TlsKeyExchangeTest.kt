package net.corda.nodeapi.internal.protonwrapper.netty

import org.assertj.core.api.Assertions.assertThat
import org.junit.Test
import java.nio.channels.ClosedChannelException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException

class TlsKeyExchangeTest {
    private companion object {
        /** How the OpenSSL engine begins the text of an error. The number which follows "error:" differs from error to error. */
        const val OPENSSL = "error:10000000:SSL routines:OPENSSL_internal:"
    }

    private fun handshakeFailure(message: String?, cause: Throwable? = null): Throwable {
        return SSLHandshakeException(message).apply { if (cause != null) initCause(cause) }
    }

    @Test(timeout = 300_000)
    fun `alert of a peer which rejects the certificate is a certificate failure`() {
        // As the JDK engine reports the alerts.
        assertThat(isCertificateFailure(handshakeFailure("Received fatal alert: bad_certificate"))).isTrue()
        assertThat(isCertificateFailure(handshakeFailure("Received fatal alert: certificate_unknown"))).isTrue()
        assertThat(isCertificateFailure(handshakeFailure("Received fatal alert: certificate_revoked"))).isTrue()
        assertThat(isCertificateFailure(handshakeFailure("Received fatal alert: unknown_ca"))).isTrue()
        // As the OpenSSL engine reports them.
        assertThat(isCertificateFailure(handshakeFailure("${OPENSSL}SSLV3_ALERT_BAD_CERTIFICATE"))).isTrue()
        assertThat(isCertificateFailure(handshakeFailure("${OPENSSL}TLSV1_ALERT_UNKNOWN_CA"))).isTrue()
    }

    @Test(timeout = 300_000)
    fun `certificate of the peer which this end rejects is a certificate failure`() {
        assertThat(isCertificateFailure(handshakeFailure("${OPENSSL}CERTIFICATE_VERIFY_FAILED"))).isTrue()
        val rejected = CertificateException("PKIX path validation failed", CertPathValidatorException("revoked"))
        assertThat(isCertificateFailure(handshakeFailure("General OpenSslEngine problem", rejected))).isTrue()
        assertThat(isCertificateFailure(handshakeFailure(null, rejected))).isTrue()
    }

    @Test(timeout = 300_000)
    fun `refusal for the lack of a shared group is not a certificate failure`() {
        // What a client which requires the hybrid group gets from a server without it.
        assertThat(isCertificateFailure(handshakeFailure("${OPENSSL}SSLV3_ALERT_HANDSHAKE_FAILURE"))).isFalse()
        assertThat(isCertificateFailure(handshakeFailure("${OPENSSL}SSLV3_ALERT_UNEXPECTED_MESSAGE"))).isFalse()
        assertThat(isCertificateFailure(handshakeFailure("Received fatal alert: handshake_failure"))).isFalse()
    }

    @Test(timeout = 300_000)
    fun `failure without a text or a cause is not a certificate failure`() {
        assertThat(isCertificateFailure(handshakeFailure(null))).isFalse()
        assertThat(isCertificateFailure(ClosedChannelException())).isFalse()
    }
}
