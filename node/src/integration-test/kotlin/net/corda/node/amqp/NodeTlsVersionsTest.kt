package net.corda.node.amqp

import net.corda.client.rpc.CordaRPCClient
import net.corda.core.identity.CordaX500Name
import net.corda.core.identity.Party
import net.corda.core.messaging.CordaRPCOps
import net.corda.core.utilities.NetworkHostAndPort
import net.corda.core.utilities.OpaqueBytes
import net.corda.core.utilities.getOrThrow
import net.corda.finance.DOLLARS
import net.corda.finance.contracts.asset.Cash
import net.corda.finance.flows.CashIssueAndPaymentFlow
import net.corda.node.services.Permissions.Companion.all
import net.corda.nodeapi.internal.protonwrapper.netty.AMQPClient
import net.corda.nodeapi.internal.protonwrapper.netty.ConnectionChange
import net.corda.testing.core.CHARLIE_NAME
import net.corda.testing.core.DUMMY_BANK_A_NAME
import net.corda.testing.core.DUMMY_BANK_B_NAME
import net.corda.testing.driver.DriverParameters
import net.corda.testing.driver.NodeHandle
import net.corda.testing.driver.driver
import net.corda.testing.driver.internal.NodeHandleInternal
import net.corda.testing.node.User
import net.corda.testing.node.internal.FINANCE_CORDAPPS
import org.assertj.core.api.Assertions.assertThat
import org.junit.Test
import java.time.Duration
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The node option `tlsVersions`, on real nodes: a node which is limited to TLS 1.2 and a node with the default settings must be able
 * to transact, whichever of them starts. That is the situation while the nodes of a network are upgraded one by one, and after one
 * of them has been taken back to TLS 1.2.
 */
class NodeTlsVersionsTest {
    private val testUser = User("test", "test", setOf(all()))

    /** Connects to the P2P address of a node as the bridge of another node would, and returns what the connection negotiated. */
    private fun connectToP2PAddress(address: NetworkHostAndPort, nodeName: CordaX500Name): ConnectionChange? {
        val peerConfig = amqpConfiguration(tlsPeer(CHARLIE_NAME), openSsl = false, versions = TLS_1_3_AND_1_2, client = true)
        return AMQPClient(listOf(address), setOf(nodeName), peerConfig).use { amqpClient ->
            val events = LinkedBlockingQueue<ConnectionChange>()
            amqpClient.onConnection.subscribe { events.add(it) }
            amqpClient.start()
            events.poll(60, TimeUnit.SECONDS)
        }
    }

    private fun CordaRPCOps.payTo(recipient: NodeHandle, dollars: Int, notary: Party) {
        startFlowDynamic(
                CashIssueAndPaymentFlow::class.java,
                DOLLARS(dollars),
                OpaqueBytes.of(0.toByte()),
                recipient.nodeInfo.legalIdentities[0],
                true,
                notary
        ).returnValue.getOrThrow()
    }

    private fun CordaRPCOps.cashBalance(): Long = vaultQuery(Cash.State::class.java).states.sumOf { it.state.data.amount.quantity }

    @Test(timeout = 300_000)
    fun `node limited to TLS 1_2 and node with the default TLS versions transact in both directions`() {
        driver(DriverParameters(startNodesInProcess = true, inMemoryDB = true, cordappsForAllNodes = FINANCE_CORDAPPS)) {
            val (limitedNode, defaultNode) = listOf(
                    startNode(providedName = DUMMY_BANK_A_NAME, rpcUsers = listOf(testUser), customOverrides = mapOf("tlsVersions" to TLS_1_2_ONLY)),
                    startNode(providedName = DUMMY_BANK_B_NAME, rpcUsers = listOf(testUser))
            ).map { it.getOrThrow() }
            assertThat((limitedNode as NodeHandleInternal).configuration.p2pSslOptions.tlsVersions).isEqualTo(TLS_1_2_ONLY)
            assertThat((defaultNode as NodeHandleInternal).configuration.p2pSslOptions.tlsVersions).isEqualTo(TLS_1_3_AND_1_2)

            // What the P2P acceptor of each node negotiates with a peer which allows both versions.
            val toLimitedNode = connectToP2PAddress(limitedNode.p2pAddress, DUMMY_BANK_A_NAME)
            assertThat(toLimitedNode?.connected).isTrue()
            assertThat(toLimitedNode?.tlsVersion).isEqualTo(TLS_1_2)
            val toDefaultNode = connectToP2PAddress(defaultNode.p2pAddress, DUMMY_BANK_B_NAME)
            assertThat(toDefaultNode?.connected).isTrue()
            assertThat(toDefaultNode?.tlsVersion).isEqualTo(TLS_1_3)

            val (limitedRpc, defaultRpc) = listOf(limitedNode, defaultNode).map {
                CordaRPCClient(it.rpcAddress).start(testUser.username, testUser.password).proxy
            }
            // Each payment makes the paying node open connections to the notary and to the other node.
            limitedRpc.payTo(defaultNode, 1234, defaultNotaryIdentity)
            defaultRpc.payTo(limitedNode, 567, defaultNotaryIdentity)
            assertThat(waitUntil(Duration.ofSeconds(60)) { defaultRpc.cashBalance() == DOLLARS(1234).quantity }).isTrue()
            assertThat(waitUntil(Duration.ofSeconds(60)) { limitedRpc.cashBalance() == DOLLARS(567).quantity }).isTrue()
        }
    }
}
