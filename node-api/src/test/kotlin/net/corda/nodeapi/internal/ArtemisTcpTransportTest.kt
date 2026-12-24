package net.corda.nodeapi.internal

import net.corda.core.identity.CordaX500Name
import net.corda.core.messaging.ClientRpcSslOptions
import net.corda.core.utilities.NetworkHostAndPort
import net.corda.coretesting.internal.configureTestSSL
import net.corda.nodeapi.BrokerRpcSslOptions
import net.corda.nodeapi.internal.config.FileBasedCertificateStoreSupplier
import net.corda.nodeapi.internal.config.MutualSslConfiguration
import net.corda.nodeapi.internal.config.SslConfiguration
import org.apache.activemq.artemis.core.remoting.impl.netty.TransportConstants
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatIllegalArgumentException
import org.junit.Test
import java.nio.file.Paths
import java.time.Duration

class ArtemisTcpTransportTest {
    private val address = NetworkHostAndPort("localhost", 10003)

    private class PartialSslConfiguration(override val keyStore: FileBasedCertificateStoreSupplier?,
                                          override val trustStore: FileBasedCertificateStoreSupplier?) : SslConfiguration {
        override val useOpenSsl = false
        override val handshakeTimeout: Duration? = null
    }

    @Test(timeout = 300_000)
    fun `RPC acceptor with SSL options is TLS only`() {
        val transport = ArtemisTcpTransport.rpcAcceptorTcpTransport(address, BrokerRpcSslOptions(Paths.get("rpcsslkeystore.jks"), "password"), 1024)
        assertThat(transport.params[TransportConstants.SSL_ENABLED_PROP_NAME]).isEqualTo(true)
        // RPC clients are authenticated with a username and password, not a client certificate.
        assertThat(transport.params[TransportConstants.NEED_CLIENT_AUTH_PROP_NAME]).isEqualTo(false)
        assertThat(transport.params[TransportConstants.ENABLED_PROTOCOLS_PROP_NAME]).isEqualTo("TLSv1.3,TLSv1.2")
    }

    @Test(timeout = 300_000)
    fun `RPC acceptor with SSL options allows only the TLS versions it is given`() {
        val transport = ArtemisTcpTransport.rpcAcceptorTcpTransport(address, BrokerRpcSslOptions(Paths.get("rpcsslkeystore.jks"), "password"), 1024,
                tlsVersions = listOf("TLSv1.2"))
        assertThat(transport.params[TransportConstants.SSL_ENABLED_PROP_NAME]).isEqualTo(true)
        assertThat(transport.params[TransportConstants.ENABLED_PROTOCOLS_PROP_NAME]).isEqualTo("TLSv1.2")
    }

    @Test(timeout = 300_000)
    fun `RPC acceptor without SSL options is explicitly plain-text`() {
        val transport = ArtemisTcpTransport.rpcAcceptorTcpTransport(address, null, 1024)
        assertThat(transport.params).doesNotContainKey(TransportConstants.SSL_ENABLED_PROP_NAME)
        assertThat(transport.params).doesNotContainKey(TransportConstants.ENABLED_PROTOCOLS_PROP_NAME)
    }

    @Test(timeout = 300_000)
    fun `RPC connector with SSL options is TLS only`() {
        val transport = ArtemisTcpTransport.rpcConnectorTcpTransport(address, ClientRpcSslOptions(Paths.get("rpcssltruststore.jks"), "password"))
        assertThat(transport.params[TransportConstants.SSL_ENABLED_PROP_NAME]).isEqualTo(true)
        assertThat(transport.params[TransportConstants.ENABLED_PROTOCOLS_PROP_NAME]).isEqualTo("TLSv1.3,TLSv1.2")
    }

