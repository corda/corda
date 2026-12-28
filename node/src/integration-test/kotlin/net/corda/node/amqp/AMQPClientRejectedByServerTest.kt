package net.corda.node.amqp

import net.corda.core.utilities.NetworkHostAndPort
import net.corda.nodeapi.internal.protonwrapper.netty.AMQPClient
import net.corda.nodeapi.internal.protonwrapper.netty.AMQPServer
import net.corda.nodeapi.internal.protonwrapper.netty.ConnectionChange
import net.corda.nodeapi.internal.protonwrapper.netty.ConnectionResult
import net.corda.nodeapi.internal.protonwrapper.netty.RevocationConfig
import net.corda.testing.core.ALICE_NAME
import net.corda.testing.core.BOB_NAME
import net.corda.testing.driver.internal.incrementalPortAllocation
import org.assertj.core.api.Assertions.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/**
 * An [AMQPClient] whose certificate the server rejects must never report a connection, and must wait as long before it tries that
 * server again as it does with TLS 1.2, where the rejection makes the client's handshake fail.
 *
 * This needs a test of its own because of TLS 1.3: there the client's handshake is complete before the server has checked the client's
 * certificate, so the rejection arrives after the handshake and not as its failure. A client which reported the connection at the
 * end of its handshake would announce a connection about once a second, for as long as the server rejects it.
 *
 * The server rejects the client because it checks revocation in hard-fail mode and the certificates of the test name no CRL.
 *
 * The server sends a certificate alert. Every client records a handshake failure for it, makes one more attempt a second later
 * and then pauses for five minutes, in the same way for both TLS versions and both engines.
 *
 * With Netty 4.1.139 an OpenSSL server sent `internal_error` when the revocation check failed. A JDK client takes that alert for a
 * problem of the server which may pass: it recorded no handshake failure and tried again after one, two, four seconds and so on.
 * With Netty 4.1.142 the OpenSSL server sends `bad_certificate`.
 */
@RunWith(Parameterized::class)
class AMQPClientRejectedByServerTest(private val clientOpenSsl: Boolean,
                                     private val serverOpenSsl: Boolean,
                                     private val tlsVersions: List<String>,
                                     private val expectedTlsVersion: String) {
    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "client uses OpenSSL = {0}, server uses OpenSSL = {1}, TLS versions = {2}")
        fun data(): List<Array<Any>> {
            val engines = listOf(false, true)
            return engines.flatMap { clientOpenSsl ->
                engines.flatMap { serverOpenSsl ->
                    listOf(
                            arrayOf<Any>(clientOpenSsl, serverOpenSsl, TLS_1_3_AND_1_2, TLS_1_3),
                            arrayOf<Any>(clientOpenSsl, serverOpenSsl, TLS_1_2_ONLY, TLS_1_2)
                    )
                }
            }
        }

        // After a handshake failure the third attempt follows five minutes after the second. Without one it would follow two
        // seconds after the second, and the fourth four seconds after the third. A client which believed it had been connected
        // would make an attempt every second.
        private val OBSERVATION_AFTER_SECOND_ATTEMPT: Duration = Duration.ofSeconds(6)
    }

    private val portAllocation = incrementalPortAllocation()

    @Test(timeout = 300_000)
    fun `client which the server rejects never reports a connection and backs off`() {
        val port = portAllocation.nextPort()
        val clientEvents = CopyOnWriteArrayList<ConnectionChange>()
        val serverEvents = CopyOnWriteArrayList<ConnectionChange>()
        val serverConfig = amqpConfiguration(tlsPeer(ALICE_NAME), serverOpenSsl, tlsVersions, revocationMode = RevocationConfig.Mode.HARD_FAIL)
        val clientConfig = amqpConfiguration(tlsPeer(BOB_NAME), clientOpenSsl, tlsVersions, client = true)
        // What the client reported while it ran. Closing the client can cut an attempt short in the middle of its handshake, and
        // the event of such an attempt says nothing about a rejection.
        var attempts = emptyList<ConnectionChange>()
        AMQPServer("localhost", port, serverConfig).use { amqpServer ->
            amqpServer.start()
            amqpServer.onConnection.subscribe { serverEvents += it }
            AMQPClient(listOf(NetworkHostAndPort("localhost", port)), setOf(ALICE_NAME), clientConfig).use { amqpClient ->
                amqpClient.onConnection.subscribe { clientEvents += it }
                amqpClient.start()
                assertThat(waitUntil(Duration.ofSeconds(60)) { clientEvents.size >= 2 })
                        .describedAs("two failed attempts of the client, seen $clientEvents")
                        .isTrue()
                Thread.sleep(OBSERVATION_AFTER_SECOND_ATTEMPT.toMillis())
                assertThat(amqpClient.connected).isFalse()
                attempts = clientEvents.toList()
            }
        }

        assertThat(clientEvents.filter { it.connected }).describedAs("connections reported by the client").isEmpty()
        assertThat(attempts.map { it.connectionResult }).containsOnly(ConnectionResult.HANDSHAKE_FAILURE)
        assertThat(attempts).describedAs("attempts of the client").hasSize(2)
        // The server never had a connection either.
        assertThat(serverEvents.filter { it.connected }).describedAs("connections reported by the server").isEmpty()
        if (expectedTlsVersion == TLS_1_3) {
            // The client did complete a TLS 1.3 handshake, which is what makes the rejection arrive after it.
            assertThat(attempts.map { it.tlsVersion }).containsOnly(TLS_1_3)
        }
    }
}
