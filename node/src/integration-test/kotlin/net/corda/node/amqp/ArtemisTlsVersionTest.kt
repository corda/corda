package net.corda.node.amqp

import io.netty.handler.ssl.SslHandler
import net.corda.core.internal.declaredField
import net.corda.core.utilities.NetworkHostAndPort
import net.corda.coretesting.internal.rigorousMock
import net.corda.coretesting.internal.stubs.CertificateStoreStubs
import net.corda.node.services.config.NodeConfiguration
import net.corda.node.services.config.configureWithDevSSLCertificate
import net.corda.node.services.messaging.ArtemisMessagingServer
import net.corda.nodeapi.internal.ArtemisMessagingClient
import net.corda.nodeapi.internal.ArtemisMessagingComponent.Companion.P2P_PREFIX
import net.corda.nodeapi.internal.protonwrapper.messages.MessageStatus
import net.corda.nodeapi.internal.protonwrapper.netty.AMQPClient
import net.corda.nodeapi.internal.protonwrapper.netty.ConnectionChange
import net.corda.testing.core.BOB_NAME
import net.corda.testing.core.CHARLIE_NAME
import net.corda.testing.core.MAX_MESSAGE_SIZE
import net.corda.testing.driver.internal.incrementalPortAllocation
import org.apache.activemq.artemis.api.core.QueueConfiguration
import org.apache.activemq.artemis.api.core.RoutingType
import org.apache.activemq.artemis.core.remoting.impl.netty.NettyConnection
import org.apache.activemq.artemis.core.server.ActiveMQServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.whenever
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.io.path.div

/**
 * The TLS version on the node's Artemis P2P acceptor, with the JDK and with the OpenSSL engine. Two kinds of client connect to it:
 * an [AMQPClient], which is the bridge of another node, and an [ArtemisMessagingClient], which is the node's own client and uses
 * the node's own TLS settings.
 */
