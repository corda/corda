package net.corda.node.amqp

import net.corda.core.utilities.NetworkHostAndPort
import net.corda.nodeapi.internal.protonwrapper.messages.MessageStatus
import net.corda.nodeapi.internal.protonwrapper.netty.AMQPClient
import net.corda.nodeapi.internal.protonwrapper.netty.AMQPConfiguration
import net.corda.nodeapi.internal.protonwrapper.netty.AMQPServer
import net.corda.nodeapi.internal.protonwrapper.netty.ConnectionChange
import net.corda.nodeapi.internal.protonwrapper.netty.ConnectionResult
import net.corda.testing.core.ALICE_NAME
import net.corda.testing.core.BOB_NAME
import net.corda.testing.driver.internal.incrementalPortAllocation
import org.assertj.core.api.Assertions.assertThat
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/**
 * An [AMQPClient] or [AMQPServer] which requires the hybrid key exchange group, as the bridges and the P2P endpoint of a node with
 * `requireHybridKeyExchange` do: it lists that group and no other.
 *
 * A peer on the JDK engine offers the group only if its JDK has it, which Java 17 gets with an update. The tests with such a peer
 * come in pairs, one for each kind of JDK, and the one which does not fit the JDK of the test run is skipped.
 *
 * A peer which does not offer the group must be refused, and must take the refusal for what it is. A client which is refused
 * records a handshake failure, makes one more attempt a second later and then pauses for five minutes, as it does when the server
 * rejects its certificate. A client which only saw the connection close would try again after one, two, four seconds and so on,
 * and once a minute for ever.
 */
class AMQPRequireHybridKeyExchangeTest {
    private companion object {
        // After a handshake failure the third attempt would follow five minutes after the second. Without one it follows two
        // seconds after the second, and the fourth four seconds after the third.
        val OBSERVATION_AFTER_SECOND_ATTEMPT: Duration = Duration.ofSeconds(6)
    }

    private val portAllocation = incrementalPortAllocation()

    private fun server(openSsl: Boolean, groups: List<String>, versions: List<String> = TLS_1_3_AND_1_2): AMQPConfiguration {
        return amqpConfiguration(tlsPeer(ALICE_NAME), openSsl, versions, keyExchangeGroups = groups)
    }

    private fun client(openSsl: Boolean, groups: List<String>, versions: List<String> = TLS_1_3_AND_1_2): AMQPConfiguration {
        return amqpConfiguration(tlsPeer(BOB_NAME), openSsl, versions, client = true, keyExchangeGroups = groups)
    }

    /** Lets the client try to connect for as long as it takes to tell the two ways of backing off apart. */
    private fun assertRefused(serverConfig: AMQPConfiguration, clientConfig: AMQPConfiguration) {
        val port = portAllocation.nextPort()
        val clientEvents = CopyOnWriteArrayList<ConnectionChange>()
        val serverEvents = CopyOnWriteArrayList<ConnectionChange>()
        AMQPServer("localhost", port, serverConfig).use { amqpServer ->
            amqpServer.start()
            amqpServer.onConnection.subscribe { serverEvents += it }
            AMQPClient(listOf(NetworkHostAndPort("localhost", port)), setOf(ALICE_NAME), clientConfig).use { amqpClient ->
                amqpClient.onConnection.subscribe { clientEvents += it }
                amqpClient.start()
                assertThat(waitUntil(Duration.ofSeconds(30)) { clientEvents.size >= 2 }).isTrue()
                waitUntil(OBSERVATION_AFTER_SECOND_ATTEMPT) { clientEvents.size > 2 }
            }
        }
        assertThat(clientEvents.map { it.connected }).containsOnly(false)
        assertThat(clientEvents.map { it.connectionResult }).containsOnly(ConnectionResult.HANDSHAKE_FAILURE)
        assertThat(clientEvents).hasSize(2)
        assertThat(serverEvents.map { it.connected }).containsOnly(false)
    }

    private fun assertConnectedWithHybridGroup(serverConfig: AMQPConfiguration, clientConfig: AMQPConfiguration) {
        val exchange = exchangeMessage(clientConfig, serverConfig, ALICE_NAME, portAllocation.nextPort())
        assertThat(exchange.clientEvents.first().connected).isTrue()
        // Only an end on the OpenSSL engine can report the group.
        assertThat(exchange.clientEvents.first().tlsKeyExchangeGroup).isEqualTo(if (clientConfig.useOpenSsl) HYBRID_KEY_EXCHANGE_GROUP else null)
        assertThat(exchange.serverEvents.first().tlsKeyExchangeGroup).isEqualTo(if (serverConfig.useOpenSsl) HYBRID_KEY_EXCHANGE_GROUP else null)
        assertThat(exchange.messageStatus).isEqualTo(MessageStatus.Acknowledged)
    }

