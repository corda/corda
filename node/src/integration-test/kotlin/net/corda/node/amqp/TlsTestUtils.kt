package net.corda.node.amqp

import io.netty.handler.ssl.SslHandler
import net.corda.core.crypto.Crypto
import net.corda.core.crypto.SignatureScheme
import net.corda.core.identity.CordaX500Name
import net.corda.core.utilities.NetworkHostAndPort
import net.corda.nodeapi.internal.ArtemisMessagingComponent.Companion.P2P_PREFIX
import net.corda.nodeapi.internal.ArtemisTcpTransport
import net.corda.nodeapi.internal.DEV_INTERMEDIATE_CA
import net.corda.nodeapi.internal.DEV_ROOT_CA
import net.corda.nodeapi.internal.config.CertificateStore
import net.corda.nodeapi.internal.config.MutualSslConfiguration
import net.corda.nodeapi.internal.createDevNodeCa
import net.corda.nodeapi.internal.crypto.CertificateType
import net.corda.nodeapi.internal.crypto.X509KeyStore
import net.corda.nodeapi.internal.crypto.X509Utilities
import net.corda.nodeapi.internal.protonwrapper.messages.MessageStatus
import net.corda.nodeapi.internal.protonwrapper.netty.AMQPClient
import net.corda.nodeapi.internal.protonwrapper.netty.AMQPConfiguration
import net.corda.nodeapi.internal.protonwrapper.netty.AMQPServer
import net.corda.nodeapi.internal.protonwrapper.netty.ConnectionChange
import net.corda.nodeapi.internal.protonwrapper.netty.JdkHybridGroupCheck
import net.corda.nodeapi.internal.protonwrapper.netty.RevocationConfig
import net.corda.nodeapi.internal.protonwrapper.netty.RevocationConfigImpl
import net.corda.nodeapi.internal.protonwrapper.netty.negotiatedKeyExchangeGroup
import net.corda.testing.core.MAX_MESSAGE_SIZE
import org.apache.activemq.artemis.core.remoting.impl.netty.NettyConnection
import org.apache.activemq.artemis.core.server.ActiveMQServer
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

internal const val TLS_1_3 = ArtemisTcpTransport.TLS_1_3
internal const val TLS_1_2 = ArtemisTcpTransport.TLS_1_2

/** What a peer allows which has TLS 1.3: the default of this release. */
internal val TLS_1_3_AND_1_2: List<String> = ArtemisTcpTransport.TLS_VERSIONS

/** What a peer allows which is limited to TLS 1.2, by its configuration or because it is a release without TLS 1.3. */
internal val TLS_1_2_ONLY: List<String> = listOf(TLS_1_2)

/** The TLS 1.3 suites in Corda's list. */
internal val CORDA_TLS_1_3_SUITES = listOf("TLS_AES_256_GCM_SHA384", "TLS_AES_128_GCM_SHA256")

/** BoringSSL does not let the caller choose TLS 1.3 suites, so two BoringSSL peers may use any of the three it has. */
internal val BORINGSSL_TLS_1_3_SUITES = CORDA_TLS_1_3_SUITES + "TLS_CHACHA20_POLY1305_SHA256"

/** The name BoringSSL gives the group which two peers agree on when one of them does not have the hybrid group. */
internal const val CLASSICAL_KEY_EXCHANGE_GROUP = "X25519"

internal const val HYBRID_KEY_EXCHANGE_GROUP = ArtemisTcpTransport.HYBRID_KEY_EXCHANGE_GROUP

/**
 * Whether the TLS engine of the JDK which runs the tests has the hybrid key exchange group. Java 17 gets the group with an update,
 * and an end on the JDK engine takes no list of groups. So what such an end negotiates depends on the JDK, and a test with such an
 * end has to hold on a JDK with the group and on one without.
 */
internal val jdkOffersHybridGroup: Boolean by lazy { JdkHybridGroupCheck.check().offersHybridGroup }

