package net.corda.node.services.messaging

import io.netty.handler.ssl.SslContext
import io.netty.handler.ssl.SslContextBuilder
import io.netty.handler.ssl.SslProvider
import net.corda.core.utilities.contextLogger
import net.corda.nodeapi.internal.ArtemisTcpTransport.Companion.KEY_EXCHANGE_GROUPS_NAME
import net.corda.nodeapi.internal.ArtemisTcpTransport.Companion.TRUST_MANAGER_FACTORY_NAME
import net.corda.nodeapi.internal.protonwrapper.netty.createAndInitSslContext
import net.corda.nodeapi.internal.protonwrapper.netty.keyExchangeGroups
import org.apache.activemq.artemis.core.remoting.impl.ssl.DefaultOpenSSLContextFactory
import org.apache.activemq.artemis.core.remoting.impl.ssl.DefaultSSLContextFactory
import org.apache.activemq.artemis.core.remoting.impl.ssl.SSLSupport
import org.apache.activemq.artemis.spi.core.remoting.ssl.SSLContextConfig
import org.apache.activemq.artemis.utils.ClassloadingUtil
import java.io.File
import java.io.InputStream
import java.net.MalformedURLException
import java.net.URL
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

class NodeSSLContextFactory : DefaultSSLContextFactory() {
    override fun getSSLContext(config: SSLContextConfig, additionalOpts: Map<String, Any>): SSLContext {
        val trustManagerFactory = additionalOpts[TRUST_MANAGER_FACTORY_NAME] as TrustManagerFactory?
        return if (trustManagerFactory != null) {
            createAndInitSslContext(loadKeyManagerFactory(config), trustManagerFactory)
        } else {
            super.getSSLContext(config, additionalOpts)
        }
    }

    override fun getPriority(): Int {
        // We make sure this factory is the one that's chosen, so any sufficiently large value will do.
        return 15
    }
}


class NodeOpenSSLContextFactory : DefaultOpenSSLContextFactory() {
    private companion object {
        private val log = contextLogger()
    }

    override fun getServerSslContext(config: SSLContextConfig, additionalOpts: Map<String, Any>): SslContext {
        val trustManagerFactory = additionalOpts[TRUST_MANAGER_FACTORY_NAME] as TrustManagerFactory?
        return if (trustManagerFactory != null) {
            val builder = SslContextBuilder
                    .forServer(loadKeyManagerFactory(config))
                    .sslProvider(SslProvider.OPENSSL)
                    .trustManager(trustManagerFactory)
            additionalOpts.keyExchangeGroups()?.let { builder.keyExchangeGroups(it) }
            builder.build()
        } else {
            super.getServerSslContext(config, additionalOpts)
        }
    }

    /**
     * Artemis builds the context of a connector without any way to give it a Netty option, and the list of key exchange groups is
     * one. A connector which has a list therefore gets its context here, built as Artemis builds it for what Corda's connectors
     * configure: a key store and a trust store. A connector which is configured with anything else Artemis offers for the context
     * (a trust manager plugin, trust-all, revocation settings, a key alias) is left to Artemis, with Netty's default groups. Since
     * Netty 4.1.142 these are the hybrid group and the classical groups after it, so such a connector does not require the hybrid
     * group even when its list does.
     */
    override fun getClientSslContext(config: SSLContextConfig, additionalOpts: Map<String, Any>): SslContext {
        val keyExchangeGroups = additionalOpts.keyExchangeGroups() ?: return super.getClientSslContext(config, additionalOpts)
        if (config.hasSettingsOnlyArtemisHandles()) {
            log.warn("The key exchange groups $keyExchangeGroups are not applied to a connector whose TLS settings need Artemis to " +
                    "build the TLS context. It offers the default groups of Netty.")
            return super.getClientSslContext(config, additionalOpts)
        }
        val trustManagerFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        trustManagerFactory.init(loadKeystore(config.truststoreProvider, config.truststoreType, config.truststorePath, config.truststorePassword))
        return SslContextBuilder
                .forClient()
                .sslProvider(SslProvider.OPENSSL)
                .trustManager(trustManagerFactory)
                .keyManager(loadKeyManagerFactory(config))
                .keyExchangeGroups(keyExchangeGroups)
                .build()
    }

    private fun SSLContextConfig.hasSettingsOnlyArtemisHandles(): Boolean {
        val settings = listOf(trustManagerFactoryPlugin, crlPath, crcOptions, ocspResponderURL, keystoreAlias)
        return settings.any { it != null } || isTrustAll || truststorePath.isNullOrEmpty()
    }

    private fun Map<String, Any>.keyExchangeGroups(): List<String>? {
        return (this[KEY_EXCHANGE_GROUPS_NAME] as String?)?.split(",")?.map(String::trim)?.filter(String::isNotEmpty)?.takeIf { it.isNotEmpty() }
    }

    override fun getPriority(): Int {
        // We make sure this factory is the one that's chosen, so any sufficiently large value will do.
        return 15
    }
}


private fun loadKeyManagerFactory(config: SSLContextConfig): KeyManagerFactory {
    val keyStore = loadKeystore(config.keystoreProvider, config.keystoreType, config.keystorePath, config.keystorePassword)
    val keyManagerFactory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
    keyManagerFactory.init(keyStore, config.keystorePassword?.toCharArray())
    return keyManagerFactory
}


/**
 * This is a copy of [SSLSupport.loadKeystore] so that we can use the [NodeSSLContextFactory] and
 * maintain keystore loading with the correct [keystoreProvider].
 */
private fun loadKeystore(
        keystoreProvider: String?,
        keystoreType: String,
        keystorePath: String?,
        keystorePassword: String?
) : KeyStore {
    val keyStore = keystoreProvider?.let { KeyStore.getInstance(keystoreType, it) } ?: KeyStore.getInstance(keystoreType)
    var inputStream : InputStream? = null
    try {
        if (!keystorePath.isNullOrEmpty()) {
            val keystoreURL = validateStoreURL(keystorePath)
            inputStream = keystoreURL.openStream()
        }
        keyStore.load(inputStream, keystorePassword?.toCharArray())
    } finally {
        inputStream?.closeQuietly()
    }
    return keyStore
}


/**
 * This is a copy of [SSLSupport.validateStoreURL] so we can have a full copy of
 * [SSLSupport.loadKeystore].
 */
private fun validateStoreURL(storePath: String): URL {
    return try {
        URL(storePath)
    } catch (e: MalformedURLException) {
        val file = File(storePath)
        if (file.exists() && file.isFile) {
            file.toURI().toURL()
        } else {
            ClassloadingUtil.findResource(storePath)
        }
    }
}

/**
 * This is an inline function for [InputStream] so it can be closed and
 * ignore an exception.
 */
private fun InputStream?.closeQuietly() {
    try {
        this?.close()
    }
    catch ( ex : Exception ) {
        // quietly absorb problems
    }
}
