package net.corda.node.amqp

import net.corda.core.crypto.Crypto
import net.corda.nodeapi.internal.protonwrapper.messages.MessageStatus
import net.corda.nodeapi.internal.protonwrapper.netty.AMQPClient
import net.corda.nodeapi.internal.protonwrapper.netty.AMQPServer
import net.corda.nodeapi.internal.protonwrapper.netty.ConnectionResult
import net.corda.testing.core.ALICE_NAME
import net.corda.testing.core.BOB_NAME
import net.corda.testing.driver.internal.incrementalPortAllocation
import org.assertj.core.api.Assertions.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * The TLS version which an [AMQPClient] and an [AMQPServer] negotiate, for every pairing of the JDK and the OpenSSL engine. This is
 * the connection between the bridge of one node and the P2P endpoint of another.
 *
 * A peer which is limited to TLS 1.2 stands for a node of a release without TLS 1.3 as well as for a node which has been limited by
 * its configuration: nodes of both kinds must stay reachable, whichever end makes the connection.
 */
@RunWith(Parameterized::class)
class AMQPTlsVersionTest(private val clientOpenSsl: Boolean, private val serverOpenSsl: Boolean) {
    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "client uses OpenSSL = {0}, server uses OpenSSL = {1}")
        fun data(): List<Array<Boolean>> = listOf(arrayOf(false, false), arrayOf(false, true), arrayOf(true, false), arrayOf(true, true))
    }

    private val portAllocation = incrementalPortAllocation()
    private val server = tlsPeer(ALICE_NAME)
    private val client = tlsPeer(BOB_NAME)

    private fun exchange(clientTlsVersions: List<String>,
                         serverTlsVersions: List<String>,
                         client: TlsPeer = this.client,
                         server: TlsPeer = this.server): AmqpExchange {
        return exchangeMessage(
                amqpConfiguration(client, clientOpenSsl, clientTlsVersions, client = true),
                amqpConfiguration(server, serverOpenSsl, serverTlsVersions),
                ALICE_NAME,
                portAllocation.nextPort()
        )
    }

    private fun assertConnectedWith(exchange: AmqpExchange, expectedTlsVersion: String) {
        for (events in listOf(exchange.clientEvents, exchange.serverEvents)) {
            val first = events.first()
            assertThat(first.connected).isTrue()
            assertThat(first.connectionResult).isEqualTo(ConnectionResult.NO_ERROR)
            assertThat(first.tlsVersion).isEqualTo(expectedTlsVersion)
        }
        assertThat(exchange.clientEvents.first().tlsCipherSuite).isEqualTo(exchange.serverEvents.first().tlsCipherSuite)
        assertThat(exchange.messageStatus).isEqualTo(MessageStatus.Acknowledged)
    }

    @Test(timeout = 300_000)
    fun `TLS 1_3 is negotiated when both ends allow it`() {
        val exchange = exchange(TLS_1_3_AND_1_2, TLS_1_3_AND_1_2)
        assertConnectedWith(exchange, TLS_1_3)
        val suite = exchange.clientEvents.first().tlsCipherSuite
        when {
            // The JDK honours Corda's list and its order.
            !clientOpenSsl && !serverOpenSsl -> assertThat(suite).isEqualTo("TLS_AES_256_GCM_SHA384")
            // One JDK end keeps the choice within Corda's list.
            !clientOpenSsl || !serverOpenSsl -> assertThat(suite).isIn(CORDA_TLS_1_3_SUITES)
            // Between two BoringSSL ends nothing enforces Corda's list.
            else -> assertThat(suite).isIn(BORINGSSL_TLS_1_3_SUITES)
        }
    }

    /**
     * TLS 1.3 allows an RSA key to sign the handshake with RSASSA-PSS only, where TLS 1.2 also allows PKCS#1 v1.5. Both engines can
     * do that with a key they hold themselves.
     */
    @Test(timeout = 300_000)
    fun `TLS 1_3 is negotiated between peers with RSA keys`() {
        val exchange = exchange(
                TLS_1_3_AND_1_2,
                TLS_1_3_AND_1_2,
                client = tlsPeer(BOB_NAME, Crypto.RSA_SHA256),
                server = tlsPeer(ALICE_NAME, Crypto.RSA_SHA256)
        )
        assertConnectedWith(exchange, TLS_1_3)
    }

    @Test(timeout = 300_000)
    fun `TLS 1_2 is negotiated when the client is limited to it`() {
        assertConnectedWith(exchange(TLS_1_2_ONLY, TLS_1_3_AND_1_2), TLS_1_2)
    }

    @Test(timeout = 300_000)
    fun `TLS 1_2 is negotiated when the server is limited to it`() {
        assertConnectedWith(exchange(TLS_1_3_AND_1_2, TLS_1_2_ONLY), TLS_1_2)
    }

    @Test(timeout = 300_000)
    fun `TLS 1_2 is negotiated when both ends are limited to it`() {
        val exchange = exchange(TLS_1_2_ONLY, TLS_1_2_ONLY)
        assertConnectedWith(exchange, TLS_1_2)
        // The suite of releases without TLS 1.3, for the EC keys of the test.
        assertThat(exchange.clientEvents.first().tlsCipherSuite).isEqualTo("TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256")
    }
}