/**
 * The group of a connection between an end on the OpenSSL engine which offers the hybrid group and an end on the JDK engine, as
 * the end on the OpenSSL engine reports it.
 */
internal val groupWithJdkEnd: String get() = if (jdkOffersHybridGroup) HYBRID_KEY_EXCHANGE_GROUP else CLASSICAL_KEY_EXCHANGE_GROUP

/** What a peer offers which has the hybrid key exchange group: the default of this release on the OpenSSL engine. */
internal val HYBRID_AND_CLASSICAL_GROUPS: List<String> = ArtemisTcpTransport.TLS_KEY_EXCHANGE_GROUPS

/** What a peer offers which requires the hybrid key exchange group. */
internal val HYBRID_GROUP_ONLY: List<String> = listOf(ArtemisTcpTransport.HYBRID_KEY_EXCHANGE_GROUP)

/**
 * What Netty up to 4.1.141 offers on the OpenSSL engine when it is told nothing, which is what a release without the hybrid group
 * offers.
 */
internal val CLASSICAL_GROUPS_ONLY: List<String> = ArtemisTcpTransport.TLS_KEY_EXCHANGE_GROUPS - ArtemisTcpTransport.HYBRID_KEY_EXCHANGE_GROUP

internal fun engineName(openSsl: Boolean): String = if (openSsl) "OpenSSL" else "JDK"

/** The identity of one end of a TLS connection: a TLS key and certificate under the dev root, and a trust store with the dev root. */
internal class TlsPeer(val name: CordaX500Name, val keyStore: CertificateStore, val trustStore: CertificateStore)

internal fun tlsPeer(name: CordaX500Name, tlsKeyScheme: SignatureScheme = X509Utilities.DEFAULT_TLS_SIGNATURE_SCHEME): TlsPeer {
    val password = "password"
    val nodeCa = createDevNodeCa(DEV_INTERMEDIATE_CA, name)
    val tlsKeyPair = Crypto.generateKeyPair(tlsKeyScheme)
    val tlsCert = X509Utilities.createCertificate(CertificateType.TLS, nodeCa.certificate, nodeCa.keyPair, name.x500Principal, tlsKeyPair.public)
    val chain = listOf(tlsCert, nodeCa.certificate, DEV_INTERMEDIATE_CA.certificate, DEV_ROOT_CA.certificate)
    val keyStore = X509KeyStore(password).apply { setPrivateKey(X509Utilities.CORDA_CLIENT_TLS, tlsKeyPair.private, chain, password) }
    val trustStore = X509KeyStore(password).apply { setCertificate(X509Utilities.CORDA_ROOT_CA, DEV_ROOT_CA.certificate) }
    return TlsPeer(name, CertificateStore.of(keyStore, password, password), CertificateStore.of(trustStore, password, password))
}

@Suppress("LongParameterList")
internal fun amqpConfiguration(peer: TlsPeer,
                               openSsl: Boolean,
                               versions: List<String>,
                               client: Boolean = false,
                               revocationMode: RevocationConfig.Mode = RevocationConfig.Mode.SOFT_FAIL,
                               handshakeTimeout: Duration? = null,
                               keyExchangeGroups: List<String> = ArtemisTcpTransport.TLS_KEY_EXCHANGE_GROUPS): AMQPConfiguration {
    return object : AMQPConfiguration {
        override val keyStore = peer.keyStore
        override val trustStore = peer.trustStore
        override val maxMessageSize: Int = MAX_MESSAGE_SIZE
        override val revocationConfig: RevocationConfig = RevocationConfigImpl(revocationMode)
        override val useOpenSsl: Boolean = openSsl
        override val sourceX500Name: String? = if (client) peer.name.toString() else null
        override val tlsVersions: List<String> = versions
        override val tlsKeyExchangeGroups: List<String> = keyExchangeGroups
        override val sslHandshakeTimeout: Duration get() = handshakeTimeout ?: super.sslHandshakeTimeout
    }
}

