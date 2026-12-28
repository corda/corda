package net.corda.node.services.messaging

import com.codahale.metrics.Gauge
import com.codahale.metrics.MetricRegistry
import net.corda.core.identity.CordaX500Name
import net.corda.core.utilities.NetworkHostAndPort
import net.corda.nodeapi.internal.bridging.BridgeMetricsService
import net.corda.nodeapi.internal.bridging.BridgeTlsDetails
import net.corda.nodeapi.internal.protonwrapper.messages.SendableMessage
import org.apache.activemq.artemis.api.core.client.ClientMessage

/**
 * Says in the metrics of the node what the TLS connections of the outgoing bridges use. Every peer which the node has a bridge to
 * gets three gauges:
 * - `P2P.outbound.<peer>.TlsVersion`, for example `TLSv1.3`,
 * - `P2P.outbound.<peer>.TlsCipherSuite`,
 * - `P2P.outbound.<peer>.TlsKeyExchangeGroup`, which is [UNKNOWN] on the JDK TLS engine, because that engine cannot report the
 * group of a connection.
 *
 * Each of them is [NOT_CONNECTED] while no bridge to the peer has a connection. `<peer>` is the legal name of the peer without
 * spaces and equals signs and with dots for commas, for example `OBankA.LLondon.CGB`.
 *
 * Several bridges can lead to one legal name: a peer with two identities has a queue, and with it a bridge, for each of them, and
 * the name of a notary service is on the bridge to each of its members. The gauges of a name are there for as long as one of these
 * bridges is, and say what the connected ones use. Where their connections differ, a gauge lists the values, for example
 * `TLSv1.2, TLSv1.3`. A bridge inside the node has no TLS connection and says [BridgeTlsDetails.NO_TLS].
 *
 * Only the bridges of this node are covered: connections which peers make to the node are not, and neither are the bridges of a
 * firewall.
 */
class P2PTlsMetrics(private val metricRegistry: MetricRegistry) : BridgeMetricsService {
    companion object {
        const val NOT_CONNECTED = "not connected"
        const val UNKNOWN = "unknown"
        const val TLS_VERSION = "TlsVersion"
        const val TLS_CIPHER_SUITE = "TlsCipherSuite"
        const val TLS_KEY_EXCHANGE_GROUP = "TlsKeyExchangeGroup"

        private val GAUGES: List<Pair<String, (BridgeTlsDetails) -> String?>> = listOf(
                TLS_VERSION to { it.version },
                TLS_CIPHER_SUITE to { it.cipherSuite },
                TLS_KEY_EXCHANGE_GROUP to { it.keyExchangeGroup }
        )

        /** The name of one of the gauges of a peer, for example `P2P.outbound.OBankA.LLondon.CGB.TlsVersion`. */
        fun metricName(legalName: CordaX500Name, gauge: String): String = metricName(peer(legalName), gauge)

        private fun metricName(peer: String, gauge: String): String = "P2P.outbound.$peer.$gauge"

        /** The part of the metric names which stands for a peer. Two legal names which differ only in spaces share it. */
        private fun peer(legalName: CordaX500Name): String {
            return legalName.toString().replace("=", "").replace(",", ".").replace("\\s+".toRegex(), "")
        }

        private fun peers(legalNames: Set<CordaX500Name>): Set<String> = legalNames.mapTo(LinkedHashSet(), ::peer)
    }

    /**
     * What is kept for a peer: how many bridges to it exist, and which gauges this class registered for it. A metric name which was
     * taken already stays with whoever registered it, so it is not among them and is not removed with the last bridge either.
     */
    private class PeerGauges(val registeredNames: List<String>) {
        var bridges = 0
    }

    private class Connection(val peers: Set<String>, val tls: BridgeTlsDetails)

    private val lock = Any()
    private val gauges = HashMap<String, PeerGauges>()
    // By bridge, and not by legal name or target: two bridges can have both in common.
    private val connections = HashMap<Any, Connection>()

    private fun register(peer: String): List<String> {
        return GAUGES.mapNotNull { (gauge, value) ->
            val name = metricName(peer, gauge)
            if (name in metricRegistry.names) {
                null
            } else {
                metricRegistry.register(name, Gauge { valueFor(peer, value) })
                name
            }
        }
    }

    private fun valueFor(peer: String, value: (BridgeTlsDetails) -> String?): String {
        val values = synchronized(lock) {
            connections.values.filter { peer in it.peers }.mapTo(sortedSetOf()) { value(it.tls) ?: UNKNOWN }
        }
        return if (values.isEmpty()) NOT_CONNECTED else values.joinToString(", ")
    }

    override fun bridgeCreated(targets: List<NetworkHostAndPort>, legalNames: Set<CordaX500Name>) {
        synchronized(lock) {
            for (peer in peers(legalNames)) {
                gauges.getOrPut(peer) { PeerGauges(register(peer)) }.bridges++
            }
        }
    }

    override fun bridgeDestroyed(targets: List<NetworkHostAndPort>, legalNames: Set<CordaX500Name>) {
        synchronized(lock) {
            for (peer in peers(legalNames)) {
                val peerGauges = gauges[peer] ?: continue
                if (--peerGauges.bridges <= 0) {
                    gauges.remove(peer)
                    peerGauges.registeredNames.forEach { metricRegistry.remove(it) }
                }
            }
        }
    }

    override fun bridgeConnectionChanged(bridge: Any, legalNames: Set<CordaX500Name>, tls: BridgeTlsDetails?) {
        synchronized(lock) {
            if (tls == null) {
                connections.remove(bridge)
            } else {
                connections[bridge] = Connection(peers(legalNames), tls)
            }
        }
    }

    override fun bridgeConnected(targets: List<NetworkHostAndPort>, legalNames: Set<CordaX500Name>) {
        // Which bridge has connected, and with what, comes with bridgeConnectionChanged.
    }

    override fun bridgeDisconnected(targets: List<NetworkHostAndPort>, legalNames: Set<CordaX500Name>) {
        // Which bridge has lost its connection comes with bridgeConnectionChanged.
    }

    override fun packetDropEvent(artemisMessage: ClientMessage, msg: String) {
        // Not a metric of this class.
    }

    override fun packetAcceptedEvent(sendableMessage: SendableMessage) {
        // Not a metric of this class.
    }
}
