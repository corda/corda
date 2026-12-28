package net.corda.nodeapi.internal.protonwrapper.netty

import net.corda.nodeapi.internal.ArtemisTcpTransport
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatIllegalArgumentException
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.slf4j.Logger
import java.io.ByteArrayOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JdkHybridGroupCheckTest {
    private companion object {
        const val HYBRID = 0x11ec
        const val X25519 = 0x001d
        const val SECP256R1 = 0x0017
        const val TLS_1_3 = 0x0304
        const val TLS_1_2 = 0x0303
        const val RECORD_HANDSHAKE = 22
        const val RECORD_CHANGE_CIPHER_SPEC = 20
        const val CLIENT_HELLO = 1
        const val SERVER_HELLO = 2
        const val SUPPORTED_GROUPS = 10
        const val SUPPORTED_VERSIONS = 43
        const val SERVER_NAME = 0

        fun ByteArrayOutputStream.u8(value: Int) = write(value)
        fun ByteArrayOutputStream.u16(value: Int) {
            u8(value shr 8)
            u8(value and 0xff)
        }

        fun bytes(block: ByteArrayOutputStream.() -> Unit): ByteArray = ByteArrayOutputStream().apply(block).toByteArray()

        fun extension(type: Int, content: ByteArray): ByteArray = bytes {
            u16(type)
            u16(content.size)
            write(content)
        }

        fun supportedGroups(groups: List<Int>): ByteArray = extension(SUPPORTED_GROUPS, bytes {
            u16(groups.size * 2)
            groups.forEach { u16(it) }
        })

        fun supportedVersions(versions: List<Int>): ByteArray = extension(SUPPORTED_VERSIONS, bytes {
            u8(versions.size * 2)
            versions.forEach { u16(it) }
        })

        /** A handshake message with a ClientHello body which has the given extensions, or none at all for `null`. */
        fun handshakeMessage(extensions: List<ByteArray>?, type: Int = CLIENT_HELLO): ByteArray {
            val body = bytes {
                u16(TLS_1_2)
                write(ByteArray(32) { it.toByte() })
                // A session id of 32 bytes, as a TLS 1.3 client sends for compatibility.
                u8(32)
                write(ByteArray(32))
                // Two cipher suites and the one compression method.
                u16(4)
                u16(0x1302)
                u16(0xc02b)
                u8(1)
                u8(0)
                if (extensions != null) {
                    u16(extensions.sumOf { it.size })
                    extensions.forEach { write(it) }
                }
            }
            return bytes {
                u8(type)
                u8(body.size shr 16)
                u16(body.size and 0xffff)
                write(body)
            }
        }

        fun record(fragment: ByteArray, type: Int = RECORD_HANDSHAKE): ByteArray = bytes {
            u8(type)
            u16(TLS_1_2)
            u16(fragment.size)
            write(fragment)
        }

        fun clientHello(groups: List<Int>?, versions: List<Int>?): ByteArray {
            // The server name comes first so that the reader has to step over an extension it does not read.
            val extensions = listOfNotNull(
                    extension(SERVER_NAME, ByteArray(7)),
                    groups?.let(::supportedGroups),
                    versions?.let(::supportedVersions)
            )
            return record(handshakeMessage(extensions))
        }

        fun resourceHex(name: String): ByteArray {
            val text = JdkHybridGroupCheckTest::class.java.getResource(name)!!.readText().filterNot(Char::isWhitespace)
            return text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        }
    }

    @Test(timeout = 300_000)
    fun `reads the groups in the order of the client and sees TLS 1_3`() {
        val offer = ClientHelloReader.read(clientHello(listOf(HYBRID, X25519, SECP256R1), listOf(TLS_1_3, TLS_1_2)))
        assertEquals(listOf("X25519MLKEM768", "x25519", "secp256r1"), offer.namedGroups)
        assertTrue(offer.offersTls13)
        assertTrue(offer.offersHybridGroup)
    }

    @Test(timeout = 300_000)
    fun `a client without the hybrid group does not offer it`() {
        val offer = ClientHelloReader.read(clientHello(listOf(X25519, SECP256R1), listOf(TLS_1_3, TLS_1_2)))
        assertEquals(listOf("x25519", "secp256r1"), offer.namedGroups)
        assertTrue(offer.offersTls13)
        assertFalse(offer.offersHybridGroup)
    }

    @Test(timeout = 300_000)
    fun `a client which lists the hybrid group without TLS 1_3 does not offer it`() {
        val withoutTls13 = ClientHelloReader.read(clientHello(listOf(HYBRID, X25519), listOf(TLS_1_2)))
        assertFalse(withoutTls13.offersTls13)
        assertFalse(withoutTls13.offersHybridGroup)
        // A client which knows TLS 1.2 only does not send the list of versions at all.
        val withoutVersions = ClientHelloReader.read(clientHello(listOf(HYBRID, X25519), null))
        assertFalse(withoutVersions.offersTls13)
        assertFalse(withoutVersions.offersHybridGroup)
    }

    @Test(timeout = 300_000)
    fun `a ClientHello without groups or without extensions offers no group`() {
        val withoutGroups = ClientHelloReader.read(clientHello(null, listOf(TLS_1_3)))
        assertEquals(emptyList(), withoutGroups.namedGroups)
        assertTrue(withoutGroups.offersTls13)
        val withoutExtensions = ClientHelloReader.read(record(handshakeMessage(null)))
        assertEquals(ClientHelloOffer(emptyList(), false), withoutExtensions)
    }

    @Test(timeout = 300_000)
    fun `a group without a name is reported by its number`() {
        val offer = ClientHelloReader.read(clientHello(listOf(0x4a4a, X25519), listOf(TLS_1_3)))
        assertEquals(listOf("0x4a4a", "x25519"), offer.namedGroups)
    }

    @Test(timeout = 300_000)
    fun `reads a ClientHello which is split over records, and steps over other records`() {
        val message = handshakeMessage(listOf(supportedGroups(listOf(HYBRID, X25519)), supportedVersions(listOf(TLS_1_3))))
        val records = record(message.copyOfRange(0, 50)) +
                record(byteArrayOf(1), RECORD_CHANGE_CIPHER_SPEC) +
                record(message.copyOfRange(50, message.size))
        val offer = ClientHelloReader.read(records)
        assertEquals(listOf("X25519MLKEM768", "x25519"), offer.namedGroups)
        assertTrue(offer.offersHybridGroup)
    }

    @Test(timeout = 300_000)
    fun `bytes which are not a whole ClientHello are refused`() {
        val hello = clientHello(listOf(HYBRID, X25519), listOf(TLS_1_3))
        assertThatIllegalArgumentException().isThrownBy { ClientHelloReader.read(ByteArray(0)) }
        assertThatIllegalArgumentException().isThrownBy { ClientHelloReader.read(hello.copyOfRange(0, hello.size - 3)) }
        assertThatIllegalArgumentException().isThrownBy { ClientHelloReader.read(record(hello.copyOfRange(5, hello.size - 3))) }
        assertThatIllegalArgumentException().isThrownBy { ClientHelloReader.read(record(handshakeMessage(emptyList(), SERVER_HELLO))) }
    }

    @Test(timeout = 300_000)
    fun `reads the ClientHello of a JDK which has the hybrid group`() {
        // Written by Temurin 27.0.1.1 with the TLS versions and cipher suites of Corda and no setting of the groups.
        val offer = ClientHelloReader.read(resourceHex("client-hello-temurin-27.0.1.1.hex"))
        assertEquals(listOf("X25519MLKEM768", "x25519", "secp256r1", "secp384r1", "secp521r1", "x448", "ffdhe2048", "ffdhe3072",
                "ffdhe4096"), offer.namedGroups)
        assertTrue(offer.offersTls13)
        assertTrue(offer.offersHybridGroup)
    }

    @Test(timeout = 300_000)
    fun `the check of the running JDK gives an answer which agrees with its message`() {
        val result = JdkHybridGroupCheck.check()
        assertFalse(result.failed, result.message)
        assertThat(result.message).contains("Named groups offered: [").contains("x25519").contains(System.getProperty("java.version"))
        // Whether the JDK of the test run has the group is not for this test to say, only that answer and message agree.
        if (result.offersHybridGroup) {
            assertThat(result.message).contains("offers the hybrid named group X25519MLKEM768 with TLSv1.3")
        } else {
            assertThat(result.message).contains("does not offer the hybrid named group X25519MLKEM768.")
        }
    }

    @Test(timeout = 300_000)
    fun `the running JDK does not offer the group to connections which are limited to TLS 1_2`() {
        val result = JdkHybridGroupCheck.check(listOf(ArtemisTcpTransport.TLS_1_2))
        assertFalse(result.failed, result.message)
        assertFalse(result.offersHybridGroup)
        assertThat(result.message).contains("does not offer TLSv1.3 when it is limited to the TLS versions [TLSv1.2]")
    }

    @Test(timeout = 300_000)
    fun `the message of a JDK with the group says that this is an offer and not what a connection uses`() {
        val result = JdkHybridGroupCheck.check { clientHello(listOf(HYBRID, X25519), listOf(TLS_1_3, TLS_1_2)) }
        assertTrue(result.offersHybridGroup)
        assertFalse(result.failed)
        assertThat(result.message)
                .contains("offers the hybrid named group X25519MLKEM768 with TLSv1.3")
                .contains("This is what the engine offers, not what a connection uses")
                .contains("Named groups offered: [X25519MLKEM768, x25519].")
    }

    @Test(timeout = 300_000)
    fun `the message of a JDK without the group says that no connection can use it`() {
        val result = JdkHybridGroupCheck.check { clientHello(listOf(X25519, SECP256R1), listOf(TLS_1_3, TLS_1_2)) }
        assertFalse(result.offersHybridGroup)
        assertFalse(result.failed)
        assertThat(result.message)
                .contains("does not offer the hybrid named group X25519MLKEM768. No connection on this engine can use the group.")
                .contains("Named groups offered: [x25519, secp256r1].")
    }

    @Test(timeout = 300_000)
    fun `an error of the JDK is an answer and not a failure of the caller`() {
        // This is how a JDK without the group fails when the named groups property lists the hybrid group only.
        val error = ExceptionInInitializerError(IllegalArgumentException("System property jdk.tls.namedGroups(X25519MLKEM768) " +
                "contains no supported named groups"))
        val result = JdkHybridGroupCheck.check { throw error }
        assertTrue(result.failed)
        assertFalse(result.offersHybridGroup)
        assertThat(result.message)
                .startsWith("Could not check whether the Java TLS engine of this JVM")
                .contains("ExceptionInInitializerError")
                .contains("contains no supported named groups")
    }

    @Test(timeout = 300_000)
    fun `a failed check and a negative answer name the named groups property when it is set`() {
        // The JDK reads the property once, when its TLS classes are loaded. They are loaded here first, so that the value of this
        // test cannot reach them.
        JdkHybridGroupCheck.check()
        val property = "jdk.tls.namedGroups"
        val before = System.getProperty(property)
        System.setProperty(property, "X25519MLKEM768")
        try {
            val result = JdkHybridGroupCheck.check { throw IllegalStateException("no hello") }
            assertTrue(result.failed)
            assertThat(result.message).contains("The system property jdk.tls.namedGroups is set to \"X25519MLKEM768\".")
            val limited = JdkHybridGroupCheck.check { clientHello(listOf(X25519), listOf(TLS_1_3)) }
            assertFalse(limited.failed)
            assertThat(limited.message).contains("jdk.tls.namedGroups is set to \"X25519MLKEM768\", and the engine offers no group outside it.")
        } finally {
            if (before == null) System.clearProperty(property) else System.setProperty(property, before)
        }
    }

    @Test(timeout = 300_000)
    fun `bytes which are not a ClientHello make the check fail`() {
        val result = JdkHybridGroupCheck.check { ByteArray(3) }
        assertTrue(result.failed)
        assertThat(result.message).contains("The bytes do not start with a ClientHello")
    }

    @Test(timeout = 300_000)
    fun `no message has the word which the check for leaked passwords takes for a secret`() {
        val messages = listOf(
                JdkHybridGroupCheck.check(),
                JdkHybridGroupCheck.check(listOf(ArtemisTcpTransport.TLS_1_2)),
                JdkHybridGroupCheck.check { clientHello(listOf(HYBRID, X25519), listOf(TLS_1_3)) },
                JdkHybridGroupCheck.check { clientHello(listOf(X25519), listOf(TLS_1_3)) },
                JdkHybridGroupCheck.check { ByteArray(3) }
        ).map { it.message }
        messages.forEach { assertThat(it).doesNotContainIgnoringCase("key") }
    }

    @Test(timeout = 300_000)
    fun `an answer is logged at info level and a failed check at warn level`() {
        val log = mock<Logger>()
        val answer = JdkHybridGroupCheck.logResult(log)
        verify(log).info(answer.message)
        verify(log, never()).warn(answer.message)

        val failed = JdkHybridGroupCheck.check { ByteArray(3) }
        failed.logTo(log)
        verify(log).warn(failed.message)
        verify(log, never()).info(failed.message)
    }
}
