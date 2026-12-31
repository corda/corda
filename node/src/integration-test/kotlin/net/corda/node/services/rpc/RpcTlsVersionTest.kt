package net.corda.node.services.rpc

import net.corda.client.rpc.internal.RPCClient
import net.corda.core.context.AuthServiceId
import net.corda.core.identity.CordaX500Name
import net.corda.core.internal.declaredField
import net.corda.core.messaging.ClientRpcSslOptions
import net.corda.node.amqp.TLS_1_2
import net.corda.node.amqp.TLS_1_2_ONLY
import net.corda.node.amqp.TLS_1_3
import net.corda.node.amqp.TlsSessionInfo
import net.corda.node.amqp.tlsSessions
import net.corda.node.amqp.withTlsSettings
import net.corda.node.internal.security.RPCSecurityManagerImpl
import net.corda.node.services.Permissions.Companion.all
import net.corda.node.utilities.createKeyPairAndSelfSignedTLSCertificate
import net.corda.node.utilities.saveToKeyStore
import net.corda.node.utilities.saveToTrustStore
import net.corda.nodeapi.BrokerRpcSslOptions
import net.corda.nodeapi.internal.ArtemisTcpTransport.Companion.rpcConnectorTcpTransport
import net.corda.nodeapi.internal.config.MutualSslConfiguration
import net.corda.nodeapi.internal.config.User
import net.corda.testing.core.SerializationEnvironmentRule
import net.corda.testing.driver.internal.incrementalPortAllocation
import net.corda.testing.internal.TestingNamedCacheFactory
import net.corda.testing.internal.fromUserList
import net.corda.testing.internal.p2pSslOptions
import org.apache.activemq.artemis.core.server.ActiveMQServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import javax.security.auth.x500.X500Principal
import kotlin.io.path.div

/**
 * The TLS version of the two connections to the node's RPC broker: that of an RPC client, where only the broker has a certificate,
 * and that of the node's own RPC client, which uses mutual TLS with the node's P2P certificate. Modelled on [ArtemisRpcTests].
 */
class RpcTlsVersionTest {
    private val ports = incrementalPortAllocation()
    private val user = User("mark", "dadada", setOf(all()))
    private val securityManager = RPCSecurityManagerImpl.fromUserList(AuthServiceId("test"), listOf(user))

    @Rule
    @JvmField
    val testSerialization = SerializationEnvironmentRule(true)

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private class Sessions(val rpcClient: List<TlsSessionInfo>, val nodeOwnClient: List<TlsSessionInfo>)

    /** Starts an RPC broker with the TLS settings of a node, makes an RPC call and returns what the broker's connections negotiated. */
    private fun callOverSsl(configureNode: (MutualSslConfiguration) -> MutualSslConfiguration): Sessions {
        val baseDirectory = tempFolder.root.toPath()
        val (rpcKeyPair, selfSignCert) = createKeyPairAndSelfSignedTLSCertificate(X500Principal("CN=Test,O=R3 Ltd,L=London,C=GB"))
        val brokerSslOptions = BrokerRpcSslOptions(saveToKeyStore(baseDirectory / "rpcKeystore.jks", rpcKeyPair, selfSignCert), "password")
        val clientSslOptions = ClientRpcSslOptions(saveToTrustStore(baseDirectory / "rpcTruststore.jks", selfSignCert), "password")
        val nodeSslConfig = configureNode(p2pSslOptions(baseDirectory))
        val address = ports.nextHostAndPort()
        val adminAddress = ports.nextHostAndPort()
        val maxMessageSize = 10000

        val broker = ArtemisRpcBroker.withSsl(nodeSslConfig, address, adminAddress, brokerSslOptions, securityManager, maxMessageSize, null, false,
                baseDirectory, false, null)
        return broker.use {
            broker.start()
            InternalRPCMessagingClient(nodeSslConfig, adminAddress, maxMessageSize, CordaX500Name("MegaCorp", "London", "GB"),
                    RPCServerConfiguration.DEFAULT).use { server ->
                server.init(listOf(ArtemisRpcTests.TestRpcOpsImpl()), securityManager, TestingNamedCacheFactory())
                server.start(broker.serverControl)

                // The RPC client has no TLS settings of its own: it offers every version Corda supports.
                val client = RPCClient<ArtemisRpcTests.TestRpcOps>(rpcConnectorTcpTransport(broker.addresses.primary, clientSslOptions))
                val sessions = client.start(ArtemisRpcTests.TestRpcOps::class.java, user.username, user.password).use { connection ->
                    assertThat(connection.proxy.greet("Frodo")).isEqualTo("Oh, hello Frodo!")
                    broker.declaredField<ActiveMQServer>("server").value.tlsSessions()
                }
                Sessions(sessions.filter { it.localPort == address.port }, sessions.filter { it.localPort == adminAddress.port })
            }
        }
    }

    @Test(timeout = 300_000)
    fun `RPC over SSL negotiates TLS 1_3`() {
        val sessions = callOverSsl { it }
        assertThat(sessions.rpcClient).isNotEmpty()
        assertThat(sessions.nodeOwnClient).isNotEmpty()
        assertThat(sessions.rpcClient.map { it.tlsVersion }).containsOnly(TLS_1_3)
        assertThat(sessions.nodeOwnClient.map { it.tlsVersion }).containsOnly(TLS_1_3)
        assertThat((sessions.rpcClient + sessions.nodeOwnClient).map { it.cipherSuite }).containsOnly("TLS_AES_256_GCM_SHA384")
    }

    @Test(timeout = 300_000)
    fun `RPC over SSL negotiates TLS 1_2 with a node which is limited to it`() {
        val sessions = callOverSsl { it.withTlsSettings(versions = TLS_1_2_ONLY) }
        assertThat(sessions.rpcClient).isNotEmpty()
        assertThat(sessions.nodeOwnClient).isNotEmpty()
        assertThat(sessions.rpcClient.map { it.tlsVersion }).containsOnly(TLS_1_2)
        assertThat(sessions.nodeOwnClient.map { it.tlsVersion }).containsOnly(TLS_1_2)
    }
}
