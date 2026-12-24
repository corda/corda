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
 * events, for every pairing of the JDK and the OpenSSL engine.
 *
 * Only an end on the OpenSSL engine can report the group. The JDK engine of Java 17 has no API for it.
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

    private fun exchange(clientTlsVersions: List<String>, serverTlsVersions: List<String>): AmqpExchange {
        val exchange = exchangeMessage(
                amqpConfiguration(client, clientOpenSsl, clientTlsVersions, client = true),
                amqpConfiguration(server, serverOpenSsl, serverTlsVersions),
                ALICE_NAME,
                portAllocation.nextPort()
        )
        assertThat(exchange.clientEvents.first().connected).isTrue()
        assertThat(exchange.serverEvents.first().connected).isTrue()
        assertThat(exchange.messageStatus).isEqualTo(MessageStatus.Acknowledged)
        return exchange
    }

    /** The group which an end on the given engine reports for a connection which used [group]. */
    private fun reported(openSsl: Boolean, group: String): String? = if (openSsl) group else null

    @Test(timeout = 300_000)
    fun `each end on the OpenSSL engine reports the group of a TLS 1_3 connection`() {
        val exchange = exchange(TLS_1_3_AND_1_2, TLS_1_3_AND_1_2)

        assertThat(exchange.clientEvents.first().tlsVersion).isEqualTo(TLS_1_3)
        assertThat(exchange.clientEvents.first().tlsKeyExchangeGroup).isEqualTo(reported(clientOpenSsl, CLASSICAL_KEY_EXCHANGE_GROUP))
        assertThat(exchange.serverEvents.first().tlsKeyExchangeGroup).isEqualTo(reported(serverOpenSsl, CLASSICAL_KEY_EXCHANGE_GROUP))
    }

    @Test(timeout = 300_000)
    fun `each end on the OpenSSL engine reports the group of a TLS 1_2 connection`() {
        val exchange = exchange(TLS_1_2_ONLY, TLS_1_3_AND_1_2)

        assertThat(exchange.clientEvents.first().tlsVersion).isEqualTo(TLS_1_2)
        assertThat(exchange.clientEvents.first().tlsKeyExchangeGroup).isEqualTo(reported(clientOpenSsl, CLASSICAL_KEY_EXCHANGE_GROUP))
        assertThat(exchange.serverEvents.first().tlsKeyExchangeGroup).isEqualTo(reported(serverOpenSsl, CLASSICAL_KEY_EXCHANGE_GROUP))
    }
}
