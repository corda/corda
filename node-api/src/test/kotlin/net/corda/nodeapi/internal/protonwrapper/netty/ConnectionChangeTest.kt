package net.corda.nodeapi.internal.protonwrapper.netty

import org.assertj.core.api.Assertions.assertThat
import org.junit.Test
import java.net.InetSocketAddress

/**
 * The text of a connection event, which the firewall writes into its log when the link between bridge and float changes. It must
 * say what the handshake log lines say, and never print "null" for something the TLS engine does not report.
 */
class ConnectionChangeTest {
    private val address = InetSocketAddress.createUnresolved("localhost", 10005)

    private fun event(connected: Boolean = true,
                      result: ConnectionResult = ConnectionResult.NO_ERROR,
                      tlsVersion: String? = "TLSv1.3",
                      tlsCipherSuite: String? = "TLS_AES_256_GCM_SHA384",
                      tlsKeyExchangeGroup: String? = null): ConnectionChange {
        return ConnectionChange(address, null, connected, result, tlsVersion, tlsCipherSuite, tlsKeyExchangeGroup)
    }

    /** Everything after the result, which is where the TLS details are. */
    private fun ConnectionChange.tlsText(): String = toString().substringAfter("result: $connectionResult ")

    @Test(timeout = 300_000)
    fun `named group which the JDK TLS engine does not report is unknown, as in the handshake log lines`() {
        val text = event(tlsKeyExchangeGroup = null).tlsText()
        assertThat(text).isEqualTo("TLS version: TLSv1.3 cipher suite: TLS_AES_256_GCM_SHA384 named group: unknown")
        assertThat(text).endsWith("named group: $UNKNOWN_KEY_EXCHANGE_GROUP")
    }

    @Test(timeout = 300_000)
    fun `named group which the OpenSSL engine reports is given`() {
        assertThat(event(tlsKeyExchangeGroup = "X25519MLKEM768").tlsText())
                .isEqualTo("TLS version: TLSv1.3 cipher suite: TLS_AES_256_GCM_SHA384 named group: X25519MLKEM768")
    }

    @Test(timeout = 300_000)
    fun `connection which ended before a handshake had completed says so`() {
        val failed = event(connected = false, result = ConnectionResult.HANDSHAKE_FAILURE, tlsVersion = null, tlsCipherSuite = null)
        assertThat(failed.tlsText()).isEqualTo("no TLS handshake completed")
        // A default event, as code which knows nothing of TLS creates it.
        assertThat(ConnectionChange(address, null, false, ConnectionResult.NO_ERROR).tlsText()).isEqualTo("no TLS handshake completed")
    }

    @Test(timeout = 300_000)
    fun `cipher suite which is missing after a handshake is unknown`() {
        assertThat(event(tlsCipherSuite = null).tlsText()).isEqualTo("TLS version: TLSv1.3 cipher suite: unknown named group: unknown")
    }

    @Test(timeout = 300_000)
    fun `no TLS detail is printed as null`() {
        val events = listOf(
                event(),
                event(tlsKeyExchangeGroup = "X25519"),
                event(tlsCipherSuite = null),
                event(connected = false, result = ConnectionResult.HANDSHAKE_FAILURE, tlsVersion = null, tlsCipherSuite = null),
                event(connected = false, tlsVersion = null, tlsCipherSuite = null, tlsKeyExchangeGroup = "X25519")
        )
        for (event in events) {
            assertThat(event.tlsText()).doesNotContain("null")
        }
    }

    @Test(timeout = 300_000)
    fun `the rest of the text is as before`() {
        assertThat(event().toString()).startsWith("ConnectionChange remoteAddress: $address connected state: true cert subject: null result: NO_ERROR ")
    }
}
