package net.corda.nodeapi.internal.protonwrapper.netty

import net.corda.nodeapi.internal.ArtemisTcpTransport
import org.slf4j.Logger
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import javax.net.ssl.TrustManager

/**
 * What the first message of a TLS client, the ClientHello, says about the key exchange: the named groups the client offers, in its
 * order of preference, and whether it offers TLS 1.3. The ClientHello is not encrypted, so this can be read without any key.
 */
internal data class ClientHelloOffer(val namedGroups: List<String>, val offersTls13: Boolean) {
    /** The hybrid group is a group of TLS 1.3 only, so a client which lists it without offering TLS 1.3 cannot use it. */
    val offersHybridGroup: Boolean get() = offersTls13 && ArtemisTcpTransport.HYBRID_KEY_EXCHANGE_GROUP in namedGroups
}

/**
 * Reads the named groups and the protocol versions out of the TLS records which a client writes first. It reads nothing else, and
 * it does not check that the rest of the message is valid.
 */
@Suppress("MagicNumber")
internal object ClientHelloReader {
    private const val RECORD_HEADER_LENGTH = 5
    private const val RECORD_HANDSHAKE = 22
    private const val HANDSHAKE_HEADER_LENGTH = 4
    private const val HANDSHAKE_CLIENT_HELLO = 1
    private const val CLIENT_VERSION_AND_RANDOM_LENGTH = 2 + 32
    private const val EXTENSION_SUPPORTED_GROUPS = 10
    private const val EXTENSION_SUPPORTED_VERSIONS = 43
    private const val TLS_1_3 = 0x0304

    private val GROUP_NAMES = mapOf(
            0x0017 to "secp256r1", 0x0018 to "secp384r1", 0x0019 to "secp521r1", 0x001d to "x25519", 0x001e to "x448",
            0x0100 to "ffdhe2048", 0x0101 to "ffdhe3072", 0x0102 to "ffdhe4096", 0x0103 to "ffdhe6144", 0x0104 to "ffdhe8192",
            0x0200 to "MLKEM512", 0x0201 to "MLKEM768", 0x0202 to "MLKEM1024",
            0x11eb to "SecP256r1MLKEM768", 0x11ec to ArtemisTcpTransport.HYBRID_KEY_EXCHANGE_GROUP, 0x11ed to "SecP384r1MLKEM1024"
    )

    /** The name of a named group, or its number for a group this class has no name for. */
    fun groupName(codePoint: Int): String = GROUP_NAMES[codePoint] ?: "0x%04x".format(codePoint)

    private class Reader(private val bytes: ByteArray, private var position: Int = 0, private val limit: Int = bytes.size) {
        val remaining: Int get() = limit - position

        fun u8(): Int {
            require(remaining >= 1) { "The ClientHello is cut short" }
            return bytes[position++].toInt() and 0xff
        }

        fun u16(): Int = (u8() shl 8) or u8()

        fun u24(): Int = (u8() shl 16) or u16()

        fun skip(count: Int) {
            require(count in 0..remaining) { "The ClientHello is cut short" }
            position += count
        }

        fun slice(length: Int): Reader {
            require(length in 0..remaining) { "The ClientHello is cut short" }
            return Reader(bytes, position, position + length).also { position += length }
        }

        /** The rest of this reader as a list of numbers of two bytes each. */
        fun u16List(): List<Int> {
            val list = mutableListOf<Int>()
            while (remaining > 0) list += u16()
            return list
        }

        fun copyTo(out: ByteArrayOutputStream, length: Int) {
            require(length in 0..remaining) { "The ClientHello is cut short" }
            out.write(bytes, position, length)
            position += length
        }
    }

    /**
     * @param records The bytes a TLS client wrote before it read anything.
     * @throws IllegalArgumentException if the bytes do not start with a ClientHello, or the ClientHello is cut short.
     */
    fun read(records: ByteArray): ClientHelloOffer {
        // A handshake message may be split over several records, so the records are joined first.
        val handshake = ByteArrayOutputStream()
        val recordReader = Reader(records)
        while (recordReader.remaining >= RECORD_HEADER_LENGTH) {
            val type = recordReader.u8()
            recordReader.skip(2)
            val length = recordReader.u16()
            if (type == RECORD_HANDSHAKE) recordReader.copyTo(handshake, length) else recordReader.skip(length)
        }
        val message = Reader(handshake.toByteArray())
        require(message.remaining >= HANDSHAKE_HEADER_LENGTH && message.u8() == HANDSHAKE_CLIENT_HELLO) {
            "The bytes do not start with a ClientHello"
        }
        return readClientHello(message.slice(message.u24()))
    }

