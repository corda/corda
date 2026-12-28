package net.corda.nodeapi.internal.protonwrapper.netty

import java.net.InetSocketAddress
import java.security.cert.X509Certificate

/**
 * @property connected `true` when the connection can be used. An [AMQPClient] reports this only when the server has accepted the
 * client's certificate, which in TLS 1.3 is later than the end of the client's own handshake.
 * @property tlsVersion The TLS protocol version the handshake negotiated, for example "TLSv1.3". It is `null` if the connection ended
 * before a handshake had completed.
 * @property tlsCipherSuite The cipher suite the handshake negotiated, or `null` as for [tlsVersion].
 * @property tlsKeyExchangeGroup The key exchange group the handshake negotiated, for example "X25519MLKEM768". It is `null` as for
 * [tlsVersion], and also whenever this end of the connection uses the JDK TLS engine, which cannot tell.
 */
data class ConnectionChange(val remoteAddress: InetSocketAddress,
                            val remoteCert: X509Certificate?,
                            val connected: Boolean,
                            val connectionResult: ConnectionResult,
                            val tlsVersion: String? = null,
                            val tlsCipherSuite: String? = null,
                            val tlsKeyExchangeGroup: String? = null) {
    /**
     * The text of the event in log lines, for example in the status lines of the firewall. What the TLS engine does not report is
     * given as the handshake log lines give it, [UNKNOWN_KEY_EXCHANGE_GROUP] for the named group, and never as "null".
     */
    override fun toString(): String {
        val tls = if (tlsVersion == null) {
            // The connection ended before a handshake had completed, so there is no version, cipher suite or group to give.
            "no TLS handshake completed"
        } else {
            "TLS version: $tlsVersion cipher suite: ${tlsCipherSuite ?: UNKNOWN_TLS_DETAIL} " +
                    "named group: ${tlsKeyExchangeGroup ?: UNKNOWN_KEY_EXCHANGE_GROUP}"
        }
        return "ConnectionChange remoteAddress: $remoteAddress connected state: $connected cert subject: ${remoteCert?.getSubjectX500Principal()} " +
                "result: ${connectionResult} $tls"
    }

    private companion object {
        const val UNKNOWN_TLS_DETAIL = "unknown"
    }
}
