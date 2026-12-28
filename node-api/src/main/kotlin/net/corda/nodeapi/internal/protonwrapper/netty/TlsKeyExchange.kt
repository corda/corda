package net.corda.nodeapi.internal.protonwrapper.netty

import io.netty.handler.ssl.OpenSslContextOption
import io.netty.handler.ssl.ReferenceCountedOpenSslEngine
import io.netty.handler.ssl.SslContextBuilder
import net.corda.nodeapi.internal.ArtemisTcpTransport
import org.slf4j.LoggerFactory
import java.lang.reflect.Method
import java.security.cert.CertificateException
import javax.net.ssl.SSLEngine

private val log = LoggerFactory.getLogger("net.corda.nodeapi.internal.protonwrapper.netty.TlsKeyExchange")

/**
 * What the handshake log lines print for the key exchange group when the TLS engine cannot tell which group it used.
 *
 * The log lines call the key exchange group "named group", which is the term of the TLS specification. The word "key" is avoided in
 * them: the check for leaked passwords which the tests run over the log takes it for the start of a secret.
 */
const val UNKNOWN_KEY_EXCHANGE_GROUP = "unknown"

/**
 * Sets the key exchange groups which the engines of an OpenSSL context offer and accept, in order of preference. Without this Netty
 * uses its own list. Up to Netty 4.1.141 that list did not have the hybrid group. Since Netty 4.1.142 it has the hybrid group first
 * and the classical groups after it, so it never refuses a peer for the lack of the hybrid group. The option has no effect on a JDK
 * context.
 */
fun SslContextBuilder.keyExchangeGroups(groups: List<String>): SslContextBuilder {
    require(groups.isNotEmpty()) { "At least one key exchange group is required" }
    return option(OpenSslContextOption.GROUPS, groups.toTypedArray())
}

/**
 * The key exchange group which the handshake of this engine negotiated, as the engine names it, for example "X25519MLKEM768" or
 * "X25519". It is `null` when the engine cannot tell.
 *
 * Only the OpenSSL engine can tell. Java 17 has no API for the group, so the result is always `null` for the JDK engine.
 */
fun SSLEngine.negotiatedKeyExchangeGroup(): String? {
    if (this !is ReferenceCountedOpenSslEngine) return null
    val getGroupName = TcNative.getGroupName ?: return null
    // The engine frees its native object under its own lock, so holding the lock keeps the pointer valid for the call.
    return synchronized(this) {
        val ssl = sslPointer()
        if (ssl == 0L) {
            null
        } else {
            try {
                getGroupName.invoke(null, ssl) as String?
            } catch (e: ReflectiveOperationException) {
                log.debug("Could not read the negotiated key exchange group", e)
                null
            }
        }
    }
}

/**
 * Netty does not pass on the negotiated group, but its native library can report it. The library's Java classes are on the class
 * path at run time only, and older versions (2.0.74, for one) do not have the method, so it is looked up by name.
 */
private object TcNative {
    val getGroupName: Method? = try {
        Class.forName("io.netty.internal.tcnative.SSL").getMethod("getGroupName", Long::class.javaPrimitiveType)
    } catch (e: ReflectiveOperationException) {
        log.info("This version of netty-tcnative cannot report the key exchange group of a TLS connection: $e")
        null
    } catch (e: LinkageError) {
        log.info("This version of netty-tcnative cannot report the key exchange group of a TLS connection: $e")
        null
    }
}

/**
 * Whether a failed TLS handshake is about a certificate: this end has rejected the certificate of the peer, or the peer has said
 * with its alert that it rejects the certificate of this end. Such a failure says nothing about key exchange groups.
 *
 * The TLS engines give no more than a text for the alert of a peer. The alerts about certificates have "certificate" in their
 * names, on the JDK engine ("bad_certificate") and on the OpenSSL engine ("SSLV3_ALERT_BAD_CERTIFICATE",
 * "CERTIFICATE_VERIFY_FAILED"), with one exception, "unknown_ca".
 */
internal fun isCertificateFailure(cause: Throwable): Boolean {
    if (generateSequence(cause) { it.cause }.take(MAX_CAUSES).any { it is CertificateException }) return true
    val message = cause.message?.lowercase() ?: return false
    return "certificate" in message || "unknown_ca" in message
}

private const val MAX_CAUSES = 10

/** Whether a connection with these key exchange groups refuses every peer which does not offer the hybrid group. */
fun List<String>.requireHybridKeyExchange(): Boolean = this == ArtemisTcpTransport.TLS_KEY_EXCHANGE_GROUPS_HYBRID_ONLY
