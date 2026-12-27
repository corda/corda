package net.corda.node.services.messaging

import com.codahale.metrics.Gauge
import com.codahale.metrics.MetricRegistry
import net.corda.core.identity.CordaX500Name
import net.corda.core.utilities.NetworkHostAndPort
import net.corda.node.services.messaging.P2PTlsMetrics.Companion.NOT_CONNECTED
import net.corda.node.services.messaging.P2PTlsMetrics.Companion.TLS_CIPHER_SUITE
import net.corda.node.services.messaging.P2PTlsMetrics.Companion.TLS_KEY_EXCHANGE_GROUP
import net.corda.node.services.messaging.P2PTlsMetrics.Companion.TLS_VERSION
import net.corda.node.services.messaging.P2PTlsMetrics.Companion.UNKNOWN
import net.corda.nodeapi.internal.bridging.BridgeTlsDetails
import org.assertj.core.api.Assertions.assertThat
import org.junit.Test

class P2PTlsMetricsTest {
    private val bankA = CordaX500Name("Bank A", "London", "GB")
    private val bankB = CordaX500Name("Bank B", "New York", "US")
    private val notaryService = CordaX500Name("Notary Service", "Zurich", "CH")
    private val targets = listOf(NetworkHostAndPort("localhost", 10002))
    private val otherTargets = listOf(NetworkHostAndPort("localhost", 10005))
    private val metricRegistry = MetricRegistry()
    private val metrics = P2PTlsMetrics(metricRegistry)

    private val tls13 = BridgeTlsDetails("TLSv1.3", "TLS_AES_128_GCM_SHA256", "X25519MLKEM768")
    private val tls12 = BridgeTlsDetails("TLSv1.2", "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256", "X25519")

    /** Stands for a bridge: the metrics tell bridges apart by the object alone. */
    private class Bridge

    private fun value(legalName: CordaX500Name, gauge: String): Any? {
        return (metricRegistry.metrics[P2PTlsMetrics.metricName(legalName, gauge)] as Gauge<*>?)?.value
    }

    @Test(timeout = 300_000)
    fun `metric names have the legal name of the peer without spaces and equals signs`() {
        assertThat(P2PTlsMetrics.metricName(bankA, TLS_VERSION)).isEqualTo("P2P.outbound.OBankA.LLondon.CGB.TlsVersion")
        assertThat(P2PTlsMetrics.metricName(bankB, TLS_KEY_EXCHANGE_GROUP)).isEqualTo("P2P.outbound.OBankB.LNewYork.CUS.TlsKeyExchangeGroup")
    }

    @Test(timeout = 300_000)
    fun `bridge which has no connection yet says so`() {
        metrics.bridgeCreated(targets, setOf(bankA))
        assertThat(value(bankA, TLS_VERSION)).isEqualTo(NOT_CONNECTED)
        assertThat(value(bankA, TLS_CIPHER_SUITE)).isEqualTo(NOT_CONNECTED)
        assertThat(value(bankA, TLS_KEY_EXCHANGE_GROUP)).isEqualTo(NOT_CONNECTED)
        assertThat(value(bankB, TLS_VERSION)).isNull()
    }

    @Test(timeout = 300_000)
    fun `connected bridge has the TLS details of its connection`() {
        val bridge = Bridge()
        metrics.bridgeCreated(targets, setOf(bankA))
        metrics.bridgeConnectionChanged(bridge, setOf(bankA), tls13)
        assertThat(value(bankA, TLS_VERSION)).isEqualTo("TLSv1.3")
        assertThat(value(bankA, TLS_CIPHER_SUITE)).isEqualTo("TLS_AES_128_GCM_SHA256")
        assertThat(value(bankA, TLS_KEY_EXCHANGE_GROUP)).isEqualTo("X25519MLKEM768")
    }

    @Test(timeout = 300_000)
    fun `key exchange group which the TLS engine does not report is unknown`() {
        metrics.bridgeCreated(targets, setOf(bankA))
        metrics.bridgeConnectionChanged(Bridge(), setOf(bankA), BridgeTlsDetails("TLSv1.3", "TLS_AES_256_GCM_SHA384", null))
        assertThat(value(bankA, TLS_VERSION)).isEqualTo("TLSv1.3")
        assertThat(value(bankA, TLS_KEY_EXCHANGE_GROUP)).isEqualTo(UNKNOWN)
    }