    @Test(timeout = 300_000)
    fun `TLS 1_3 suites are listed before the TLS 1_2 suites of earlier releases`() {
        val transport = ArtemisTcpTransport.rpcConnectorTcpTransport(address, ClientRpcSslOptions(Paths.get("rpcssltruststore.jks"), "password"))
        assertThat(transport.params[TransportConstants.ENABLED_CIPHER_SUITES_PROP_NAME]).isEqualTo(
                "TLS_AES_256_GCM_SHA384,TLS_AES_128_GCM_SHA256,TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256,TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256"
        )
    }

    @Test(timeout = 300_000)
    fun `transports of the node take their TLS versions from the SSL configuration`() {
        val allowsBoth = configureTestSSL(CordaX500Name("MegaCorp", "London", "GB"))
        val limited = object : MutualSslConfiguration by allowsBoth {
            override val tlsVersions = listOf("TLSv1.2")
        }
        fun transports(config: MutualSslConfiguration) = listOf(
                ArtemisTcpTransport.p2pAcceptorTcpTransport(address, config, 1024),
                ArtemisTcpTransport.p2pConnectorTcpTransport(address, config),
                ArtemisTcpTransport.rpcInternalAcceptorTcpTransport(address, config, 1024),
                ArtemisTcpTransport.rpcInternalClientTcpTransport(address, config)
        )
        assertThat(transports(allowsBoth).map { it.params[TransportConstants.ENABLED_PROTOCOLS_PROP_NAME] }).containsOnly("TLSv1.3,TLSv1.2")
        assertThat(transports(limited).map { it.params[TransportConstants.ENABLED_PROTOCOLS_PROP_NAME] }).containsOnly("TLSv1.2")
        // The suites do not change with the versions: a suite is only ever used with its own protocol version.
        assertThat((transports(allowsBoth) + transports(limited)).map { it.params[TransportConstants.ENABLED_CIPHER_SUITES_PROP_NAME] })
                .containsOnly(ArtemisTcpTransport.CIPHER_SUITES.joinToString(","))
    }

    @Test(timeout = 300_000)
    fun `a transport cannot be created without a TLS version`() {
        val noVersions = object : MutualSslConfiguration by configureTestSSL(CordaX500Name("MegaCorp", "London", "GB")) {
            override val tlsVersions = emptyList<String>()
        }
        assertThatIllegalArgumentException().isThrownBy {
            ArtemisTcpTransport.p2pConnectorTcpTransport(address, noVersions)
        }.withMessageContaining("At least one TLS version")
    }

    @Test(timeout = 300_000)
    fun `TLS versions from configuration are validated`() {
        assertThat(ArtemisTcpTransport.validateTlsVersions(listOf("TLSv1.3", "TLSv1.2"))).isEmpty()
        assertThat(ArtemisTcpTransport.validateTlsVersions(listOf("TLSv1.2"))).isEmpty()
        assertThat(ArtemisTcpTransport.validateTlsVersions(listOf("TLSv1.3"))).isEmpty()
        assertThat(ArtemisTcpTransport.validateTlsVersions(emptyList())).containsExactly("at least one TLS version is required")
        assertThat(ArtemisTcpTransport.validateTlsVersions(listOf("TLSv1.2", "TLSv1.1", "SSLv3")).single())
                .contains("[TLSv1.1, SSLv3]").contains("[TLSv1.3, TLSv1.2]")
        assertThat(ArtemisTcpTransport.validateTlsVersions(listOf("TLSv1.2", "TLSv1.2")).single()).contains("must not be repeated")
        // The names are those of the JDK, exactly.
        assertThat(ArtemisTcpTransport.validateTlsVersions(listOf("tlsv1.2"))).isNotEmpty()
    }

    @Test(timeout = 300_000)
    fun `internal RPC connector fails closed if the key store or trust store is missing`() {
        assertThatIllegalArgumentException().isThrownBy {
            ArtemisTcpTransport.rpcInternalClientTcpTransport(address, PartialSslConfiguration(null, null))
        }.withMessageContaining("key store is required")
    }
}
