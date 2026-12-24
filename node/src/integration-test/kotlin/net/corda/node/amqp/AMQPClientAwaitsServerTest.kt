package net.corda.node.amqp

import net.corda.core.crypto.newSecureRandom
import net.corda.core.utilities.NetworkHostAndPort
import net.corda.nodeapi.internal.ArtemisTcpTransport
import net.corda.nodeapi.internal.protonwrapper.netty.AMQPClient
import net.corda.nodeapi.internal.protonwrapper.netty.ConnectionChange
import net.corda.nodeapi.internal.protonwrapper.netty.ConnectionResult
import net.corda.nodeapi.internal.protonwrapper.netty.keyManagerFactory
import net.corda.nodeapi.internal.protonwrapper.netty.trustManagerFactory
import net.corda.testing.core.ALICE_NAME
import net.corda.testing.core.BOB_NAME
import org.assertj.core.api.Assertions.assertThat
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/**
 * With TLS 1.3 an [AMQPClient] reports a connection when the server has answered, not when its own handshake is complete. These
 * tests use a server which accepts the client's certificate and completes the handshake, and then does not speak AMQP.
 */
@RunWith(Parameterized::class)
class AMQPClientAwaitsServerTest(private val clientOpenSsl: Boolean) {
    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "client uses OpenSSL = {0}")
        fun data(): List<Array<Boolean>> = listOf(arrayOf(false), arrayOf(true))

        private val CLIENT_HANDSHAKE_TIMEOUT: Duration = Duration.ofSeconds(3)
    }

    private val server = tlsPeer(ALICE_NAME)
    private val client = tlsPeer(BOB_NAME)
    private val serverSocket: SSLServerSocket = run {
        val context = SSLContext.getInstance("TLS")
        context.init(keyManagerFactory(server.keyStore).keyManagers, trustManagerFactory(server.trustStore).trustManagers, newSecureRandom())
        (context.serverSocketFactory.createServerSocket(0, 10, InetAddress.getLoopbackAddress()) as SSLServerSocket).apply {
            sslParameters = SSLParameters(ArtemisTcpTransport.CIPHER_SUITES.toTypedArray(), arrayOf(TLS_1_3)).apply { needClientAuth = true }
        }
    }
    private val handshakesCompleted = CopyOnWriteArrayList<String>()
    private val releaseServer = CountDownLatch(1)

    @After
    fun cleanUp() {
        releaseServer.countDown()
        serverSocket.close()
    }

    /** Accepts connections, completes the TLS handshake and then leaves [afterHandshake] to deal with the connection. */
    private fun serve(afterHandshake: (SSLSocket) -> Unit) {
        thread(isDaemon = true) {
            while (!serverSocket.isClosed) {
                try {
                    (serverSocket.accept() as SSLSocket).use { socket ->
                        socket.startHandshake()
                        handshakesCompleted += socket.session.protocol
                        afterHandshake(socket)
                    }
                } catch (e: Exception) {
                    // The client or the test closed the connection.
                }
            }
        }
    }

    private fun startClient(clientEvents: MutableList<ConnectionChange>): AMQPClient {
        val clientConfig = amqpConfiguration(client, clientOpenSsl, TLS_1_3_AND_1_2, client = true, handshakeTimeout = CLIENT_HANDSHAKE_TIMEOUT)
        val amqpClient = AMQPClient(listOf(NetworkHostAndPort("localhost", serverSocket.localPort)), setOf(ALICE_NAME), clientConfig)
        amqpClient.onConnection.subscribe { clientEvents += it }
        amqpClient.start()
        return amqpClient
    }

    @Test(timeout = 300_000)
    fun `client gives up on a server which completes the handshake and then stays silent`() {
        // The server keeps the connection open and reads, without ever writing.
        serve { socket ->
            socket.soTimeout = 100
            while (releaseServer.count > 0) {
                try {
                    if (socket.inputStream.read() == -1) break
                } catch (e: SocketTimeoutException) {
                    // Nothing to read yet.
                }
            }
        }
        val clientEvents = CopyOnWriteArrayList<ConnectionChange>()
        startClient(clientEvents).use { amqpClient ->
            assertThat(waitUntil(Duration.ofSeconds(30)) { handshakesCompleted.isNotEmpty() }).isTrue()
            // The handshake is complete on both ends, and the client still does not call that a connection.
            Thread.sleep(CLIENT_HANDSHAKE_TIMEOUT.toMillis() / 2)
            assertThat(clientEvents).isEmpty()
            assertThat(amqpClient.connected).isFalse()
            // It closes the connection when the server has not answered within the handshake timeout.
            assertThat(waitUntil(CLIENT_HANDSHAKE_TIMEOUT.multipliedBy(5)) { clientEvents.isNotEmpty() }).isTrue()
        }
        assertThat(handshakesCompleted.first()).isEqualTo(TLS_1_3)
        assertThat(clientEvents.filter { it.connected }).isEmpty()
        // A timeout is not a rejection: the client tries again with its usual, shorter delays.
        assertThat(clientEvents.first().connectionResult).isEqualTo(ConnectionResult.NO_ERROR)
        assertThat(clientEvents.first().tlsVersion).isEqualTo(TLS_1_3)
    }

    @Test(timeout = 300_000)
    fun `client does not report a connection to a server which completes the handshake and then closes the connection`() {
        serve { /* Returning closes the socket. */ }
        val clientEvents = CopyOnWriteArrayList<ConnectionChange>()
        startClient(clientEvents).use {
            // Attempts follow one, two and four seconds after the previous one.
            assertThat(waitUntil(Duration.ofSeconds(30)) { clientEvents.size >= 3 }).isTrue()
        }
        assertThat(handshakesCompleted).containsOnly(TLS_1_3)
        assertThat(clientEvents.filter { it.connected }).isEmpty()
        assertThat(clientEvents.map { it.connectionResult }).containsOnly(ConnectionResult.NO_ERROR)
    }
}