    private fun readClientHello(body: Reader): ClientHelloOffer {
        body.skip(CLIENT_VERSION_AND_RANDOM_LENGTH)
        // The session id, the cipher suites and the compression methods.
        body.skip(body.u8())
        body.skip(body.u16())
        body.skip(body.u8())
        // A ClientHello without extensions ends here. It offers neither named groups nor TLS 1.3.
        if (body.remaining == 0) return ClientHelloOffer(emptyList(), false)
        val groups = mutableListOf<String>()
        var offersTls13 = false
        val extensions = body.slice(body.u16())
        while (extensions.remaining > 0) {
            val type = extensions.u16()
            val extension = extensions.slice(extensions.u16())
            when (type) {
                EXTENSION_SUPPORTED_GROUPS -> groups += extension.slice(extension.u16()).u16List().map(::groupName)
                EXTENSION_SUPPORTED_VERSIONS -> offersTls13 = offersTls13 || TLS_1_3 in extension.slice(extension.u8()).u16List()
            }
        }
        return ClientHelloOffer(groups, offersTls13)
    }
}

/**
 * The answer of [JdkHybridGroupCheck].
 *
 * @property offersHybridGroup Whether the TLS engine of the JDK offers the hybrid group together with TLS 1.3.
 * @property failed Whether the check could not find out. [offersHybridGroup] is `false` then.
 * @property message The line for the log.
 */
class JdkHybridGroupCheckResult(val offersHybridGroup: Boolean, val failed: Boolean, val message: String) {
    /** Writes the answer at info level, and a failed check at warn level. */
    fun logTo(log: Logger) {
        if (failed) log.warn(message) else log.info(message)
    }
}

/**
 * Checks, when a node or firewall starts, whether the TLS engine of the running JDK offers the hybrid key exchange group
 * [ArtemisTcpTransport.HYBRID_KEY_EXCHANGE_GROUP].
 *
 * The groups of the JDK engine are not something Corda chooses: they come with the JDK build and its settings. Java 17 has no API
 * which lists them, and comparing version numbers would be wrong for a build which gets the group later. So the check asks the
 * engine itself: a client engine with the TLS versions and cipher suites of the node writes its ClientHello into a buffer, without
 * any peer, and the check reads the groups in it. This follows the system property `jdk.tls.namedGroups`, disabled algorithms and
 * a disabled TLS 1.3, which a look at the API of later Java versions would not.
 *
 * The answer says what the engine offers. It does not say what any connection uses: a connection uses the hybrid group only when
 * the peer offers it as well, and no JDK up to Java 27 reports the group which a connection negotiated. The check changes
 * nothing, and nothing is refused because of its answer.
 *
 * Only the JDK engine is checked. A connection on the OpenSSL engine gets its groups from Corda and reports the negotiated group
 * itself, see [negotiatedKeyExchangeGroup].
 */
object JdkHybridGroupCheck {
    /**
     * The JDK reads its named groups from this system property when the TLS classes are loaded. A value which names no group that
     * the JDK supports makes that loading fail with an [Error], and no connection on the JDK engine can be made in the JVM
     * afterwards.
     */
    private const val JDK_NAMED_GROUPS_PROPERTY = "jdk.tls.namedGroups"
    private const val ENGINE_BUFFER_SIZE = 32 * 1024

    /**
     * Runs the check and writes its answer to [log]: at info level when there is an answer, at warn level when the check failed.
     * It never throws.
     *
     * The lines do not use the word "key": the check for leaked passwords which the tests run over the log takes it for the start
     * of a secret. They call the group a "named group", which is the term of the TLS specification.
     */
    fun logResult(log: Logger, tlsVersions: List<String> = ArtemisTcpTransport.TLS_VERSIONS): JdkHybridGroupCheckResult {
        return check(tlsVersions).also { it.logTo(log) }
    }

