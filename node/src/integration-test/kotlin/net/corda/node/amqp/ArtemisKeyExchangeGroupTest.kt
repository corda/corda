package net.corda.node.amqp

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
import net.corda.nodeapi.internal.protonwrapper.netty.ConnectionResult
import net.corda.testing.core.BOB_NAME
import net.corda.testing.core.CHARLIE_NAME
import net.corda.testing.core.MAX_MESSAGE_SIZE
import net.corda.testing.driver.internal.incrementalPortAllocation
import org.apache.activemq.artemis.api.core.QueueConfiguration
import org.apache.activemq.artemis.api.core.RoutingType
import org.apache.activemq.artemis.core.server.ActiveMQServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.whenever
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.io.path.div

/**
 * The key exchange group of the connections of the P2P broker of a node: the connections which the node's own Artemis client makes
 * to it, and the connection of the bridge of a peer.
 *
 * The broker's acceptor and the node's own client get their TLS contexts from Artemis, through the node's context factory, and not
 * from the code which serves the AMQP client and server. With the OpenSSL engine both must list the hybrid group.
 */
class ArtemisKeyExchangeGroupTest {
    @Rule
    @JvmField
    val temporaryFolder = TemporaryFolder()

    private val portAllocation = incrementalPortAllocation()

    private abstract class AbstractNodeConfiguration : NodeConfiguration

    /**
     * @property ownClientGroups What the broker reports for each connection of the node's own client, before the peer connects.
     * @property peerGroupAtBroker What the broker reports for the connection of the peer.
     */
    private class Outcome(val ownClientGroups: List<String?>, val peerConnection: ConnectionChange?, val messageStatus: MessageStatus?,
                          val peerGroupAtBroker: String?)

