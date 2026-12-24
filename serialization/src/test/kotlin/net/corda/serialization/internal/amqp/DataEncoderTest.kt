package net.corda.serialization.internal.amqp

import net.corda.core.crypto.Crypto
import net.corda.core.serialization.CordaSerializable
import net.corda.serialization.internal.amqp.custom.BigDecimalSerializer
import net.corda.serialization.internal.amqp.custom.InstantSerializer
import net.corda.serialization.internal.amqp.custom.LocalDateSerializer
import net.corda.serialization.internal.amqp.custom.PublicKeySerializer
import net.corda.serialization.internal.amqp.testutils.testDefaultFactory
import net.corda.serialization.internal.amqp.testutils.testSerializationContext
import org.apache.qpid.proton.amqp.Binary
import org.apache.qpid.proton.amqp.Decimal128
import org.apache.qpid.proton.amqp.Decimal32
import org.apache.qpid.proton.amqp.Decimal64
import org.apache.qpid.proton.amqp.Symbol
import org.apache.qpid.proton.amqp.UnsignedByte
import org.apache.qpid.proton.amqp.UnsignedInteger
import org.apache.qpid.proton.amqp.UnsignedLong
import org.apache.qpid.proton.amqp.UnsignedShort
import org.apache.qpid.proton.codec.Data
import org.assertj.core.api.Assertions.assertThat
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.lang.management.ManagementFactory
import java.math.BigDecimal
import java.math.BigInteger
import java.security.PublicKey
import java.time.Instant
import java.time.LocalDate
import java.util.Date
import java.util.Locale
import java.util.Random
import java.util.UUID
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * issue-and-pay-25k T13 round 7 (P7): [DataEncoder] writes exactly the bytes of proton-j's [Data.encode], for every AMQP type
 * at its encoding boundaries, for lists and maps around the short form's limits, for random trees and for Corda's own
 * objects; and leaves to proton-j what it doesn't reproduce.
 *
 * `DATAENCODER_BENCHMARK=true` in the environment also times both encoders on a nested Corda object.
 */
class DataEncoderTest {
    private fun data(build: Data.() -> Unit): Data = Data.Factory.create().apply(build)

    /** Both encoders give the same bytes, and the single-pass one handles the tree itself. */
    private fun assertSameBytes(build: Data.() -> Unit) {
        val expected = data(build).encode().array
        val singlePass = DataEncoder.encodeSinglePass(data(build))
        assertThat(singlePass).describedAs("single-pass encoding").isNotNull
        assertThat(singlePass).isEqualTo(expected)
        assertThat(DataEncoder.encode(data(build))).isEqualTo(expected)
    }

    /** [put] on its own, as a list's member, as a described type's value and among other members. */
    private fun assertSameBytesEverywhere(put: Data.() -> Unit) {
        assertSameBytes(put)
        assertSameBytes { putList(); enter(); put(); exit() }
        assertSameBytes { putDescribed(); enter(); putSymbol(Symbol.valueOf("net.corda:test")); put(); exit() }
        assertSameBytes { putList(); enter(); putNull(); put(); putString("after"); exit() }
        assertSameBytes { putMap(); enter(); putString("key"); put(); exit() }
    }

