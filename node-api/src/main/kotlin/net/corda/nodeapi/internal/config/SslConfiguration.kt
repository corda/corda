package net.corda.nodeapi.internal.config

import net.corda.core.utilities.seconds
import net.corda.nodeapi.internal.ArtemisTcpTransport
import java.time.Duration

interface SslConfiguration {

    val keyStore: FileBasedCertificateStoreSupplier?
    val trustStore: FileBasedCertificateStoreSupplier?
    val useOpenSsl: Boolean
    val handshakeTimeout: Duration?

    /**
     * The TLS protocol versions which connections made or accepted with this configuration may use. The peers of a connection use the
     * highest version both of them allow, so a configuration limited to TLS 1.2 still talks to one which allows TLS 1.3 as well.
     */
    val tlsVersions: List<String> get() = ArtemisTcpTransport.TLS_VERSIONS

    /**
     * The key exchange groups which connections made or accepted with this configuration offer and accept, in order of preference.
     * Only the OpenSSL engine takes the list, see [ArtemisTcpTransport.TLS_KEY_EXCHANGE_GROUPS]: it has no effect unless
     * [useOpenSsl] is set.
     */
    val tlsKeyExchangeGroups: List<String> get() = ArtemisTcpTransport.TLS_KEY_EXCHANGE_GROUPS

    companion object {
        fun mutual(keyStore: FileBasedCertificateStoreSupplier,
                   trustStore: FileBasedCertificateStoreSupplier,
                   handshakeTimeout: Duration? = null,
                   tlsVersions: List<String> = ArtemisTcpTransport.TLS_VERSIONS): MutualSslConfiguration {
            return MutualSslOptions(keyStore, trustStore, handshakeTimeout, tlsVersions)
        }
    }
}

interface MutualSslConfiguration : SslConfiguration {
    override val keyStore: FileBasedCertificateStoreSupplier
    override val trustStore: FileBasedCertificateStoreSupplier
}

private class MutualSslOptions(override val keyStore: FileBasedCertificateStoreSupplier,
                               override val trustStore: FileBasedCertificateStoreSupplier,
                               override val handshakeTimeout: Duration?,
                               override val tlsVersions: List<String>) : MutualSslConfiguration {
    override val useOpenSsl: Boolean = false
}

@Suppress("MagicNumber")
val DEFAULT_SSL_HANDSHAKE_TIMEOUT: Duration = 60.seconds // Set at least 3 times higher than sun.security.provider.certpath.URICertStore.DEFAULT_CRL_CONNECT_TIMEOUT which is 15 sec