    private fun connect(nodeOpenSsl: Boolean = true,
                        nodeGroups: List<String> = HYBRID_AND_CLASSICAL_GROUPS,
                        peerOpenSsl: Boolean = true,
                        peerGroups: List<String> = HYBRID_AND_CLASSICAL_GROUPS): Outcome {
        val artemisAddress = NetworkHostAndPort("localhost", portAllocation.nextPort())
        val baseDirectory = temporaryFolder.newFolder().toPath()
        val certificatesDirectory = baseDirectory / "certificates"
        val signingCertificateStore = CertificateStoreStubs.Signing.withCertificatesDirectory(certificatesDirectory)
        val p2pSslConfiguration = CertificateStoreStubs.P2P.withCertificatesDirectory(certificatesDirectory)
                .withTlsSettings(openSsl = nodeOpenSsl, keyExchangeGroups = nodeGroups)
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
            val broker = server.declaredField<ActiveMQServer>("activeMQServer").value
            val ownClient = ArtemisMessagingClient(p2pSslConfiguration, artemisAddress, MAX_MESSAGE_SIZE)
            val started = ownClient.start()
            try {
                val ownClientGroups = broker.tlsSessions().map { it.keyExchangeGroup }
                assertThat(ownClientGroups).isNotEmpty()
                return sendFromPeer(broker, started, artemisAddress, ownClientGroups, peerOpenSsl, peerGroups)
            } finally {
                ownClient.stop()
            }
        } finally {
            server.stop()
        }
    }

    @Suppress("LongParameterList")
    private fun sendFromPeer(broker: ActiveMQServer,
                             ownClient: ArtemisMessagingClient.Started,
                             artemisAddress: NetworkHostAndPort,
                             ownClientGroups: List<String?>,
                             peerOpenSsl: Boolean,
                             peerGroups: List<String>): Outcome {
        val sendAddress = P2P_PREFIX + "Test"
        ownClient.session.createQueue(QueueConfiguration.of("queue").setRoutingType(RoutingType.ANYCAST).setAddress(sendAddress).setDurable(true))
        val peerConfig = amqpConfiguration(tlsPeer(BOB_NAME), peerOpenSsl, TLS_1_3_AND_1_2, client = true, keyExchangeGroups = peerGroups)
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
            val peerGroupAtBroker = if (peerConnection?.connected == true) groupOfNewConnection(broker, ownClientGroups) else null
            Outcome(ownClientGroups, peerConnection, messageStatus, peerGroupAtBroker)
        }
    }

    /** The connection of the peer is the one which the broker did not have before. */
    private fun groupOfNewConnection(broker: ActiveMQServer, groupsBefore: List<String?>): String? {
        val groupsNow = broker.tlsSessions().map { it.keyExchangeGroup }
        assertThat(groupsNow).hasSize(groupsBefore.size + 1)
        return groupsNow.toMutableList().apply { groupsBefore.forEach { remove(it) } }.single()
    }

    private fun assertDelivered(outcome: Outcome) {
        assertThat(outcome.peerConnection?.connected).isTrue()
        assertThat(outcome.peerConnection?.tlsVersion).isEqualTo(TLS_1_3)
        assertThat(outcome.messageStatus).isEqualTo(MessageStatus.Acknowledged)
    }

    @Test(timeout = 300_000)
    fun `the node's own client and the bridge of a peer use the hybrid group when all are on the OpenSSL engine`() {
        val outcome = connect()

        assertDelivered(outcome)
        assertThat(outcome.ownClientGroups).containsOnly(HYBRID_KEY_EXCHANGE_GROUP)
        assertThat(outcome.peerConnection?.tlsKeyExchangeGroup).isEqualTo(HYBRID_KEY_EXCHANGE_GROUP)
        assertThat(outcome.peerGroupAtBroker).isEqualTo(HYBRID_KEY_EXCHANGE_GROUP)
    }

    @Test(timeout = 300_000)
    fun `peer on the JDK engine connects with the hybrid group if its JDK has it, and with a classical group if not`() {
        val outcome = connect(peerOpenSsl = false)

        assertDelivered(outcome)
        assertThat(outcome.ownClientGroups).containsOnly(HYBRID_KEY_EXCHANGE_GROUP)
        assertThat(outcome.peerConnection?.tlsKeyExchangeGroup).isNull()
        assertThat(outcome.peerGroupAtBroker).isEqualTo(groupWithJdkEnd)
    }

    @Test(timeout = 300_000)
    fun `peer without the hybrid group connects with a classical group`() {
        val outcome = connect(peerGroups = CLASSICAL_GROUPS_ONLY)

        assertDelivered(outcome)
        assertThat(outcome.ownClientGroups).containsOnly(HYBRID_KEY_EXCHANGE_GROUP)
        assertThat(outcome.peerConnection?.tlsKeyExchangeGroup).isEqualTo(CLASSICAL_KEY_EXCHANGE_GROUP)
        assertThat(outcome.peerGroupAtBroker).isEqualTo(CLASSICAL_KEY_EXCHANGE_GROUP)
    }

    @Test(timeout = 300_000)
    fun `node without the hybrid group is reached with a classical group`() {
        val outcome = connect(nodeGroups = CLASSICAL_GROUPS_ONLY)

        assertDelivered(outcome)
        assertThat(outcome.ownClientGroups).containsOnly(CLASSICAL_KEY_EXCHANGE_GROUP)
        assertThat(outcome.peerConnection?.tlsKeyExchangeGroup).isEqualTo(CLASSICAL_KEY_EXCHANGE_GROUP)
        assertThat(outcome.peerGroupAtBroker).isEqualTo(CLASSICAL_KEY_EXCHANGE_GROUP)
    }

    @Test(timeout = 300_000)
    fun `node on the JDK engine is reached with the hybrid group if its JDK has it, and with a classical group if not`() {
        val outcome = connect(nodeOpenSsl = false)

        assertDelivered(outcome)
        // The JDK engine cannot tell the group. The peer can: it is on the OpenSSL engine.
        assertThat(outcome.ownClientGroups).containsOnlyNulls()
        assertThat(outcome.peerGroupAtBroker).isNull()
        assertThat(outcome.peerConnection?.tlsKeyExchangeGroup).isEqualTo(groupWithJdkEnd)
    }

    @Test(timeout = 300_000)
    fun `node which requires the hybrid group serves its own client and a peer which offers the group`() {
        val outcome = connect(nodeGroups = HYBRID_GROUP_ONLY)

        assertDelivered(outcome)
        assertThat(outcome.ownClientGroups).containsOnly(HYBRID_KEY_EXCHANGE_GROUP)
        assertThat(outcome.peerGroupAtBroker).isEqualTo(HYBRID_KEY_EXCHANGE_GROUP)
    }

    /** The peer must learn that it was refused, so that it backs off as it does when its certificate is rejected. */
    private fun assertRefused(outcome: Outcome) {
        assertThat(outcome.ownClientGroups).containsOnly(HYBRID_KEY_EXCHANGE_GROUP)
        assertThat(outcome.peerConnection?.connected).isFalse()
        assertThat(outcome.peerConnection?.connectionResult).isEqualTo(ConnectionResult.HANDSHAKE_FAILURE)
        assertThat(outcome.messageStatus).isNull()
    }

    @Test(timeout = 300_000)
    fun `node which requires the hybrid group refuses a peer on the JDK engine of a JDK without that group`() {
        assumeFalse("The JDK which runs the test has the hybrid group", jdkOffersHybridGroup)
        assertRefused(connect(nodeGroups = HYBRID_GROUP_ONLY, peerOpenSsl = false))
    }

    @Test(timeout = 300_000)
    fun `node which requires the hybrid group serves a peer on the JDK engine of a JDK with that group`() {
        assumeTrue("The JDK which runs the test does not have the hybrid group", jdkOffersHybridGroup)
        val outcome = connect(nodeGroups = HYBRID_GROUP_ONLY, peerOpenSsl = false)

        assertDelivered(outcome)
        assertThat(outcome.ownClientGroups).containsOnly(HYBRID_KEY_EXCHANGE_GROUP)
        assertThat(outcome.peerGroupAtBroker).isEqualTo(HYBRID_KEY_EXCHANGE_GROUP)
    }

    @Test(timeout = 300_000)
    fun `node which requires the hybrid group refuses a peer on the OpenSSL engine without that group`() {
        assertRefused(connect(nodeGroups = HYBRID_GROUP_ONLY, peerGroups = CLASSICAL_GROUPS_ONLY))
    }
}