    @Test(timeout = 300_000)
    fun `scalars at their encoding boundaries`() {
        assertSameBytesEverywhere { putNull() }
        assertSameBytesEverywhere { putBoolean(true) }
        assertSameBytesEverywhere { putBoolean(false) }
        for (v in listOf(0, 1, 127, 128, 255)) assertSameBytesEverywhere { putUnsignedByte(UnsignedByte.valueOf(v.toByte())) }
        for (v in listOf(Byte.MIN_VALUE, -1, 0, 1, Byte.MAX_VALUE)) assertSameBytesEverywhere { putByte(v.toByte()) }
        for (v in listOf(0, 1, 255, 256, 32767, 32768, 65535)) assertSameBytesEverywhere { putUnsignedShort(UnsignedShort.valueOf(v.toShort())) }
        for (v in listOf(Short.MIN_VALUE.toInt(), -1, 0, 1, Short.MAX_VALUE.toInt())) assertSameBytesEverywhere { putShort(v.toShort()) }
        for (v in listOf(0L, 1L, 254L, 255L, 256L, Int.MAX_VALUE.toLong(), Int.MAX_VALUE + 1L, 0xffffffffL)) {
            assertSameBytesEverywhere { putUnsignedInteger(UnsignedInteger.valueOf(v)) }
        }
        for (v in listOf(Int.MIN_VALUE, -129, -128, -1, 0, 1, 127, 128, Int.MAX_VALUE)) assertSameBytesEverywhere { putInt(v) }
        for (v in listOf(0, 'a'.code, 0xffff, 0x10ffff)) assertSameBytesEverywhere { putChar(v) }
        for (v in listOf(BigInteger.ZERO, BigInteger.ONE, BigInteger.valueOf(255), BigInteger.valueOf(256),
                BigInteger.valueOf(Long.MAX_VALUE), BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE), BigInteger.TWO.pow(64) - BigInteger.ONE)) {
            assertSameBytesEverywhere { putUnsignedLong(UnsignedLong.valueOf(v)) }
        }
        for (v in listOf(Long.MIN_VALUE, -129L, -128L, -1L, 0L, 1L, 127L, 128L, Long.MAX_VALUE)) assertSameBytesEverywhere { putLong(v) }
        for (v in listOf(0L, 1L, -1L, 1_766_000_000_000L)) assertSameBytesEverywhere { putTimestamp(Date(v)) }
        for (v in listOf(0f, -0f, 1.5f, Float.NaN, Float.fromBits(0x7fc00001), Float.POSITIVE_INFINITY, Float.MIN_VALUE)) {
            assertSameBytesEverywhere { putFloat(v) }
        }
        for (v in listOf(0.0, -0.0, 1.5, Double.NaN, Double.fromBits(0x7ff8000000000001L), Double.NEGATIVE_INFINITY, Double.MAX_VALUE)) {
            assertSameBytesEverywhere { putDouble(v) }
        }
        assertSameBytesEverywhere { putDecimal32(Decimal32(0x12345678)) }
        assertSameBytesEverywhere { putDecimal64(Decimal64(0x123456789abcdefL)) }
        assertSameBytesEverywhere { putDecimal128(Decimal128(-1L, 0x123456789abcdefL)) }
        val uuid = UUID.randomUUID() // outside the lambda, which builds the tree three times
        assertSameBytesEverywhere { putUUID(uuid) }
    }

    @Test(timeout = 300_000)
    fun `binaries, strings and symbols around the one-byte length`() {
        val random = Random(1)
        for (length in listOf(0, 1, 254, 255, 256, 70_000)) {
            val bytes = ByteArray(length).also { random.nextBytes(it) }
            assertSameBytesEverywhere { putBinary(bytes) }
            // A binary that is a slice of a larger array.
            val larger = ByteArray(length + 10).also { random.nextBytes(it) }
            assertSameBytesEverywhere { putBinary(Binary(larger, 3, length)) }
            assertSameBytesEverywhere { putString("x".repeat(length)) }
        }
        // UTF-8 lengths around 255 bytes from multi-byte characters, and an unpaired surrogate (encoded as '?').
        for (text in listOf("é".repeat(127), "é".repeat(128), "€".repeat(85), "€".repeat(86), "\uD83D\uDE00".repeat(64), "a\uD800b", "\uDC00")) {
            assertSameBytesEverywhere { putString(text) }
        }
        for (length in listOf(0, 1, 30, 254, 255)) assertSameBytesEverywhere { putSymbol(Symbol.valueOf("s".repeat(length))) }
        // Non-ASCII characters in a symbol: written as '?', after a length in characters, as DataImpl does.
        assertSameBytesEverywhere { putSymbol(Symbol.valueOf("net.corda:é")) }
        // A surrogate pair becomes one '?' for two characters, so the body is shorter than the length: what follows moves
        // forward and the array ends with a zero, as in DataImpl.
        assertSameBytesEverywhere { putSymbol(Symbol.valueOf("\uD83D\uDE00x")) }
        assertSameBytes { putList(); enter(); putSymbol(Symbol.valueOf("\uD83D\uDE00x")); putInt(1); exit() }
    }

    @Test(timeout = 300_000)
    fun `lists and maps around the short form's limits`() {
        // Members of one byte each (nulls): the short form holds at most 254 bytes of members and 255 members.
        for (count in listOf(0, 1, 253, 254, 255, 256, 300)) {
            assertSameBytes { putList(); enter(); repeat(count) { putNull() }; exit() }
            assertSameBytes { putMap(); enter(); repeat(count) { putNull() }; exit() }
        }
        // One member of 2 + n bytes: 252 bytes is the largest the short form takes.
        for (length in listOf(250, 251, 252, 253, 254)) {
            assertSameBytes { putList(); enter(); putBinary(ByteArray(length)); exit() }
            assertSameBytes { putMap(); enter(); putString("k"); putBinary(ByteArray(length - 3)); exit() }
        }
        // Empty lists nested in lists and described types.
        assertSameBytes { putList(); enter(); putList(); putList(); enter(); exit(); exit() }
        assertSameBytes { putDescribed(); enter(); putSymbol(Symbol.valueOf("d")); putList(); exit() }
        // Several top-level elements.
        assertSameBytes { putInt(1); putList(); enter(); putString("a"); exit(); putNull() }
    }

    @Test(timeout = 300_000)
    fun `described types with no, one or two members`() {
        assertSameBytes { putDescribed() }
        assertSameBytes { putDescribed(); enter(); putSymbol(Symbol.valueOf("only.descriptor")); exit() }
        assertSameBytes { putDescribed(); enter(); putUnsignedLong(UnsignedLong.valueOf(42)); putString("value"); exit() }
        assertSameBytes { putList(); enter(); putDescribed(); putInt(5); exit() }
    }

    @Test(timeout = 300_000)
    fun `what proton-j encodes inconsistently is left to it`() {
        val array: Data.() -> Unit = { putList(); enter(); putArray(false, Data.DataType.INT); enter(); putInt(1); putInt(1000); exit(); exit() }
        assertNull(DataEncoder.encodeSinglePass(data(array)))
        assertThat(DataEncoder.encode(data(array))).isEqualTo(data(array).encode().array)

        // DataImpl sizes a long symbol with a four-byte length but writes one byte.
        val longSymbol: Data.() -> Unit = { putList(); enter(); putSymbol(Symbol.valueOf("s".repeat(256))); putInt(7); exit() }
        assertNull(DataEncoder.encodeSinglePass(data(longSymbol)))
        assertThat(DataEncoder.encode(data(longSymbol))).isEqualTo(data(longSymbol).encode().array)

        // A described type with a third member can't be built: DataImpl refuses it when it is put (and the encoder would leave
        // it to DataImpl too).
        assertFailsWith<IllegalArgumentException> {
            data { putDescribed(); enter(); putSymbol(Symbol.valueOf("d")); putInt(1); putInt(2); exit() }
        }
    }

    /**
     * Fixed bytes, as proton-j 0.35.0 encodes this tree (computed with its DataImpl). The comparisons above fail if proton-j
     * changes its encoding (this encoder doesn't follow it); these fail if either encoder changes, for instance if this one
     * were changed to follow a new proton-j, which would change Corda's wire bytes.
     */
    @Test(timeout = 300_000)
    fun `golden bytes`() {
        val build: Data.() -> Unit = {
            putDescribed(); enter()
            putSymbol(Symbol.valueOf("net.corda:\u00e9"))
            putList(); enter()
            putInt(1); putInt(-129); putUnsignedInteger(UnsignedInteger.valueOf(0)); putUnsignedInteger(UnsignedInteger.valueOf(300))
            putUnsignedLong(UnsignedLong.valueOf(0)); putLong(128); putString("caf\u00e9 \u20ac"); putBinary(byteArrayOf(1, 2, 3))
            putNull(); putBoolean(true); putBoolean(false); putList()
            putMap(); enter(); putString("k"); putDouble(1.5); exit()
            putDescribed(); enter(); putSymbol(Symbol.valueOf("d")); exit()
            putTimestamp(Date(1_766_000_000_000L)); putUUID(UUID(1, 2)); putChar(0x1F600); putSymbol(Symbol.valueOf("s"))
            exit(); exit()
        }
        val golden = "00a30b6e65742e636f7264613a3fc06212540171ffffff7f43700000012c44810000000000000080a109636166c3a920e282aca00301020340" +
                "414245c10d02a1016b823ff800000000000000a3016440830000019b2dcd7c009800000000000000010000000000000002730001f600a30173"
        assertThat(DataEncoder.encodeSinglePass(data(build))!!.toHex()).isEqualTo(golden)
        assertThat(data(build).encode().array.toHex()).isEqualTo(golden)
    }

    /** As `golden bytes`, for the other constructors: small forms, the other scalars, four-byte lengths, a short symbol body. */
    @Test(timeout = 300_000)
    fun `golden bytes, other constructors`() {
        val build: Data.() -> Unit = {
            putList(); enter()
            putList(); enter()
            putUnsignedInteger(UnsignedInteger.valueOf(5)); putUnsignedLong(UnsignedLong.valueOf(5)); putLong(5)
            putUnsignedByte(UnsignedByte.valueOf(7.toByte())); putByte((-7).toByte())
            putUnsignedShort(UnsignedShort.valueOf(9.toShort())); putShort((-9).toShort())
            putFloat(1.5f); putDecimal32(Decimal32(1)); putDecimal64(Decimal64(2L)); putDecimal128(Decimal128(3L, 4L))
            putSymbol(Symbol.valueOf("\uD83D\uDE00x")); putInt(1)
            exit()
            putBinary(ByteArray(256))
            putString("a".repeat(256))
            putList(); enter(); putBinary(ByteArray(256)); exit()
            putMap(); enter(); putString("k"); putBinary(ByteArray(256)); exit()
            exit()
        }
        val golden = "d00000046b00000005c03c0d520553055505500751f960000961fff7723fc000007400000001840000000000000002940000000000000003" +
                "0000000000000004a3033f785401b0000001" + "00".repeat(257) +
                "b100000100" + "61".repeat(256) +
                "d00000010900000001b0000001" + "00".repeat(257) +
                "d10000010c00000002a1016bb0000001" + "00".repeat(258)
        assertThat(DataEncoder.encodeSinglePass(data(build))!!.toHex()).isEqualTo(golden)
        assertThat(data(build).encode().array.toHex()).isEqualTo(golden)
    }

    private fun ByteArray.toHex(): String = joinToString("") { String.format("%02x", it) }

    @Test(timeout = 300_000)
    fun `random trees`() {
        val random = Random(20261224)
        repeat(20_000) {
            val seed = random.nextLong()
            val build: Data.() -> Unit = { RandomTree(Random(seed)).putLevel(this, 0) }
            assertSameBytes(build)
        }
    }

    /** Puts random elements of every type the encoder handles, nested up to [MAX_DEPTH], sized to cross the encoding limits. */
    private class RandomTree(private val random: Random) {
        companion object {
            const val MAX_DEPTH = 14
            const val MAX_ELEMENTS = 3_000
        }

        /** Elements put so far: past [MAX_ELEMENTS], levels get no more members, so trees stay small enough. */
        private var elements = 0

        fun putLevel(data: Data, depth: Int) {
            val members = when (random.nextInt(10)) {
                0 -> 0
                1 -> 250 + random.nextInt(10) // around the short form's 255 members (of one byte or more each)
                else -> 1 + random.nextInt(if (depth < 4) 6 else 3)
            }
            repeat(members) {
                if (elements < MAX_ELEMENTS) putElement(data, depth)
            }
        }

        @Suppress("ComplexMethod")
        private fun putElement(data: Data, depth: Int) {
            elements++
            val compound = depth < MAX_DEPTH && random.nextInt(3) == 0
            if (compound) {
                when (random.nextInt(4)) {
                    0, 1 -> { data.putList(); data.enter(); putLevel(data, depth + 1); data.exit() }
                    2 -> {
                        data.putDescribed(); data.enter()
                        when (random.nextInt(5)) {
                            0 -> Unit
                            1 -> putDescriptor(data, depth)
                            else -> { putDescriptor(data, depth); putElement(data, depth + 1) }
                        }
                        data.exit()
                    }
                    // Maps with an odd number of members too: DataImpl doesn't check.
                    else -> { data.putMap(); data.enter(); repeat(random.nextInt(7)) { putElement(data, depth + 1) }; data.exit() }
                }
                return
            }
            when (random.nextInt(22)) {
                0 -> data.putNull()
                1 -> data.putBoolean(random.nextBoolean())
                2 -> data.putUnsignedByte(UnsignedByte.valueOf(random.nextInt().toByte()))
                3 -> data.putByte(random.nextInt().toByte())
                4 -> data.putUnsignedShort(UnsignedShort.valueOf(random.nextInt().toShort()))
                5 -> data.putShort(random.nextInt().toShort())
                6 -> data.putUnsignedInteger(UnsignedInteger.valueOf(interestingInt().toLong() and 0xffffffffL))
                7 -> data.putInt(interestingInt())
                8 -> data.putChar(random.nextInt(0x110000))
                9 -> data.putUnsignedLong(UnsignedLong.valueOf(interestingLong()))
                10 -> data.putLong(interestingLong())
                11 -> data.putTimestamp(Date(random.nextLong()))
                12 -> data.putFloat(Float.fromBits(random.nextInt()))
                13 -> data.putDouble(Double.fromBits(random.nextLong()))
                14 -> data.putDecimal32(Decimal32(random.nextInt()))
                15 -> data.putDecimal64(Decimal64(random.nextLong()))
                16 -> data.putDecimal128(Decimal128(random.nextLong(), random.nextLong()))
                17 -> data.putUUID(UUID(random.nextLong(), random.nextLong()))
                18 -> data.putBinary(ByteArray(interestingLength()).also { random.nextBytes(it) })
                19 -> data.putString(randomString(interestingLength()))
                else -> data.putSymbol(randomSymbol())
            }
        }

        /** A descriptor: usually a symbol, sometimes a ulong (as AMQP's own types) or anything else. */
        private fun putDescriptor(data: Data, depth: Int) {
            when (random.nextInt(4)) {
                0 -> data.putUnsignedLong(UnsignedLong.valueOf(interestingLong()))
                1 -> putElement(data, depth + 1)
                else -> data.putSymbol(randomSymbol())
            }
        }

        /** At most 255 characters; now and then with characters outside ASCII, including surrogate pairs, written as '?'. */
        private fun randomSymbol(): Symbol {
            val length = random.nextInt(256)
            if (random.nextInt(4) != 0) return Symbol.valueOf("s".repeat(length))
            val text = buildString {
                while (this.length < length) {
                    append(when (random.nextInt(4)) {
                        0 -> "\u00e9"
                        1 -> if (this.length + 2 <= length) "\uD83D\uDE00" else "x"
                        else -> "net.corda:"[random.nextInt(10)].toString()
                    })
                }
            }
            return Symbol.valueOf(text.take(length))
        }

        private fun interestingInt(): Int = when (random.nextInt(4)) {
            0 -> random.nextInt(512) - 256
            1 -> random.nextInt()
            else -> listOf(0, 1, -1, 127, 128, -128, -129, 255, 256, Int.MAX_VALUE, Int.MIN_VALUE)[random.nextInt(11)]
        }

        private fun interestingLong(): Long = when (random.nextInt(4)) {
            0 -> random.nextInt(512).toLong() - 256
            1 -> random.nextLong()
            else -> listOf(0L, 1L, -1L, 127L, 128L, -128L, -129L, 255L, 256L, Long.MAX_VALUE, Long.MIN_VALUE)[random.nextInt(11)]
        }

        private fun interestingLength(): Int = when (random.nextInt(5)) {
            0 -> 250 + random.nextInt(10)
            1 -> random.nextInt(600)
            else -> random.nextInt(40)
        }

        private fun randomString(length: Int): String = buildString {
            repeat(length) {
                append(when (random.nextInt(6)) {
                    0 -> 'é'
                    1 -> '€'
                    2 -> "\uD83D\uDE00"
                    3 -> (0xd800 + random.nextInt(0x800)).toChar() // a lone surrogate now and then
                    else -> ('a' + random.nextInt(26))
                })
            }
        }
    }

    @CordaSerializable
    enum class Colour { RED, GREEN }

    @CordaSerializable
    data class Leaf(val name: String, val amount: Long, val small: Int, val ratio: Double, val flag: Boolean, val bytes: ByteArray?,
                    val colour: Colour, val decimal: BigDecimal, val instant: Instant, val date: LocalDate, val id: UUID, val ch: Char,
                    val key: PublicKey)

    @CordaSerializable
    data class Node(val label: String, val leaves: List<Leaf>, val index: Map<String, Leaf>, val children: List<Node>, val next: Node?)

    private fun leaf(i: Int) = Leaf("leaf-$i é€", i * 1_000_000_007L, i % 300 - 150, i / 7.0, i % 2 == 0, if (i % 3 == 0) null else ByteArray(i % 400) { it.toByte() },
            Colour.values()[i % 2], BigDecimal("12345.678").multiply(BigDecimal(i)), Instant.ofEpochMilli(1_766_000_000_000L + i), LocalDate.of(2026, 12, 1 + i % 28),
            UUID(i.toLong(), -i.toLong()), 'a' + i % 26, keys[i % keys.size])

    private val keys = (0 until 3).map { Crypto.generateKeyPair(Crypto.EDDSA_ED25519_SHA512).public }

    private val factory = testDefaultFactory().apply {
        register(BigDecimalSerializer)
        register(InstantSerializer(this))
        register(LocalDateSerializer(this))
        register(PublicKeySerializer)
    }

    private fun node(depth: Int, width: Int, seed: Int): Node = Node(
            "node-$depth-$seed",
            (0 until width).map { leaf(seed * 31 + it) },
            (0 until width).associate { "k$it" to leaf(seed * 17 + it) },
            if (depth == 0) emptyList() else (0 until 2).map { node(depth - 1, width, seed * 2 + it) },
            if (depth == 0) null else node(depth - 1, 1, seed + 1000)
    )

    /** The object written into a [Data] as [SerializationOutput] writes it into its [CachingWrapper]. */
    private fun dataFor(obj: Any): Data {
        val output = SerializationOutput(factory)
        val data = Data.Factory.create()
        output.writeObject(obj, data, testSerializationContext)
        output.andFinally()
        return data
    }

    @Test(timeout = 300_000)
    fun `Corda objects`() {
        val objects = listOf<Any>(
                leaf(1), leaf(299), listOf(leaf(2), leaf(3)), mapOf("a" to leaf(4)), node(0, 1, 1), node(3, 3, 2), node(6, 2, 3),
                // A chain deeper than any real object: 100 levels of nested Node.
                (0 until 100).fold(node(0, 1, 9)) { acc, i -> Node("chain-$i", emptyList(), emptyMap(), emptyList(), acc) }
        )
        for (obj in objects) {
            val expected = dataFor(obj).encode().array
            assertThat(DataEncoder.encodeSinglePass(dataFor(obj))).isEqualTo(expected)
        }
        // And through CachingWrapper, which the serializer uses: its bytes are proton-j's for the same object (the switch is
        // read once, so compare against the bytes the object's own Data gives with Data.encode).
        for (obj in objects) {
            val wrapper = CachingWrapper { data -> SerializationOutput(factory).writeObject(obj, data, testSerializationContext) }
            assertThat(wrapper.bytes).isEqualTo(dataFor(obj).encode().array)
        }
    }

    @Test(timeout = 600_000)
    fun `benchmark proton-j's and the single-pass encoder`() {
        assumeTrue("Run with DATAENCODER_BENCHMARK=true in the environment", System.getenv("DATAENCODER_BENCHMARK")?.toBoolean() == true)
        val threads = ManagementFactory.getThreadMXBean()
        val cases = listOf("leaf" to leaf(7), "node(2, 2)" to node(2, 2, 5), "node(4, 3)" to node(4, 3, 5))
        fun time(iterations: Int, block: () -> Any): Double {
            val start = threads.currentThreadCpuTime
            repeat(iterations) { block() }
            return (threads.currentThreadCpuTime - start) / 1000.0 / iterations
        }
        for ((name, obj) in cases) {
            val data = dataFor(obj)
            val size = data.encode().array.size
            val iterations = (2_000_000 / size).coerceIn(200, 200_000)
            repeat(4) { round ->
                val proton = time(iterations) { data.encode().array }
                val singlePass = time(iterations) { DataEncoder.encodeSinglePass(data)!! }
                println(String.format(Locale.ROOT, "%s (%d bytes) round %d: proton-j %.2f µs, single-pass %.2f µs", name, size, round, proton, singlePass))
            }
        }
    }
}
