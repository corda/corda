package net.corda.nodeapi.internal.bridging

import net.corda.core.identity.CordaX500Name
import net.corda.core.utilities.NetworkHostAndPort
import net.corda.nodeapi.internal.protonwrapper.messages.SendableMessage
import org.apache.activemq.artemis.api.core.client.ClientMessage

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
    fun packetDropEvent(artemisMessage: ClientMessage, msg: String)
    fun packetAcceptedEvent(sendableMessage: SendableMessage)
    fun bridgeDisconnected(targets: List<NetworkHostAndPort>, legalNames: Set<CordaX500Name>)
    fun bridgeDestroyed(targets: List<NetworkHostAndPort>, legalNames: Set<CordaX500Name>)
}