    /**
     * Runs the check. It never throws: a failure is part of the answer.
     *
     * @param tlsVersions The TLS versions of the connections the answer is for.
     * @param clientHello Writes the ClientHello of a client engine. Tests replace it.
     */
    // An Error is caught on purpose: that is how the JDK reports a named groups property it cannot use, and the node should say
    // so in its log rather than stop with a stack trace which does not name the property.
    @Suppress("TooGenericExceptionCaught")
    fun check(tlsVersions: List<String> = ArtemisTcpTransport.TLS_VERSIONS,
              clientHello: (List<String>) -> ByteArray = { jdkClientHello(it) }): JdkHybridGroupCheckResult {
        val group = ArtemisTcpTransport.HYBRID_KEY_EXCHANGE_GROUP
        val engine = "Java TLS engine of this JVM (${System.getProperty("java.vendor")} ${System.getProperty("java.version")})"
        val offer = try {
            ClientHelloReader.read(clientHello(tlsVersions))
        } catch (e: Throwable) {
            if (e is VirtualMachineError) throw e
            return JdkHybridGroupCheckResult(false, true, "Could not check whether the $engine offers the hybrid named group " +
                    "$group: ${describe(e)}.${namedGroupsPropertyHint()}")
        }
        val offered = "Named groups offered: ${offer.namedGroups}."
        val message = when {
            offer.offersHybridGroup -> "The $engine offers the hybrid named group $group with ${ArtemisTcpTransport.TLS_1_3}. " +
                    "This is what the engine offers, not what a connection uses: a connection uses the group only when the peer " +
                    "offers it as well, and the Java engine does not report the named group of a connection. $offered " +
                    "A list of named groups can be set for one connection on this JDK: ${hasSetNamedGroups()}."
            !offer.offersTls13 -> "The $engine does not offer ${ArtemisTcpTransport.TLS_1_3} when it is limited to the TLS versions " +
                    "$tlsVersions, and the hybrid named group $group exists in ${ArtemisTcpTransport.TLS_1_3} only. " +
                    "No connection on this engine can use the group. $offered"
            else -> "The $engine does not offer the hybrid named group $group. No connection on this engine can use the group. " +
                    "$offered${namedGroupsPropertyNote()}"
        }
        return JdkHybridGroupCheckResult(offer.offersHybridGroup, false, message)
    }

    private fun describe(e: Throwable): String = generateSequence(e) { it.cause }.take(MAX_CAUSES).joinToString(", caused by ")

    private const val MAX_CAUSES = 4

    private fun namedGroupsPropertyNote(): String {
        val value = System.getProperty(JDK_NAMED_GROUPS_PROPERTY) ?: return ""
        return " The system property $JDK_NAMED_GROUPS_PROPERTY is set to \"$value\", and the engine offers no group outside it."
    }

    private fun namedGroupsPropertyHint(): String {
        val value = System.getProperty(JDK_NAMED_GROUPS_PROPERTY) ?: return ""
        return " The system property $JDK_NAMED_GROUPS_PROPERTY is set to \"$value\". If it names no group which this JDK supports, " +
                "no TLS connection on the Java engine can be made."
    }

    /**
     * Whether the JDK has `SSLParameters.setNamedGroups`, which is how the groups of one connection are set from Java 20. Java 17
     * does not have it, so there the groups can only be set for the whole JVM.
     */
    private fun hasSetNamedGroups(): Boolean = SSLParameters::class.java.methods.any { it.name == "setNamedGroups" }

    /**
     * The first records of a client engine of the JDK which has the given TLS versions and the cipher suites of Corda. The engine
     * gets no keys and no trusted certificates: they are not needed to say hello, and the check should not read any file.
     */
    private fun jdkClientHello(tlsVersions: List<String>): ByteArray {
        val context = SSLContext.getInstance("TLS")
        context.init(arrayOf<KeyManager>(), arrayOf<TrustManager>(), null)
        val engine = context.createSSLEngine()
        engine.useClientMode = true
        engine.enabledProtocols = tlsVersions.toTypedArray()
        engine.enabledCipherSuites = ArtemisTcpTransport.CIPHER_SUITES.toTypedArray()
        try {
            engine.beginHandshake()
            val out = ByteBuffer.allocate(maxOf(engine.session.packetBufferSize, ENGINE_BUFFER_SIZE))
            engine.wrap(ByteBuffer.allocate(0), out)
            out.flip()
            return ByteArray(out.remaining()).also { out.get(it) }
        } finally {
            engine.closeOutbound()
        }
    }
}