    @Test(timeout = 300_000)
    fun `disconnected bridge says so and a new connection replaces the details`() {
        val bridge = Bridge()
        metrics.bridgeCreated(targets, setOf(bankA))
        metrics.bridgeConnectionChanged(bridge, setOf(bankA), tls13)
        metrics.bridgeConnectionChanged(bridge, setOf(bankA), null)
        // A bridge can say more than once that it has no connection.
        metrics.bridgeConnectionChanged(bridge, setOf(bankA), null)
        assertThat(value(bankA, TLS_VERSION)).isEqualTo(NOT_CONNECTED)
        assertThat(value(bankA, TLS_KEY_EXCHANGE_GROUP)).isEqualTo(NOT_CONNECTED)
        metrics.bridgeConnectionChanged(bridge, setOf(bankA), tls12)
        assertThat(value(bankA, TLS_VERSION)).isEqualTo("TLSv1.2")
        assertThat(value(bankA, TLS_KEY_EXCHANGE_GROUP)).isEqualTo("X25519")
    }

    @Test(timeout = 300_000)
    fun `destroyed bridge has no metrics, and can be created again`() {
        val bridge = Bridge()
        metrics.bridgeCreated(targets, setOf(bankA, bankB))
        metrics.bridgeConnectionChanged(bridge, setOf(bankA, bankB), tls13)
        assertThat(value(bankB, TLS_VERSION)).isEqualTo("TLSv1.3")
        metrics.bridgeConnectionChanged(bridge, setOf(bankA, bankB), null)
        metrics.bridgeDestroyed(targets, setOf(bankA, bankB))
        assertThat(metricRegistry.names).isEmpty()
        metrics.bridgeCreated(targets, setOf(bankA))
        assertThat(value(bankA, TLS_VERSION)).isEqualTo(NOT_CONNECTED)
    }

    @Test(timeout = 300_000)
    fun `the events which do not name the bridge change nothing`() {
        metrics.bridgeCreated(targets, setOf(bankA))
        metrics.bridgeConnected(targets, setOf(bankA))
        metrics.bridgeConnected(targets, setOf(bankA), "TLSv1.3", "TLS_AES_128_GCM_SHA256", null)
        assertThat(value(bankA, TLS_VERSION)).isEqualTo(NOT_CONNECTED)
        metrics.bridgeConnectionChanged(Bridge(), setOf(bankA), tls13)
        metrics.bridgeDisconnected(targets, setOf(bankA))
        assertThat(value(bankA, TLS_VERSION)).isEqualTo("TLSv1.3")
    }

    @Test(timeout = 300_000)
    fun `two bridges with the same targets and legal names do not disturb each other`() {
        // A peer with two identities: one bridge for the queue of each, both with both names and the same address.
        val names = setOf(bankA, notaryService)
        val first = Bridge()
        val second = Bridge()
        metrics.bridgeCreated(targets, names)
        metrics.bridgeCreated(targets, names)
        metrics.bridgeConnectionChanged(first, names, tls13)
        metrics.bridgeConnectionChanged(second, names, tls13)
        assertThat(value(bankA, TLS_VERSION)).isEqualTo("TLSv1.3")

        // The second bridge loses its connection, and is stopped and destroyed. The first one is still connected.
        metrics.bridgeConnectionChanged(second, names, null)
        metrics.bridgeDisconnected(targets, names)
        assertThat(value(bankA, TLS_VERSION)).isEqualTo("TLSv1.3")
        metrics.bridgeDestroyed(targets, names)
        assertThat(value(bankA, TLS_VERSION)).isEqualTo("TLSv1.3")
        assertThat(value(notaryService, TLS_KEY_EXCHANGE_GROUP)).isEqualTo("X25519MLKEM768")

        metrics.bridgeConnectionChanged(first, names, null)
        assertThat(value(bankA, TLS_VERSION)).isEqualTo(NOT_CONNECTED)
        metrics.bridgeDestroyed(targets, names)
        assertThat(metricRegistry.names).isEmpty()
    }

