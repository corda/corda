package net.corda.nodeapi.internal.protonwrapper.netty

import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import io.netty.handler.ssl.SslHandshakeTimeoutException
import org.assertj.core.api.Assertions.assertThat
import org.junit.After
import org.junit.Test
import java.nio.channels.ClosedChannelException
import javax.net.ssl.SSLHandshakeException

class ServerFirstMessageRefusalTest {
    private companion object {
        // Record type alert, legacy record version TLS 1.2, length 2: level fatal, description handshake_failure.
        val ALERT = byteArrayOf(21, 3, 3, 0, 2, 2, 40)
        // The first bytes of a record of the handshake protocol, as a ServerHello is.
        val HANDSHAKE_RECORD = byteArrayOf(22, 3, 3, 0, 1, 2)
        val TLS_ERROR = SSLHandshakeException("NO_SHARED_GROUP")
    }

    private val channel = EmbeddedChannel(ServerFirstMessageRefusal())

    @After
    fun tearDown() {
        channel.finishAndReleaseAll()
    }

    private fun serverWrites(vararg records: ByteArray) {
        records.forEach { channel.writeOutbound(Unpooled.wrappedBuffer(it)) }
    }

    private fun refusalSeen(cause: Throwable = TLS_ERROR) = ServerFirstMessageRefusal.seen(channel.pipeline(), cause)

    @Test(timeout = 300_000)
    fun `a server which has written nothing has refused the first message`() {
        assertThat(refusalSeen()).isTrue()
    }

    @Test(timeout = 300_000)
    fun `a server which has written an alert alone has refused the first message`() {
        serverWrites(ALERT)
        assertThat(refusalSeen()).isTrue()
    }

    @Test(timeout = 300_000)
    fun `an empty buffer says nothing`() {
        channel.writeOutbound(Unpooled.EMPTY_BUFFER)
        assertThat(refusalSeen()).isTrue()
    }

    @Test(timeout = 300_000)
    fun `a server which has answered has not refused the first message`() {
        serverWrites(HANDSHAKE_RECORD)
        assertThat(refusalSeen()).isFalse()
    }

    @Test(timeout = 300_000)
    fun `an alert after the answer of the server is not a refusal of the first message`() {
        serverWrites(HANDSHAKE_RECORD, ALERT)
        assertThat(refusalSeen()).isFalse()
    }

    @Test(timeout = 300_000)
    fun `a client which is gone or late has not been refused`() {
        assertThat(refusalSeen(ClosedChannelException())).isFalse()
        assertThat(refusalSeen(SslHandshakeTimeoutException("handshake timed out"))).isFalse()
    }

    @Test(timeout = 300_000)
    fun `the handler passes on what the server writes`() {
        serverWrites(ALERT)
        val written = channel.readOutbound<ByteBuf>()
        try {
            assertThat(ByteArray(written.readableBytes()).also { written.readBytes(it) }).isEqualTo(ALERT)
        } finally {
            written.release()
        }
    }

    @Test(timeout = 300_000)
    fun `a pipeline without the handler reports no refusal`() {
        val plain = EmbeddedChannel()
        try {
            assertThat(ServerFirstMessageRefusal.seen(plain.pipeline(), TLS_ERROR)).isFalse()
        } finally {
            plain.finishAndReleaseAll()
        }
    }
}