@RunWith(Parameterized::class)
class ArtemisTlsVersionTest(private val openSsl: Boolean) {
    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "OpenSSL = {0}")
        fun data(): List<Array<Boolean>> = listOf(arrayOf(false), arrayOf(true))
    }

    @Rule
    @JvmField
    val temporaryFolder = TemporaryFolder()

    private val portAllocation = incrementalPortAllocation()

    private abstract class AbstractNodeConfiguration : NodeConfiguration

    private class Outcome(val peerConnection: ConnectionChange?,
                          val messageStatus: MessageStatus?,
                          val ownClientTlsVersion: String?,
                          val brokerSessions: List<TlsSessionInfo>)

    /**
     * Starts the P2P broker of a node which allows [nodeTlsVersions], connects the node's own client and the bridge of a peer which
     * allows [peerTlsVersions], and sends a message from the peer.
     */
    private fun connect(nodeTlsVersions: List<String>, peerTlsVersions: List<String>): Outcome {
        val artemisAddress = NetworkHostAndPort("localhost", portAllocation.nextPort())
        val baseDirectory = temporaryFolder.newFolder().toPath()
        val certificatesDirectory = baseDirectory / "certificates"
        val signingCertificateStore = CertificateStoreStubs.Signing.withCertificatesDirectory(certificatesDirectory)
        val p2pSslConfiguration = CertificateStoreStubs.P2P.withCertificatesDirectory(certificatesDirectory).withTlsSettings(openSsl, nodeTlsVersions)
        val nodeConfig = rigorousMock<AbstractNodeConfiguration>().also {
            doReturn(baseDirectory).whenever(it).baseDirectory
            doReturn(certificatesDirectory).whenever(it).certificatesDirectory
            doReturn(CHARLIE_NAME).whenever(it).myLegalName
            doReturn(signingCertificateStore).whenever(it).signingCertificateStore
            doReturn(p2pSslConfiguration).whenever(it).p2pSslOptions
            doReturn(artemisAddress).whenever(it).p2pAddress
            doReturn(null).whenever(it).jmxMonitoringHttpPort
            doReturn(true).whenever(it).crlCheckSoftFail
            doReturn(true).whenever(it).crlCheckArtemisServer
        }
        nodeConfig.configureWithDevSSLCertificate()

        val server = ArtemisMessagingServer(nodeConfig, artemisAddress, MAX_MESSAGE_SIZE)
        server.start()
        try {
            val ownClient = ArtemisMessagingClient(p2pSslConfiguration, artemisAddress, MAX_MESSAGE_SIZE)
            val started = ownClient.start()
            try {
                return sendFromPeer(server, started, artemisAddress, peerTlsVersions)
            } finally {
                ownClient.stop()
            }
        } finally {
            server.stop()
        }
    }

    private fun sendFromPeer(server: ArtemisMessagingServer,
                             ownClient: ArtemisMessagingClient.Started,
                             artemisAddress: NetworkHostAndPort,
                             peerTlsVersions: List<String>): Outcome {
        val sendAddress = P2P_PREFIX + "Test"
        ownClient.session.createQueue(QueueConfiguration.of("queue").setRoutingType(RoutingType.ANYCAST).setAddress(sendAddress).setDurable(true))
        val peerConfig = amqpConfiguration(tlsPeer(BOB_NAME), openSsl, peerTlsVersions, client = true)
        return AMQPClient(listOf(artemisAddress), setOf(CHARLIE_NAME), peerConfig).use { amqpClient ->
            val events = LinkedBlockingQueue<ConnectionChange>()
            amqpClient.onConnection.subscribe { events.add(it) }
            amqpClient.start()
            val peerConnection = events.poll(60, TimeUnit.SECONDS)
            val messageStatus = if (peerConnection?.connected == true) {
                val message = amqpClient.createMessage("Test".toByteArray(), sendAddress, CHARLIE_NAME.toString(), emptyMap())
                amqpClient.write(message)
                message.onComplete.get(30, TimeUnit.SECONDS)
            } else {
                null
            }
            val ownClientChannel = (ownClient.sessionFactory.connection.transportConnection as NettyConnection).nettyChannel
            Outcome(
                    peerConnection,
                    messageStatus,
                    ownClientChannel.pipeline().get(SslHandler::class.java)?.engine()?.session?.protocol,
                    server.declaredField<ActiveMQServer>("activeMQServer").value.tlsSessions()
            )
        }
    }

    private fun assertPeerConnectedWith(outcome: Outcome, expectedTlsVersion: String) {
        assertThat(outcome.peerConnection?.connected).isTrue()
        assertThat(outcome.peerConnection?.tlsVersion).isEqualTo(expectedTlsVersion)
        assertThat(outcome.messageStatus).isEqualTo(MessageStatus.Acknowledged)
    }

    @Test(timeout = 300_000)
    fun `TLS 1_3 is negotiated when the node and the peer allow it`() {
        val outcome = connect(TLS_1_3_AND_1_2, TLS_1_3_AND_1_2)
        assertPeerConnectedWith(outcome, TLS_1_3)
        assertThat(outcome.ownClientTlsVersion).isEqualTo(TLS_1_3)
        // The broker holds the connection of the peer and those of the node's own client.
        assertThat(outcome.brokerSessions.size).isGreaterThanOrEqualTo(2)
        assertThat(outcome.brokerSessions.map { it.tlsVersion }).containsOnly(TLS_1_3)
        val allowedSuites = if (openSsl) BORINGSSL_TLS_1_3_SUITES else CORDA_TLS_1_3_SUITES
        assertThat(outcome.brokerSessions.map { it.cipherSuite }).allMatch { it in allowedSuites }
    }

    @Test(timeout = 300_000)
    fun `TLS 1_2 is negotiated with a peer which is limited to it`() {
        val outcome = connect(TLS_1_3_AND_1_2, TLS_1_2_ONLY)
        assertPeerConnectedWith(outcome, TLS_1_2)
        // The node's own client is not held back by the peer: the broker has connections of both versions at the same time.
        assertThat(outcome.ownClientTlsVersion).isEqualTo(TLS_1_3)
        assertThat(outcome.brokerSessions.map { it.tlsVersion }).contains(TLS_1_2, TLS_1_3)
    }

    @Test(timeout = 300_000)
    fun `TLS 1_2 is negotiated when the node is limited to it`() {
        val outcome = connect(TLS_1_2_ONLY, TLS_1_3_AND_1_2)
        assertPeerConnectedWith(outcome, TLS_1_2)
        // The limit of the node covers its own client as well as its acceptor.
        assertThat(outcome.ownClientTlsVersion).isEqualTo(TLS_1_2)
        assertThat(outcome.brokerSessions.map { it.tlsVersion }).containsOnly(TLS_1_2)
    }
}