    @Test(timeout = 300_000)
    fun `legal name on several bridges lists what their connections use`() {
        // The name of a notary service is on the bridge to each member of the cluster.
        val toBankA = Bridge()
        val toBankB = Bridge()
        metrics.bridgeCreated(targets, setOf(bankA, notaryService))
        metrics.bridgeCreated(otherTargets, setOf(bankB, notaryService))
        assertThat(value(notaryService, TLS_VERSION)).isEqualTo(NOT_CONNECTED)
        metrics.bridgeConnectionChanged(toBankA, setOf(bankA, notaryService), tls13)
        assertThat(value(notaryService, TLS_VERSION)).isEqualTo("TLSv1.3")
        metrics.bridgeConnectionChanged(toBankB, setOf(bankB, notaryService), tls12)
        assertThat(value(notaryService, TLS_VERSION)).isEqualTo("TLSv1.2, TLSv1.3")
        assertThat(value(notaryService, TLS_KEY_EXCHANGE_GROUP)).isEqualTo("X25519, X25519MLKEM768")
        assertThat(value(bankA, TLS_VERSION)).isEqualTo("TLSv1.3")
        assertThat(value(bankB, TLS_VERSION)).isEqualTo("TLSv1.2")

        metrics.bridgeConnectionChanged(toBankA, setOf(bankA, notaryService), null)
        metrics.bridgeDestroyed(targets, setOf(bankA, notaryService))
        assertThat(value(bankA, TLS_VERSION)).isNull()
        assertThat(value(notaryService, TLS_VERSION)).isEqualTo("TLSv1.2")
    }

    @Test(timeout = 300_000)
    fun `bridge without TLS says so`() {
        metrics.bridgeCreated(targets, setOf(bankA))
        metrics.bridgeConnectionChanged(Bridge(), setOf(bankA), BridgeTlsDetails.LOCAL)
        assertThat(value(bankA, TLS_VERSION)).isEqualTo(BridgeTlsDetails.NO_TLS)
        assertThat(value(bankA, TLS_KEY_EXCHANGE_GROUP)).isEqualTo(BridgeTlsDetails.NO_TLS)
    }

    @Test(timeout = 300_000)
    fun `connection which is reported after its bridge was destroyed leaves no gauge behind`() {
        metrics.bridgeCreated(targets, setOf(bankA))
        metrics.bridgeDestroyed(targets, setOf(bankA))
        metrics.bridgeConnectionChanged(Bridge(), setOf(bankA), tls13)
        assertThat(metricRegistry.names).isEmpty()
    }

    @Test(timeout = 300_000)
    fun `metric name which is taken already is left alone, also when the bridge is destroyed`() {
        metricRegistry.register(P2PTlsMetrics.metricName(bankA, TLS_VERSION), Gauge { "taken" })
        val bridge = Bridge()
        metrics.bridgeCreated(targets, setOf(bankA))
        metrics.bridgeConnectionChanged(bridge, setOf(bankA), tls13)
        assertThat(value(bankA, TLS_VERSION)).isEqualTo("taken")
        assertThat(value(bankA, TLS_CIPHER_SUITE)).isEqualTo("TLS_AES_128_GCM_SHA256")
        metrics.bridgeConnectionChanged(bridge, setOf(bankA), null)
        metrics.bridgeDestroyed(targets, setOf(bankA))
        assertThat(metricRegistry.names).containsExactly(P2PTlsMetrics.metricName(bankA, TLS_VERSION))
        assertThat(value(bankA, TLS_VERSION)).isEqualTo("taken")
    }

    @Test(timeout = 300_000)
    fun `two legal names which differ only in spaces share their gauges`() {
        val bankAWithoutSpace = CordaX500Name("BankA", "London", "GB")
        assertThat(P2PTlsMetrics.metricName(bankAWithoutSpace, TLS_VERSION)).isEqualTo(P2PTlsMetrics.metricName(bankA, TLS_VERSION))
        val first = Bridge()
        val second = Bridge()
        metrics.bridgeCreated(targets, setOf(bankA))
        metrics.bridgeCreated(otherTargets, setOf(bankAWithoutSpace))
        metrics.bridgeConnectionChanged(first, setOf(bankA), tls13)
        metrics.bridgeConnectionChanged(second, setOf(bankAWithoutSpace), tls12)
        assertThat(value(bankA, TLS_VERSION)).isEqualTo("TLSv1.2, TLSv1.3")
        // Destroying the bridge of one of them leaves the gauges to the other.
        metrics.bridgeConnectionChanged(second, setOf(bankAWithoutSpace), null)
        metrics.bridgeDestroyed(otherTargets, setOf(bankAWithoutSpace))
        assertThat(value(bankA, TLS_VERSION)).isEqualTo("TLSv1.3")
    }
}