    @Test(timeout = 300_000)
    fun `server which requires the hybrid group accepts a client which offers it`() {
        assertConnectedWithHybridGroup(server(openSsl = true, groups = HYBRID_GROUP_ONLY), client(openSsl = true, groups = HYBRID_AND_CLASSICAL_GROUPS))
    }

    @Test(timeout = 300_000)
    fun `client which requires the hybrid group connects to a server which offers it`() {
        assertConnectedWithHybridGroup(server(openSsl = true, groups = HYBRID_AND_CLASSICAL_GROUPS), client(openSsl = true, groups = HYBRID_GROUP_ONLY))
    }

    @Test(timeout = 300_000)
    fun `two ends which require the hybrid group connect`() {
        assertConnectedWithHybridGroup(server(openSsl = true, groups = HYBRID_GROUP_ONLY), client(openSsl = true, groups = HYBRID_GROUP_ONLY))
    }

    @Test(timeout = 300_000)
    fun `server which requires the hybrid group refuses a client on the JDK engine of a JDK without that group`() {
        assumeFalse("The JDK which runs the test has the hybrid group", jdkOffersHybridGroup)
        assertRefused(server(openSsl = true, groups = HYBRID_GROUP_ONLY), client(openSsl = false, groups = HYBRID_AND_CLASSICAL_GROUPS))
    }

    @Test(timeout = 300_000)
    fun `server which requires the hybrid group accepts a client on the JDK engine of a JDK with that group`() {
        assumeTrue("The JDK which runs the test does not have the hybrid group", jdkOffersHybridGroup)
        assertConnectedWithHybridGroup(server(openSsl = true, groups = HYBRID_GROUP_ONLY), client(openSsl = false, groups = HYBRID_AND_CLASSICAL_GROUPS))
    }

    @Test(timeout = 300_000)
    fun `server which requires the hybrid group refuses a client on the OpenSSL engine without that group`() {
        assertRefused(server(openSsl = true, groups = HYBRID_GROUP_ONLY), client(openSsl = true, groups = CLASSICAL_GROUPS_ONLY))
    }

    @Test(timeout = 300_000)
    fun `server which requires the hybrid group refuses a client which is limited to TLS 1_2`() {
        assertRefused(server(openSsl = true, groups = HYBRID_GROUP_ONLY), client(openSsl = false, groups = HYBRID_AND_CLASSICAL_GROUPS, versions = TLS_1_2_ONLY))
        assertRefused(server(openSsl = true, groups = HYBRID_GROUP_ONLY), client(openSsl = true, groups = HYBRID_AND_CLASSICAL_GROUPS, versions = TLS_1_2_ONLY))
    }

    @Test(timeout = 300_000)
    fun `client which requires the hybrid group gives up on a server on the JDK engine of a JDK without that group`() {
        assumeFalse("The JDK which runs the test has the hybrid group", jdkOffersHybridGroup)
        assertRefused(server(openSsl = false, groups = HYBRID_AND_CLASSICAL_GROUPS), client(openSsl = true, groups = HYBRID_GROUP_ONLY))
    }

    @Test(timeout = 300_000)
    fun `client which requires the hybrid group connects to a server on the JDK engine of a JDK with that group`() {
        assumeTrue("The JDK which runs the test does not have the hybrid group", jdkOffersHybridGroup)
        assertConnectedWithHybridGroup(server(openSsl = false, groups = HYBRID_AND_CLASSICAL_GROUPS), client(openSsl = true, groups = HYBRID_GROUP_ONLY))
    }

    @Test(timeout = 300_000)
    fun `client which requires the hybrid group gives up on a server on the OpenSSL engine without that group`() {
        assertRefused(server(openSsl = true, groups = CLASSICAL_GROUPS_ONLY), client(openSsl = true, groups = HYBRID_GROUP_ONLY))
    }

    @Test(timeout = 300_000)
    fun `client which requires the hybrid group gives up on a server which is limited to TLS 1_2`() {
        assertRefused(server(openSsl = false, groups = HYBRID_AND_CLASSICAL_GROUPS, versions = TLS_1_2_ONLY), client(openSsl = true, groups = HYBRID_GROUP_ONLY))
        assertRefused(server(openSsl = true, groups = HYBRID_AND_CLASSICAL_GROUPS, versions = TLS_1_2_ONLY), client(openSsl = true, groups = HYBRID_GROUP_ONLY))
    }
}
