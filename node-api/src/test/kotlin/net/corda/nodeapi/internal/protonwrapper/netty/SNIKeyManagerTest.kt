package net.corda.nodeapi.internal.protonwrapper.netty

import net.corda.core.identity.CordaX500Name
import net.corda.coretesting.internal.configureTestSSL
import net.corda.nodeapi.internal.config.CertificateStore
import net.corda.nodeapi.internal.crypto.X509Utilities.CORDA_CLIENT_TLS
import org.junit.Test
import javax.net.ssl.X509ExtendedKeyManager
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SNIKeyManagerTest {
    private val legalName = CordaX500Name("Test", "London", "GB")
    private val keyStore = configureTestSSL(legalName).keyStore.get()

    private fun keyManager(sourceX500Name: String?): SNIKeyManager {
        val amqpConfig = object : AMQPConfiguration {
            override val keyStore: CertificateStore = this@SNIKeyManagerTest.keyStore
            override val trustStore: CertificateStore get() = throw UnsupportedOperationException()
            override val maxMessageSize: Int = 1024
            override val sourceX500Name: String? = sourceX500Name
        }
        val wrapped = keyManagerFactory(keyStore).keyManagers.filterIsInstance<X509ExtendedKeyManager>().single()
        return SNIKeyManager(wrapped, amqpConfig)
    }

    /**
     * A TLS 1.3 server may leave the certificate authorities out of its certificate request, and the JDK then asks the key manager
     * with null issuers. The socket or engine may be null too.
     */
    @Test(timeout = 300_000)
    fun `client alias is chosen when the server names no certificate authorities`() {
        val keyManager = keyManager(legalName.toString())
        assertEquals(CORDA_CLIENT_TLS, keyManager.chooseEngineClientAlias(arrayOf("EC"), null, null))
        assertEquals(CORDA_CLIENT_TLS, keyManager.lastAlias)
        assertEquals(CORDA_CLIENT_TLS, keyManager.chooseClientAlias(arrayOf("EC"), null, null))
        assertEquals(CORDA_CLIENT_TLS, keyManager.chooseClientAlias(null, null, null))
    }

    @Test(timeout = 300_000)
    fun `no client alias is chosen for a legal name which is not in the key store`() {
        val keyManager = keyManager(CordaX500Name("Other", "London", "GB").toString())
        assertNull(keyManager.chooseEngineClientAlias(arrayOf("EC"), null, null))
        assertNull(keyManager.lastAlias)
    }
}
