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
import org.assertj.core.api.Assertions.assertThat
import org.junit.Test

class P2PTlsMetricsTest {
    private val bankA = CordaX500Name("Bank A", "London", "GB")
    private val bankB = CordaX500Name("Bank B", "New York", "US")
    private val targets = listOf(NetworkHostAndPort("localhost", 10002))
    private val metricRegistry = MetricRegistry()
    private val metrics = P2PTlsMetrics(metricRegistry)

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
        metrics.bridgeCreated(targets, setOf(bankA))
        metrics.bridgeConnected(targets, setOf(bankA), "TLSv1.3", "TLS_AES_128_GCM_SHA256", "X25519MLKEM768")
        assertThat(value(bankA, TLS_VERSION)).isEqualTo("TLSv1.3")
        assertThat(value(bankA, TLS_CIPHER_SUITE)).isEqualTo("TLS_AES_128_GCM_SHA256")
        assertThat(value(bankA, TLS_KEY_EXCHANGE_GROUP)).isEqualTo("X25519MLKEM768")
    }

    @Test(timeout = 300_000)
    fun `key exchange group which the TLS engine does not report is unknown`() {
        metrics.bridgeConnected(targets, setOf(bankA), "TLSv1.3", "TLS_AES_256_GCM_SHA384", null)
        assertThat(value(bankA, TLS_VERSION)).isEqualTo("TLSv1.3")
        assertThat(value(bankA, TLS_KEY_EXCHANGE_GROUP)).isEqualTo(UNKNOWN)
    }

    @Test(timeout = 300_000)
    fun `disconnected bridge says so and a new connection replaces the details`() {
        metrics.bridgeCreated(targets, setOf(bankA))
        metrics.bridgeConnected(targets, setOf(bankA), "TLSv1.3", "TLS_AES_128_GCM_SHA256", "X25519MLKEM768")
        metrics.bridgeDisconnected(targets, setOf(bankA))
        assertThat(value(bankA, TLS_VERSION)).isEqualTo(NOT_CONNECTED)
        assertThat(value(bankA, TLS_KEY_EXCHANGE_GROUP)).isEqualTo(NOT_CONNECTED)
        metrics.bridgeConnected(targets, setOf(bankA), "TLSv1.2", "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256", "X25519")
        assertThat(value(bankA, TLS_VERSION)).isEqualTo("TLSv1.2")
        assertThat(value(bankA, TLS_KEY_EXCHANGE_GROUP)).isEqualTo("X25519")
    }

    @Test(timeout = 300_000)
    fun `destroyed bridge has no metrics, and can be created again`() {
        metrics.bridgeCreated(targets, setOf(bankA, bankB))
        metrics.bridgeConnected(targets, setOf(bankA, bankB), "TLSv1.3", "TLS_AES_128_GCM_SHA256", null)
        assertThat(value(bankB, TLS_VERSION)).isEqualTo("TLSv1.3")
        metrics.bridgeDestroyed(targets, setOf(bankA, bankB))
        assertThat(metricRegistry.names).isEmpty()
        metrics.bridgeCreated(targets, setOf(bankA))
        assertThat(value(bankA, TLS_VERSION)).isEqualTo(NOT_CONNECTED)
    }

    @Test(timeout = 300_000)
    fun `connection without TLS details changes nothing`() {
        metrics.bridgeCreated(targets, setOf(bankA))
        metrics.bridgeConnected(targets, setOf(bankA))
        assertThat(value(bankA, TLS_VERSION)).isEqualTo(NOT_CONNECTED)
    }

    @Test(timeout = 300_000)
    fun `metric name which is taken already is left alone`() {
        metricRegistry.register(P2PTlsMetrics.metricName(bankA, TLS_VERSION), Gauge { "taken" })
        metrics.bridgeConnected(targets, setOf(bankA), "TLSv1.3", "TLS_AES_128_GCM_SHA256", null)
        assertThat(value(bankA, TLS_VERSION)).isEqualTo("taken")
        assertThat(value(bankA, TLS_CIPHER_SUITE)).isEqualTo("TLS_AES_128_GCM_SHA256")
    }
}
