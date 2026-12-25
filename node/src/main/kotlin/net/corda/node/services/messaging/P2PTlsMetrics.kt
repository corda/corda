package net.corda.node.services.messaging

import com.codahale.metrics.Gauge
import com.codahale.metrics.MetricRegistry
import net.corda.core.identity.CordaX500Name
import net.corda.core.utilities.NetworkHostAndPort
import net.corda.nodeapi.internal.bridging.BridgeMetricsService
import net.corda.nodeapi.internal.protonwrapper.messages.SendableMessage
import org.apache.activemq.artemis.api.core.client.ClientMessage
import java.util.concurrent.ConcurrentHashMap

/**
 * Says in the metrics of the node what the TLS connection of each outgoing bridge uses. Every peer which the node has a bridge to
 * gets three gauges:
 * - `P2P.outbound.<peer>.TlsVersion`, for example `TLSv1.3`,
 * - `P2P.outbound.<peer>.TlsCipherSuite`,
 * - `P2P.outbound.<peer>.TlsKeyExchangeGroup`, which is [UNKNOWN] on the JDK TLS engine, because that engine cannot report the
 * group of a connection.
 *
 * Each of them is [NOT_CONNECTED] while the bridge has no connection. `<peer>` is the legal name of the peer without spaces and
 * equals signs and with dots for commas, for example `OBankA.LLondon.CGB`.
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

        /** The name of one of the gauges of a peer, for example `P2P.outbound.OBankA.LLondon.CGB.TlsVersion`. */
        fun metricName(legalName: CordaX500Name, gauge: String): String {
            val peer = legalName.toString().replace("=", "").replace(",", ".").replace("\\s+".toRegex(), "")
            return "P2P.outbound.$peer.$gauge"
        }
    }

    private class TlsDetails(val version: String, val cipherSuite: String, val keyExchangeGroup: String)

    private val connections = ConcurrentHashMap<CordaX500Name, TlsDetails>()
    private val registered = HashSet<CordaX500Name>()

    private fun register(legalName: CordaX500Name) {
        synchronized(registered) {
            if (!registered.add(legalName)) return
            register(legalName, TLS_VERSION) { it.version }
            register(legalName, TLS_CIPHER_SUITE) { it.cipherSuite }
            register(legalName, TLS_KEY_EXCHANGE_GROUP) { it.keyExchangeGroup }
        }
    }

    private fun register(legalName: CordaX500Name, gauge: String, value: (TlsDetails) -> String) {
        val name = metricName(legalName, gauge)
        // A name which is taken already stays with whoever registered it.
        if (name !in metricRegistry.names) {
            metricRegistry.register(name, Gauge { connections[legalName]?.let(value) ?: NOT_CONNECTED })
        }
    }

    private fun unregister(legalName: CordaX500Name) {
        synchronized(registered) {
            if (!registered.remove(legalName)) return
            for (gauge in listOf(TLS_VERSION, TLS_CIPHER_SUITE, TLS_KEY_EXCHANGE_GROUP)) {
                metricRegistry.remove(metricName(legalName, gauge))
            }
        }
    }

    override fun bridgeCreated(targets: List<NetworkHostAndPort>, legalNames: Set<CordaX500Name>) {
        legalNames.forEach(::register)
    }

    override fun bridgeConnected(targets: List<NetworkHostAndPort>, legalNames: Set<CordaX500Name>) {
        // A connection without TLS details, as that of a bridge inside one JVM: there is nothing to say about it.
    }

    override fun bridgeConnected(targets: List<NetworkHostAndPort>,
                                 legalNames: Set<CordaX500Name>,
                                 tlsVersion: String?,
                                 tlsCipherSuite: String?,
                                 tlsKeyExchangeGroup: String?) {
        val details = TlsDetails(tlsVersion ?: UNKNOWN, tlsCipherSuite ?: UNKNOWN, tlsKeyExchangeGroup ?: UNKNOWN)
        for (legalName in legalNames) {
            register(legalName)
            connections[legalName] = details
        }
    }

    override fun bridgeDisconnected(targets: List<NetworkHostAndPort>, legalNames: Set<CordaX500Name>) {
        legalNames.forEach { connections.remove(it) }
    }

    override fun bridgeDestroyed(targets: List<NetworkHostAndPort>, legalNames: Set<CordaX500Name>) {
        for (legalName in legalNames) {
            connections.remove(legalName)
            unregister(legalName)
        }
    }

    override fun packetDropEvent(artemisMessage: ClientMessage, msg: String) {
        // Not a metric of this class.
    }

    override fun packetAcceptedEvent(sendableMessage: SendableMessage) {
        // Not a metric of this class.
    }
}
