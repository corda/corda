package net.corda.node.amqp

import io.netty.buffer.ByteBuf
import io.netty.buffer.ByteBufUtil
import io.netty.buffer.Unpooled
import io.netty.buffer.UnpooledByteBufAllocator
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.embedded.EmbeddedChannel
import io.netty.handler.ssl.ClientAuth
import io.netty.handler.ssl.SslContextBuilder
import io.netty.handler.ssl.SslHandler
import io.netty.handler.ssl.SslHandshakeCompletionEvent
import io.netty.handler.ssl.SslProvider
import io.netty.util.concurrent.ImmediateExecutor
import net.corda.nodeapi.internal.ArtemisTcpTransport
import net.corda.nodeapi.internal.protonwrapper.netty.ServerFirstMessageRefusal
import net.corda.nodeapi.internal.protonwrapper.netty.keyExchangeGroups
import net.corda.testing.core.ALICE_NAME
import net.corda.testing.core.BOB_NAME
import org.assertj.core.api.Assertions.assertThat
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.TrustManagerFactory

/**
 * What Netty's `SslHandler` sends for an OpenSSL server which refuses a ClientHello because the client offers no key exchange group
 * the server allows. BoringSSL answers that with the alert `handshake_failure`.
 *
 * This is mostly a test of Netty, not of Corda. It is here because Corda depends on what it shows: a client which gets the alert
 * records a refusal and waits before it tries again, where a client which only sees the connection close tries again up to once a
 * minute, for ever. Netty 4.1.139 and earlier lost the alert when the tasks of the handshake ran on an executor of their own, as
 * they do everywhere in Corda because they may block. Netty 4.1.140 sends it.
 *
 * The test also checks that [ServerFirstMessageRefusal] sees the refusal in both cases.
 */
class NettyOpenSslRefusalAlertTest {
    private companion object {
        const val FATAL_HANDSHAKE_FAILURE_ALERT = "15030300020228"
    }

    private val server = tlsPeer(ALICE_NAME)
    private val client = tlsPeer(BOB_NAME)

    private fun keyManagerFactory(peer: TlsPeer) = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
        init(peer.keyStore.value.internal, peer.keyStore.entryPassword.toCharArray())
    }

    private fun trustManagerFactory(peer: TlsPeer) = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
        init(peer.trustStore.value.internal)
    }

    /**
     * The ClientHello of a client without the hybrid group. An OpenSSL engine writes it, because its list of groups can be set:
     * whether a JDK engine has the group depends on the JDK which runs the test.
     */
    private fun clientHello(): ByteArray {
        val context = SslContextBuilder.forClient()
                .sslProvider(SslProvider.OPENSSL)
                .keyManager(keyManagerFactory(client))
                .trustManager(trustManagerFactory(client))
                .protocols(ArtemisTcpTransport.TLS_VERSIONS)
                .keyExchangeGroups(CLASSICAL_GROUPS_ONLY)
                .build()
        val engine = context.newEngine(UnpooledByteBufAllocator.DEFAULT, "localhost", 0)
        val hello = ByteBuffer.allocate(engine.session.packetBufferSize)
        engine.wrap(ByteBuffer.allocate(0), hello)
        hello.flip()
        return ByteArray(hello.remaining()).also { hello.get(it) }
    }

    /** What the server wrote to the channel, in hexadecimal, and whether [ServerFirstMessageRefusal] took it for a refusal. */
    private data class Answer(val written: String, val refusalSeen: Boolean)

    /** Gives the ClientHello to an OpenSSL server which requires the hybrid group. */
    private fun answerOfServer(taskExecutor: Executor): Answer {
        val context = SslContextBuilder.forServer(keyManagerFactory(server))
                .sslProvider(SslProvider.OPENSSL)
                .trustManager(trustManagerFactory(server))
                .clientAuth(ClientAuth.REQUIRE)
                .ciphers(ArtemisTcpTransport.CIPHER_SUITES)
                .protocols(ArtemisTcpTransport.TLS_VERSIONS)
                .keyExchangeGroups(HYBRID_GROUP_ONLY)
                .build()
        val engine = context.newEngine(UnpooledByteBufAllocator.DEFAULT).apply { useClientMode = false }
        var failure: Throwable? = null
        var refusalSeen = false
        val handlerOfCorda = object : ChannelInboundHandlerAdapter() {
            override fun userEventTriggered(ctx: ChannelHandlerContext, evt: Any) {
                if (evt is SslHandshakeCompletionEvent && !evt.isSuccess) {
                    failure = evt.cause()
                    refusalSeen = ServerFirstMessageRefusal.seen(ctx.pipeline(), evt.cause())
                    ctx.close()
                }
            }

            @Deprecated("Deprecated in Java")
            override fun exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable) {
                ctx.close()
            }
        }
        val sslHandler = SslHandler(engine, false, taskExecutor)
        val channel = EmbeddedChannel(ServerFirstMessageRefusal(), sslHandler, handlerOfCorda)
        try {
            runCatching { channel.writeInbound(Unpooled.wrappedBuffer(clientHello())) }
            assertThat(waitUntil(java.time.Duration.ofSeconds(30)) { channel.runPendingTasks(); failure != null }).isTrue()
            assertThat(failure!!.message).contains("NO_SHARED_GROUP")
            val written = StringBuilder()
            while (true) {
                val buffer = channel.readOutbound<ByteBuf>() ?: break
                written.append(ByteBufUtil.hexDump(buffer))
                buffer.release()
            }
            return Answer(written.toString(), refusalSeen)
        } finally {
            runCatching { channel.finishAndReleaseAll() }
        }
    }

    @Test(timeout = 300_000)
    fun `Netty sends the alert when the tasks of the handshake run on the event loop`() {
        assertThat(answerOfServer(ImmediateExecutor.INSTANCE)).isEqualTo(Answer(FATAL_HANDSHAKE_FAILURE_ALERT, refusalSeen = true))
    }

    @Test(timeout = 300_000)
    fun `Netty sends the alert when the tasks of the handshake run on an executor of their own`() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            assertThat(answerOfServer(executor)).isEqualTo(Answer(FATAL_HANDSHAKE_FAILURE_ALERT, refusalSeen = true))
        } finally {
            executor.shutdown()
        }
    }
}
