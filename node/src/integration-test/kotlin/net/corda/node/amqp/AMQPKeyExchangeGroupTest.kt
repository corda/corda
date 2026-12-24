package net.corda.node.amqp

import net.corda.nodeapi.internal.protonwrapper.messages.MessageStatus
import net.corda.nodeapi.internal.protonwrapper.netty.AMQPClient
import net.corda.nodeapi.internal.protonwrapper.netty.AMQPServer
import net.corda.testing.core.ALICE_NAME
import net.corda.testing.core.BOB_NAME
import net.corda.testing.driver.internal.incrementalPortAllocation
import org.assertj.core.api.Assertions.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * The key exchange group of a connection between an [AMQPClient] and an [AMQPServer], as each end reports it in its connection
 * events, for every pairing of the JDK and the OpenSSL engine. This is the connection between the bridge of one node and the P2P
 * endpoint of another.
 *
 * Two ends on the OpenSSL engine use the hybrid group. The JDK engine of Java 17 does not have that group, so a connection with a JDK
 * end uses a classical group, and only the end on the OpenSSL engine can report which: the JDK engine has no API for it.
 */
@RunWith(Parameterized::class)
class AMQPKeyExchangeGroupTest(private val clientOpenSsl: Boolean, private val serverOpenSsl: Boolean) {
    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "client uses OpenSSL = {0}, server uses OpenSSL = {1}")
        fun data(): List<Array<Boolean>> = listOf(arrayOf(false, false), arrayOf(false, true), arrayOf(true, false), arrayOf(true, true))
    }

    private val portAllocation = incrementalPortAllocation()
    private val server = tlsPeer(ALICE_NAME)
    private val client = tlsPeer(BOB_NAME)

    private fun exchange(clientTlsVersions: List<String> = TLS_1_3_AND_1_2,
                         serverTlsVersions: List<String> = TLS_1_3_AND_1_2,
                         clientGroups: List<String> = HYBRID_AND_CLASSICAL_GROUPS,
                         serverGroups: List<String> = HYBRID_AND_CLASSICAL_GROUPS): AmqpExchange {
        val exchange = exchangeMessage(
                amqpConfiguration(client, clientOpenSsl, clientTlsVersions, client = true, keyExchangeGroups = clientGroups),
                amqpConfiguration(server, serverOpenSsl, serverTlsVersions, keyExchangeGroups = serverGroups),
                ALICE_NAME,
                portAllocation.nextPort()
        )
        assertThat(exchange.clientEvents.first().connected).isTrue()
        assertThat(exchange.serverEvents.first().connected).isTrue()
        assertThat(exchange.messageStatus).isEqualTo(MessageStatus.Acknowledged)
        return exchange
    }

    /** Each end on the OpenSSL engine reports [group], and each end on the JDK engine reports nothing. */
    private fun assertGroup(exchange: AmqpExchange, group: String) {
        assertThat(exchange.clientEvents.first().tlsKeyExchangeGroup).isEqualTo(if (clientOpenSsl) group else null)
        assertThat(exchange.serverEvents.first().tlsKeyExchangeGroup).isEqualTo(if (serverOpenSsl) group else null)
    }

    @Test(timeout = 300_000)
    fun `two ends on the OpenSSL engine use the hybrid group, any other pairing a classical group`() {
        val exchange = exchange()

        assertThat(exchange.clientEvents.first().tlsVersion).isEqualTo(TLS_1_3)
        assertGroup(exchange, if (clientOpenSsl && serverOpenSsl) HYBRID_KEY_EXCHANGE_GROUP else CLASSICAL_KEY_EXCHANGE_GROUP)
    }

    @Test(timeout = 300_000)
    fun `client without the hybrid group connects with a classical group`() {
        assertGroup(exchange(clientGroups = CLASSICAL_GROUPS_ONLY), CLASSICAL_KEY_EXCHANGE_GROUP)
    }

    @Test(timeout = 300_000)
    fun `server without the hybrid group is reached with a classical group`() {
        assertGroup(exchange(serverGroups = CLASSICAL_GROUPS_ONLY), CLASSICAL_KEY_EXCHANGE_GROUP)
    }

    @Test(timeout = 300_000)
    fun `client which is limited to TLS 1_2 connects with a classical group`() {
        val exchange = exchange(clientTlsVersions = TLS_1_2_ONLY)

        assertThat(exchange.clientEvents.first().tlsVersion).isEqualTo(TLS_1_2)
        assertGroup(exchange, CLASSICAL_KEY_EXCHANGE_GROUP)
    }

    @Test(timeout = 300_000)
    fun `server which is limited to TLS 1_2 is reached with a classical group`() {
        val exchange = exchange(serverTlsVersions = TLS_1_2_ONLY)

        assertThat(exchange.clientEvents.first().tlsVersion).isEqualTo(TLS_1_2)
        assertGroup(exchange, CLASSICAL_KEY_EXCHANGE_GROUP)
    }
}