/** The same key store and trust store, used with another TLS engine or other TLS versions. */
internal fun MutualSslConfiguration.withTlsSettings(openSsl: Boolean = this.useOpenSsl,
                                                    versions: List<String> = this.tlsVersions,
                                                    keyExchangeGroups: List<String> = this.tlsKeyExchangeGroups): MutualSslConfiguration {
    val original = this
    return object : MutualSslConfiguration by original {
        override val useOpenSsl: Boolean = openSsl
        override val tlsVersions: List<String> = versions
        override val tlsKeyExchangeGroups: List<String> = keyExchangeGroups
    }
}

/** The connection events of both ends of one attempt of an [AMQPClient] to talk to an [AMQPServer]. */
internal class AmqpExchange(val clientEvents: List<ConnectionChange>, val serverEvents: List<ConnectionChange>, val messageStatus: MessageStatus?) {
    override fun toString(): String = "client events: $clientEvents, server events: $serverEvents, message: $messageStatus"
}

/**
 * Starts an [AMQPServer] and an [AMQPClient] which connects to it, waits for the first connection event of the client and, if that
 * reports a connection, sends one message and waits for its outcome.
 */
internal fun exchangeMessage(clientConfig: AMQPConfiguration, serverConfig: AMQPConfiguration, serverName: CordaX500Name, port: Int): AmqpExchange {
    val clientEvents = CopyOnWriteArrayList<ConnectionChange>()
    val serverEvents = CopyOnWriteArrayList<ConnectionChange>()
    var messageStatus: MessageStatus? = null
    AMQPServer("localhost", port, serverConfig).use { amqpServer ->
        amqpServer.start()
        amqpServer.onReceive.subscribe { it.complete(true) }
        amqpServer.onConnection.subscribe { serverEvents += it }
        AMQPClient(listOf(NetworkHostAndPort("localhost", port)), setOf(serverName), clientConfig).use { amqpClient ->
            amqpClient.onConnection.subscribe { clientEvents += it }
            amqpClient.start()
            waitUntil(Duration.ofSeconds(60)) { clientEvents.isNotEmpty() }
            if (clientEvents.firstOrNull()?.connected == true) {
                val message = amqpClient.createMessage("Test".toByteArray(), P2P_PREFIX + "Test", serverName.toString(), emptyMap())
                amqpClient.write(message)
                messageStatus = message.onComplete.get(30, TimeUnit.SECONDS)
            }
            waitUntil(Duration.ofSeconds(10)) { serverEvents.isNotEmpty() }
        }
    }
    return AmqpExchange(clientEvents.toList(), serverEvents.toList(), messageStatus)
}

/** Waits until [condition] holds, for [timeout] at most, and returns whether it held. */
internal fun waitUntil(timeout: Duration, condition: () -> Boolean): Boolean {
    val deadline = System.nanoTime() + timeout.toNanos()
    while (!condition()) {
        if (System.nanoTime() > deadline) return false
        Thread.sleep(20)
    }
    return true
}

/** What the TLS session of one connection of a broker negotiated. */
internal data class TlsSessionInfo(val localPort: Int, val tlsVersion: String?, val cipherSuite: String?, val keyExchangeGroup: String? = null)

/** The negotiated TLS version and cipher suite of every connection the broker holds at the moment. */
internal fun ActiveMQServer.tlsSessions(): List<TlsSessionInfo> {
    return remotingService.connections.mapNotNull { connection ->
        val channel = (connection.transportConnection as? NettyConnection)?.nettyChannel ?: return@mapNotNull null
        val engine = channel.pipeline().get(SslHandler::class.java)?.engine()
        val session = engine?.session
        TlsSessionInfo((channel.localAddress() as InetSocketAddress).port, session?.protocol, session?.cipherSuite, engine?.negotiatedKeyExchangeGroup())
    }
}
