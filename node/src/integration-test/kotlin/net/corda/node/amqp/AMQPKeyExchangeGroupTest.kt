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
 * Two ends which offer the hybrid group use it, and any other pairing uses a classical group. An end on the OpenSSL engine offers
 * what its list has. An end on the JDK engine takes no list: it offers the hybrid group if the JDK has it, which Java 17 gets with
 * an update, so the tests hold for both. Only an end on the OpenSSL engine can report the group: the JDK engine has no API for it.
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

    private fun offersHybridGroup(openSsl: Boolean, groups: List<String>): Boolean {
        return if (openSsl) HYBRID_KEY_EXCHANGE_GROUP in groups else jdkOffersHybridGroup
    }

    /** What a TLS 1.3 connection uses when the ends on the OpenSSL engine have these lists. */
    private fun expectedGroup(clientGroups: List<String> = HYBRID_AND_CLASSICAL_GROUPS,
                              serverGroups: List<String> = HYBRID_AND_CLASSICAL_GROUPS): String {
        val bothOffer = offersHybridGroup(clientOpenSsl, clientGroups) && offersHybridGroup(serverOpenSsl, serverGroups)
        return if (bothOffer) HYBRID_KEY_EXCHANGE_GROUP else CLASSICAL_KEY_EXCHANGE_GROUP
    }

    /** Each end on the OpenSSL engine reports [group], and each end on the JDK engine reports nothing. */
    private fun assertGroup(exchange: AmqpExchange, group: String) {
        assertThat(exchange.clientEvents.first().tlsKeyExchangeGroup).isEqualTo(if (clientOpenSsl) group else null)
        assertThat(exchange.serverEvents.first().tlsKeyExchangeGroup).isEqualTo(if (serverOpenSsl) group else null)
    }

    @Test(timeout = 300_000)
    fun `two ends which offer the hybrid group use it, any other pairing a classical group`() {
        val exchange = exchange()

        assertThat(exchange.clientEvents.first().tlsVersion).isEqualTo(TLS_1_3)
        assertGroup(exchange, expectedGroup())
    }

    @Test(timeout = 300_000)
    fun `client on the OpenSSL engine whose list has no hybrid group connects with a classical group`() {
        // A client on the JDK engine takes no list: for it this is the first test again.
        assertGroup(exchange(clientGroups = CLASSICAL_GROUPS_ONLY), expectedGroup(clientGroups = CLASSICAL_GROUPS_ONLY))
    }

    @Test(timeout = 300_000)
    fun `server on the OpenSSL engine whose list has no hybrid group is reached with a classical group`() {
        // A server on the JDK engine takes no list: for it this is the first test again.
        assertGroup(exchange(serverGroups = CLASSICAL_GROUPS_ONLY), expectedGroup(serverGroups = CLASSICAL_GROUPS_ONLY))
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
