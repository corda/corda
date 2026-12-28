package net.corda.nodeapi.internal.protonwrapper.netty

import io.netty.buffer.ByteBuf
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelOutboundHandlerAdapter
import io.netty.channel.ChannelPipeline
import io.netty.channel.ChannelPromise
import io.netty.handler.ssl.SslHandshakeTimeoutException
import javax.net.ssl.SSLHandshakeException

/**
 * Stands between the channel and the `SslHandler` of a TLS server, and tells whether the server has refused the first message of a
 * client, the ClientHello. A server refuses it when, for example, the client offers no key exchange group or no cipher suite which
 * the server allows.
 *
 * A server which goes on with a handshake answers the ClientHello with a record of the handshake protocol, its ServerHello. A server
 * which refuses the ClientHello writes nothing but an alert. So the first message has been refused when the handshake fails with a
 * TLS error and the server has written no record other than alerts.
 *
 * The handler only watches. It serves the log lines which tell an operator that it is 'requireHybridKeyExchange' which has kept a
 * peer out, and is only needed in the pipeline of a server which requires the hybrid group.
 */
class ServerFirstMessageRefusal : ChannelOutboundHandlerAdapter() {
    companion object {
        const val NAME = "serverFirstMessageRefusal"

        // The content type of a TLS record which carries an alert.
        private const val ALERT_RECORD = 21

        /**
         * To be called on the event loop of the channel when the TLS handshake of the server has failed with [cause].
         *
         * @return `true` if the server has refused the first message of the client. `false` as well if the pipeline has no
         * [ServerFirstMessageRefusal].
         */
        fun seen(pipeline: ChannelPipeline, cause: Throwable): Boolean {
            // A client which is gone, or which has sent nothing in time, has not been refused.
            if (cause !is SSLHandshakeException || cause is SslHandshakeTimeoutException) return false
            return pipeline.get(ServerFirstMessageRefusal::class.java)?.let { !it.serverHasAnswered } ?: false
        }
    }

    private var serverHasAnswered = false

    override fun write(ctx: ChannelHandlerContext, msg: Any, promise: ChannelPromise) {
        // An empty buffer says nothing. Anything which is not an alert means that the server has gone on with the handshake.
        if (msg !is ByteBuf) {
            serverHasAnswered = true
        } else if (msg.isReadable && msg.getUnsignedByte(msg.readerIndex()).toInt() != ALERT_RECORD) {
            serverHasAnswered = true
        }
        ctx.write(msg, promise)
    }
}
