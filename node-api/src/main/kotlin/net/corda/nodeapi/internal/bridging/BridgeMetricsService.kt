package net.corda.nodeapi.internal.bridging

import net.corda.core.identity.CordaX500Name
import net.corda.core.utilities.NetworkHostAndPort
import net.corda.nodeapi.internal.protonwrapper.messages.SendableMessage
import org.apache.activemq.artemis.api.core.client.ClientMessage

/**
 * What the TLS handshake of a bridge's connection negotiated. A value is `null` when the TLS engine cannot report it, as the JDK
 * engine cannot report the key exchange group.
 */
data class BridgeTlsDetails(val version: String?, val cipherSuite: String?, val keyExchangeGroup: String?) {
    companion object {
        const val NO_TLS = "no TLS"

        /** The connection of a bridge inside one JVM, which has no TLS. */
        val LOCAL = BridgeTlsDetails(NO_TLS, NO_TLS, NO_TLS)
    }
}

interface BridgeMetricsService {
    fun bridgeCreated(targets: List<NetworkHostAndPort>, legalNames: Set<CordaX500Name>)
    fun bridgeConnected(targets: List<NetworkHostAndPort>, legalNames: Set<CordaX500Name>)

    /**
     * A bridge has connected over TLS. By default this is [bridgeConnected] without the TLS details.
     *
     * @param tlsVersion The TLS protocol version of the connection, for example `TLSv1.3`.
     * @param tlsCipherSuite The cipher suite of the connection.
     * @param tlsKeyExchangeGroup The key exchange group of the connection, or `null` if the TLS engine cannot report it, as the
     * JDK engine cannot.
     */
    fun bridgeConnected(targets: List<NetworkHostAndPort>,
                        legalNames: Set<CordaX500Name>,
                        tlsVersion: String?,
                        tlsCipherSuite: String?,
                        tlsKeyExchangeGroup: String?) {
        bridgeConnected(targets, legalNames)
    }

    /**
     * Follows the connection of one bridge, for a service which keeps a state for each bridge. The other methods name a bridge by
     * its targets and legal names, and two bridges can have both in common: a peer with two identities has a queue, and with it a
     * bridge, for each of them. By default nothing happens.
     *
     * @param bridge Stands for the bridge, and is the same object in every call for it. Nothing else is to be done with it.
     * @param tls What the handshake negotiated, when the bridge has connected. `null` when the bridge has no connection any more,
     * because its connection has ended or the bridge has been stopped. A bridge can say so more than once.
     */
    fun bridgeConnectionChanged(bridge: Any, legalNames: Set<CordaX500Name>, tls: BridgeTlsDetails?) {
    }
    fun packetDropEvent(artemisMessage: ClientMessage, msg: String)
    fun packetAcceptedEvent(sendableMessage: SendableMessage)
    fun bridgeDisconnected(targets: List<NetworkHostAndPort>, legalNames: Set<CordaX500Name>)
    fun bridgeDestroyed(targets: List<NetworkHostAndPort>, legalNames: Set<CordaX500Name>)
}