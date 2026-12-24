@file:Suppress("LongParameterList")

package net.corda.nodeapi.internal

import net.corda.core.messaging.ClientRpcSslOptions
import net.corda.core.serialization.internal.nodeSerializationEnv
import net.corda.core.utilities.NetworkHostAndPort
import net.corda.nodeapi.BrokerRpcSslOptions
import net.corda.nodeapi.internal.config.DEFAULT_SSL_HANDSHAKE_TIMEOUT
import net.corda.nodeapi.internal.config.MutualSslConfiguration
import net.corda.nodeapi.internal.config.SslConfiguration
import net.corda.nodeapi.internal.protonwrapper.netty.trustManagerFactory
import net.corda.nodeapi.internal.ArtemisMessagingComponent.Companion.JOURNAL_HEADER_SIZE
import org.apache.activemq.artemis.api.core.TransportConfiguration
import org.apache.activemq.artemis.core.remoting.impl.netty.TransportConstants
import javax.net.ssl.TrustManagerFactory

@Suppress("LongParameterList")
class ArtemisTcpTransport {
    companion object {
        const val TLS_1_3 = "TLSv1.3"
        const val TLS_1_2 = "TLSv1.2"

        /**
         * The cipher suites of every TLS connection Corda makes or accepts. The first two are TLS 1.3 suites, the last two are the
         * TLS 1.2 suites, which is all that releases without TLS 1.3 offer. A suite is only used with its own protocol version, so the
         * list does not depend on which versions a configuration allows.
         *
         * BoringSSL does not let the caller choose TLS 1.3 suites. With the OpenSSL engine the TLS 1.3 names here only switch TLS 1.3
         * on: the suite is BoringSSL's choice among the three it has, and neither the order nor the content of this list is enforced
         * between two BoringSSL peers.
         */
        val CIPHER_SUITES = listOf(
                "TLS_AES_256_GCM_SHA384",
                "TLS_AES_128_GCM_SHA256",
                "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256",
                "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256"
        )

        /**
         * The TLS protocol versions allowed by default, and the only ones a configuration can choose from. TLS 1.2 stays in the list so
         * that a peer which does not have TLS 1.3 yet can still connect, in either direction.
         *
         * This is the default and not the last word: [SslConfiguration.tlsVersions] and
         * [net.corda.nodeapi.internal.protonwrapper.netty.AMQPConfiguration.tlsVersions] decide for each connection.
         */
        val TLS_VERSIONS = listOf(TLS_1_3, TLS_1_2)

        /**
         * Returns what is wrong with a list of TLS protocol versions taken from configuration, or an empty list if it can be used.
         */
        fun validateTlsVersions(tlsVersions: List<String>): List<String> {
            val errors = mutableListOf<String>()
            if (tlsVersions.isEmpty()) {
                errors += "at least one TLS version is required"
            }
            val unsupported = tlsVersions - TLS_VERSIONS.toSet()
            if (unsupported.isNotEmpty()) {
                errors += "unsupported TLS version(s) $unsupported, the supported versions are $TLS_VERSIONS"
            }
            if (tlsVersions.toSet().size != tlsVersions.size) {
                errors += "TLS versions must not be repeated: $tlsVersions"
            }
            return errors
        }

        /** The hybrid key exchange group of TLS 1.3: X25519 together with ML-KEM-768. */
        const val HYBRID_KEY_EXCHANGE_GROUP = "X25519MLKEM768"

        /**
         * The key exchange groups which a connection on the OpenSSL engine offers and accepts by default, in order of preference.
         * The hybrid group is first, so two peers which both list it use it. The groups after it are the ones Netty lists when it is
         * told nothing, so a peer without the hybrid group connects as before, in one round trip.
         *
         * The JDK engine does not take this list. Java 17 has no setting for the groups of one connection, and the JDK builds without
         * the hybrid group would not know its name.
         *
         * This is the default: [SslConfiguration.tlsKeyExchangeGroups] and
         * [net.corda.nodeapi.internal.protonwrapper.netty.AMQPConfiguration.tlsKeyExchangeGroups] decide for each connection.
         */
        val TLS_KEY_EXCHANGE_GROUPS = listOf(HYBRID_KEY_EXCHANGE_GROUP, "x25519", "secp256r1", "secp384r1", "secp521r1")

        /**
         * The key exchange groups of a connection which requires the hybrid group. A peer which does not offer that group is refused:
         * there is no group the two ends share. This excludes every peer on TLS 1.2 as well, which has no hybrid group.
         */
        val TLS_KEY_EXCHANGE_GROUPS_HYBRID_ONLY = listOf(HYBRID_KEY_EXCHANGE_GROUP)

        const val SSL_HANDSHAKE_TIMEOUT_NAME = "Corda-SSLHandshakeTimeout"
        const val TRUST_MANAGER_FACTORY_NAME = "Corda-TrustManagerFactory"
        const val TRACE_NAME = "Corda-Trace"
        const val THREAD_POOL_NAME_NAME = "Corda-ThreadPoolName"
        /**
         * The key exchange groups of an acceptor or connector on the OpenSSL engine, separated by commas. Artemis has no such option:
         * the OpenSSL context factory of the node reads it.
         */
        const val KEY_EXCHANGE_GROUPS_NAME = "Corda-KeyExchangeGroups"

        // Turn on AMQP support, which needs the protocol jar on the classpath.
        // Unfortunately we cannot disable core protocol as artemis only uses AMQP for interop.
        // It does not use AMQP messages for its own messages e.g. topology and heartbeats.
        private const val P2P_PROTOCOLS = "CORE,AMQP"
        private const val RPC_PROTOCOLS = "CORE"

        private fun defaultArtemisOptions(hostAndPort: NetworkHostAndPort, protocols: String) = mapOf(
                // Basic TCP target details.
                TransportConstants.HOST_PROP_NAME to hostAndPort.host,
                TransportConstants.PORT_PROP_NAME to hostAndPort.port,
                TransportConstants.PROTOCOLS_PROP_NAME to protocols,
                TransportConstants.USE_GLOBAL_WORKER_POOL_PROP_NAME to (nodeSerializationEnv != null),
                // turn off direct delivery in Artemis - this is latency optimisation that can lead to
                //hick-ups under high load (CORDA-1336)
                TransportConstants.DIRECT_DELIVER to false)

        private fun SslConfiguration.addToTransportOptions(options: MutableMap<String, Any>) {
            // A configuration which is missing either store must never silently produce a plain-text transport.
            val keyStoreSupplier = requireNotNull(keyStore) { "A key store is required to create a TLS transport" }
            val trustStoreSupplier = requireNotNull(trustStore) { "A trust store is required to create a TLS transport" }
            options[TransportConstants.SSL_ENABLED_PROP_NAME] = true
            options[TransportConstants.NEED_CLIENT_AUTH_PROP_NAME] = true
            with(keyStoreSupplier) {
                path.requireOnDefaultFileSystem()
                options[TransportConstants.KEYSTORE_TYPE_PROP_NAME] = "JKS"
                options[TransportConstants.KEYSTORE_PATH_PROP_NAME] = path
                options[TransportConstants.KEYSTORE_PASSWORD_PROP_NAME] = get().password
            }
            with(trustStoreSupplier) {
                path.requireOnDefaultFileSystem()
                options[TransportConstants.TRUSTSTORE_TYPE_PROP_NAME] = "JKS"
                options[TransportConstants.TRUSTSTORE_PATH_PROP_NAME] = path
                options[TransportConstants.TRUSTSTORE_PASSWORD_PROP_NAME] = get().password
            }
            options[TransportConstants.SSL_PROVIDER] = if (useOpenSsl) TransportConstants.OPENSSL_PROVIDER else TransportConstants.DEFAULT_SSL_PROVIDER
            options[TransportConstants.ENABLED_PROTOCOLS_PROP_NAME] = tlsVersions.toTransportOption()
            if (useOpenSsl) {
                require(tlsKeyExchangeGroups.isNotEmpty()) { "At least one key exchange group is required to create a TLS transport" }
                options[KEY_EXCHANGE_GROUPS_NAME] = tlsKeyExchangeGroups.joinToString(",")
            }
            options[SSL_HANDSHAKE_TIMEOUT_NAME] = handshakeTimeout ?: DEFAULT_SSL_HANDSHAKE_TIMEOUT
        }

        private fun ClientRpcSslOptions.toTransportOptions() = mapOf(
                TransportConstants.SSL_ENABLED_PROP_NAME to true,
                TransportConstants.TRUSTSTORE_TYPE_PROP_NAME to trustStoreProvider,
                TransportConstants.TRUSTSTORE_PATH_PROP_NAME to trustStorePath,
                TransportConstants.TRUSTSTORE_PASSWORD_PROP_NAME to trustStorePassword)

        private fun BrokerRpcSslOptions.toTransportOptions() = mapOf(
                TransportConstants.SSL_ENABLED_PROP_NAME to true,
                TransportConstants.KEYSTORE_TYPE_PROP_NAME to "JKS",
                TransportConstants.KEYSTORE_PATH_PROP_NAME to keyStorePath,
                TransportConstants.KEYSTORE_PASSWORD_PROP_NAME to keyStorePassword,
                TransportConstants.NEED_CLIENT_AUTH_PROP_NAME to false)

        /**
         * P2P connections always use mutual TLS, there is no way to create a plain-text P2P acceptor.
         */
        fun p2pAcceptorTcpTransport(hostAndPort: NetworkHostAndPort,
                                    config: MutualSslConfiguration,
                                    maxMessageSize: Int,
                                    trustManagerFactory: TrustManagerFactory? = config.trustStore.get().let(::trustManagerFactory),
                                    threadPoolName: String = "P2PServer",
                                    trace: Boolean = false,
                                    remotingThreads: Int? = null): TransportConfiguration {
            val options = mutableMapOf<String, Any>()
            config.addToTransportOptions(options)
            return createAcceptorTransport(
                    hostAndPort,
                    P2P_PROTOCOLS,
                    options,
                    maxMessageSize,
                    trustManagerFactory,
                    true,
                    threadPoolName,
                    trace,
                    remotingThreads
            )
        }

        /**
         * P2P connections always use mutual TLS, there is no way to create a plain-text P2P connector.
         */
        fun p2pConnectorTcpTransport(hostAndPort: NetworkHostAndPort,
                                     config: MutualSslConfiguration,
                                     threadPoolName: String = "P2PClient",
                                     trace: Boolean = false,
                                     remotingThreads: Int? = null): TransportConfiguration {
            val options = mutableMapOf<String, Any>()
            config.addToTransportOptions(options)
            return createConnectorTransport(hostAndPort, P2P_PROTOCOLS, options, true, threadPoolName, trace, remotingThreads)
        }

        /**
         * Creates the acceptor which RPC clients connect to. This is server-side TLS only; clients are authenticated with a username
         * and password rather than a client certificate.
         *
         * @param config The key store to use for TLS. A `null` value explicitly selects a **plain-text** transport, over which RPC
         * usernames, passwords and data are sent unencrypted. Callers must not pass `null` unless TLS has been deliberately disabled.
         * @param tlsVersions The TLS protocol versions the acceptor allows. [BrokerRpcSslOptions] has no such setting, so the node passes
         * the versions of its own TLS configuration.
         */
        fun rpcAcceptorTcpTransport(hostAndPort: NetworkHostAndPort,
                                    config: BrokerRpcSslOptions?,
                                    maxMessageSize: Int,
                                    threadPoolName: String = "RPCServer",
                                    trace: Boolean = false,
                                    remotingThreads: Int? = null,
                                    tlsVersions: List<String> = TLS_VERSIONS): TransportConfiguration {
            val options = mutableMapOf<String, Any>()
            if (config != null) {
                config.keyStorePath.requireOnDefaultFileSystem()
                options.putAll(config.toTransportOptions())
                options[TransportConstants.ENABLED_PROTOCOLS_PROP_NAME] = tlsVersions.toTransportOption()
            }
            return createAcceptorTransport(hostAndPort, RPC_PROTOCOLS, options, maxMessageSize, null, config != null, threadPoolName, trace, remotingThreads)
        }

        /**
         * Creates the connector used by RPC clients. It offers every version in [TLS_VERSIONS]; the node's RPC acceptor decides which
         * of them is used.
         *
         * @param config The trust store to use for TLS. A `null` value explicitly selects a **plain-text** transport, which is only
         * suitable for connecting to a node which has not enabled RPC TLS.
         */
        fun rpcConnectorTcpTransport(hostAndPort: NetworkHostAndPort,
                                     config: ClientRpcSslOptions?,
                                     trace: Boolean = false,
                                     remotingThreads: Int? = null): TransportConfiguration {
            val options = mutableMapOf<String, Any>()
            if (config != null) {
                config.trustStorePath.requireOnDefaultFileSystem()
                options.putAll(config.toTransportOptions())
            }
            return createConnectorTransport(hostAndPort, RPC_PROTOCOLS, options, config != null, "RPCClient", trace, remotingThreads)
        }

        fun rpcInternalClientTcpTransport(hostAndPort: NetworkHostAndPort,
                                          config: SslConfiguration,
                                          threadPoolName: String = "Internal-RPCClient",
                                          trace: Boolean = false): TransportConfiguration {
            val options = mutableMapOf<String, Any>()
            config.addToTransportOptions(options)
            return createConnectorTransport(hostAndPort, RPC_PROTOCOLS, options, true, threadPoolName, trace, null)
        }

        fun rpcInternalAcceptorTcpTransport(hostAndPort: NetworkHostAndPort,
                                            config: SslConfiguration,
                                            maxMessageSize: Int,
                                            threadPoolName: String = "Internal-RPCServer",
                                            trace: Boolean = false,
                                            remotingThreads: Int? = null): TransportConfiguration {
            val options = mutableMapOf<String, Any>()
            config.addToTransportOptions(options)
            return createAcceptorTransport(
                    hostAndPort,
                    RPC_PROTOCOLS,
                    options,
                    maxMessageSize,
                    trustManagerFactory(requireNotNull(config.trustStore).get()),
                    true,
                    threadPoolName,
                    trace,
                    remotingThreads
            )
        }

        private fun createAcceptorTransport(hostAndPort: NetworkHostAndPort,
                                            protocols: String,
                                            options: MutableMap<String, Any>,
                                            maxMessageSize: Int,
                                            trustManagerFactory: TrustManagerFactory?,
                                            enableSSL: Boolean,
                                            threadPoolName: String,
                                            trace: Boolean,
                                            remotingThreads: Int?): TransportConfiguration {
            // Suppress core.server.lambda$channelActive$0 - AMQ224088 error from load balancer type connections
            options[TransportConstants.HANDSHAKE_TIMEOUT] = 0
            // ENT-16772: Artemis 2.57.0 introduced a hard limit (CoreFrameWithSizeLimitDecoder) on the size of a
            // single CORE protocol frame accepted on a connection once it has authenticated, defaulting to 128KiB.
            // This is a separate, new mechanism from Corda's own large-message threshold (maxMessageSize), which
            // decides whether a message is streamed as a "large message" or sent directly as a single frame. A
            // message under maxMessageSize that Corda sends directly (e.g. an RPC attachment upload) must also fit
            // under Artemis's own frame limit, or the connection is forcibly closed with "Frame size exceeded".
            // Tie the acceptor's limit directly to the same maxMessageSize Corda already uses, rather than a
            // separate hardcoded number, so the two can never drift out of sync again. A message Corda decides to
            // send directly (i.e. one under minLargeMessageSize = maxMessageSize + JOURNAL_HEADER_SIZE, see
            // P2PMessagingClient) is encoded on the wire as its payload plus Artemis's own CORE packet
            // header/metadata overhead, so the raw frame is always somewhat larger than the message body size.
            // Add the same JOURNAL_HEADER_SIZE margin already used for minLargeMessageSize/journal sizing here too,
            // so a message that is allowed to go out as a single frame is never rejected by this limit.
            options["coreMaxFrameSize"] = maxMessageSize + JOURNAL_HEADER_SIZE
            if (trustManagerFactory != null) {
                // NettyAcceptor only creates default TrustManagerFactorys with the provided trust store details. However, we need to use
                // more customised instances which use our revocation checkers, so we pass them in, to be picked up by Node(Open)SSLContextFactory.
                options[TRUST_MANAGER_FACTORY_NAME] = trustManagerFactory
            }
            return createTransport(
                    "net.corda.node.services.messaging.NodeNettyAcceptorFactory",
                    hostAndPort,
                    protocols,
                    options,
                    enableSSL,
                    threadPoolName,
                    trace,
                    remotingThreads
            )
        }

        private fun createConnectorTransport(hostAndPort: NetworkHostAndPort,
                                             protocols: String,
                                             options: MutableMap<String, Any>,
                                             enableSSL: Boolean,
                                             threadPoolName: String,
                                             trace: Boolean,
                                             remotingThreads: Int?): TransportConfiguration {
            if (enableSSL) {
                // This is required to stop Client checking URL address vs. Server provided certificate
                options[TransportConstants.VERIFY_HOST_PROP_NAME] = false
            }
            return createTransport(
                    CordaNettyConnectorFactory::class.java.name,
                    hostAndPort,
                    protocols,
                    options,
                    enableSSL,
                    threadPoolName,
                    trace,
                    remotingThreads
            )
        }

        private fun createTransport(className: String,
                                    hostAndPort: NetworkHostAndPort,
                                    protocols: String,
                                    options: MutableMap<String, Any>,
                                    enableSSL: Boolean,
                                    threadPoolName: String,
                                    trace: Boolean,
                                    remotingThreads: Int?): TransportConfiguration {
            options += defaultArtemisOptions(hostAndPort, protocols)
            if (enableSSL) {
                options[TransportConstants.ENABLED_CIPHER_SUITES_PROP_NAME] = CIPHER_SUITES.joinToString(",")
                // The callers which have a per-configuration list of TLS versions have already set it.
                options.putIfAbsent(TransportConstants.ENABLED_PROTOCOLS_PROP_NAME, TLS_VERSIONS.toTransportOption())
            }
            /**
             * ENT-14714
             * As of Artemis 2.44.0 - Artemis no longer interprets REMOTING_THREADS_PROPNAME=-1 as 'not set' and doesn't default it to
             * whatever value Artemis deems fit. To express 'not set' just don't add it to the options at all and then Artemis WILL default
             * it. Here, REMOTING_THREADS_PROPNAME is only set if there's a value to give to it.
             */
            when {
                remotingThreads != null -> options[TransportConstants.REMOTING_THREADS_PROPNAME] = remotingThreads
                nodeSerializationEnv == null -> options[TransportConstants.REMOTING_THREADS_PROPNAME] = 1
            }
            options[THREAD_POOL_NAME_NAME] = threadPoolName
            options[TRACE_NAME] = trace
            return TransportConfiguration(className, options)
        }
    }
}

private fun List<String>.toTransportOption(): String {
    require(isNotEmpty()) { "At least one TLS version is required to create a TLS transport" }
    return joinToString(",")
}
