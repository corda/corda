package net.corda.serialization.internal.amqp

import org.apache.qpid.proton.codec.Data
import org.apache.qpid.proton.codec.Data.DataType

/**
 * Encodes a proton-j [Data] tree to exactly the bytes that [Data.encode] gives, sizing each element once.
 *
 * proton-j 0.35's `DataImpl` encodes a list, map or described type by summing the sizes of its whole subtree, summing its
 * members' sizes again for its header, and then encoding each member, which does the same for its own subtree; and it sizes a
 * string by encoding it to UTF-8, every time. So each element of a nested Corda object is sized about twice for every list
 * or described type above it: the cost grows with the square of the nesting depth (issue-and-pay-25k T13 round 7, P7).
 *
 * Here a first walk over the tree, through [Data]'s public cursor, computes every list's, map's and described type's size and
 * member count once, and every string's UTF-8 once; a second walk writes the bytes into an array of the exact size. Each
 * value is written with the constructor that `DataImpl` picks for it: the smallest one for unsigned and signed integers and
 * longs (`0x43`/`0x52`/`0x70`, `0x54`/`0x71`, `0x44`/`0x53`/`0x80`, `0x55`/`0x81`), one-byte or four-byte lengths for binaries
 * and strings, a one-byte length for symbols, `0x45` for an empty list, one-byte or four-byte sizes for other lists and for
 * maps (by `DataImpl`'s rule: at most 255 members and 254 bytes of members for the short form), and `0x40` for each missing
 * member of a described type. A symbol's length is its number of characters and its body their US-ASCII encoding, as in
 * `DataImpl`. A character outside ASCII becomes one `?`, and a surrogate pair also becomes one `?`, so for a pair `DataImpl`
 * writes fewer bytes than the length it gave (moving what follows forward and leaving the end of the array zero): this
 * does the same. The tests compare the two encoders on every type at its boundaries, on random trees and on
 * Corda's own objects, and check fixed bytes so that a change of proton-j's encoding shows up on its own.
 *
 * Trees that `DataImpl` encodes inconsistently in a way this doesn't copy are left to [Data.encode]: arrays (whose members'
 * encodings depend on each other) and symbols longer than 255 characters (`DataImpl` sizes them with a four-byte length but
 * writes one byte). So are, defensively, described types with more than two members (`DataImpl` refuses to build one) and
 * any type this doesn't know.
 *
 * `-Dnet.corda.serialization.amqp.singlePassEncoding=false` uses [Data.encode] throughout;
 * `-Dnet.corda.serialization.amqp.singlePassEncoding.verify=true` encodes both ways and throws if the bytes differ (tests).
 */
internal class DataEncoder private constructor(private val data: Data) {
    companion object {
        const val SINGLE_PASS_PROPERTY = "net.corda.serialization.amqp.singlePassEncoding"
        const val VERIFY_PROPERTY = "net.corda.serialization.amqp.singlePassEncoding.verify"
        private val singlePass = System.getProperty(SINGLE_PASS_PROPERTY, "true").toBoolean()
        private val verify = System.getProperty(VERIFY_PROPERTY, "false").toBoolean()

        private const val NULL_CODE = 0x40
        private const val TRUE_CODE = 0x41
        private const val FALSE_CODE = 0x42
        private const val SHORT_FORM_MAX_MEMBERS = 255
        private const val SHORT_FORM_MAX_MEMBER_BYTES = 254
        private const val SHORT_LENGTH_MAX = 255

        /** [data] encoded, as [Data.encode] would encode it. Moves [data]'s cursor. */
        fun encode(data: Data): ByteArray {
            if (!singlePass) {
                return data.encode().array
            }
            val bytes = encodeSinglePass(data) ?: return data.encode().array
            if (verify) {
                val expected = data.encode().array
                check(expected.contentEquals(bytes)) {
                    "The single-pass AMQP encoding differs from proton-j's: ${bytes.size} bytes against ${expected.size}"
                }
            }
            return bytes
        }

        /** [data] encoded in two walks, or null if it holds something left to [Data.encode]. Moves [data]'s cursor. */
        internal fun encodeSinglePass(data: Data): ByteArray? {
            val encoder = DataEncoder(data)
            data.rewind()
            val size = encoder.sizeLevel() ?: return null
            val bytes = ByteArray(size)
            data.rewind()
            encoder.out = bytes
            encoder.writeLevel()
            return bytes
        }
    }

    /** Per list, map or described type, in the order the walks meet them: the bytes of its members, and their number. */
    private var memberBytes = IntArray(16)
    private var memberCounts = IntArray(16)
    private var compounds = 0
    /** The UTF-8 encoding of each string, in the order the walks meet them. */
    private val strings = ArrayList<ByteArray>()
    /** The number of elements [sizeLevel] last walked over. */
    private var levelCount = 0

    private var out = ByteArray(0)
    private var position = 0
    private var compoundIndex = 0
    private var stringIndex = 0

    // First walk: sizes.

    /** The encoded size of the elements from the cursor to the end of its level, or null to leave the tree to [Data.encode]. */
    @Suppress("ReturnCount")
    private fun sizeLevel(): Int? {
        var count = 0
        var size = 0
        while (true) {
            val type = data.next() ?: break
            count++
            size += sizeOf(type) ?: return null
        }
        levelCount = count
        return size
    }

    @Suppress("ComplexMethod", "MagicNumber")
    private fun sizeOf(type: DataType): Int? = when (type) {
        DataType.NULL, DataType.BOOL -> 1
        DataType.UBYTE, DataType.BYTE -> 2
        DataType.USHORT, DataType.SHORT -> 3
        DataType.UINT -> data.unsignedInteger.toInt().let { if (it == 0) 1 else if (it in 1..255) 2 else 5 }
        DataType.INT -> if (data.int in -128..127) 2 else 5
        DataType.CHAR, DataType.FLOAT, DataType.DECIMAL32 -> 5
        DataType.ULONG -> data.unsignedLong.toLong().let { if (it == 0L) 1 else if (it in 1L..255L) 2 else 9 }
        DataType.LONG -> if (data.long in -128L..127L) 2 else 9
        DataType.TIMESTAMP, DataType.DOUBLE, DataType.DECIMAL64 -> 9
        DataType.DECIMAL128, DataType.UUID -> 17
        DataType.BINARY -> variableSize(data.binary.length)
        DataType.STRING -> {
            val utf8 = data.string.toByteArray(Charsets.UTF_8)
            strings.add(utf8)
            variableSize(utf8.size)
        }
        DataType.SYMBOL -> data.symbol.length.let { if (it > SHORT_LENGTH_MAX) null else 2 + it }
        DataType.LIST -> sizeCompound { count, size ->
            if (count == 0) 1 else if (isShortForm(count, size)) 3 + size else 9 + size
        }
        DataType.MAP -> sizeCompound { count, size -> if (isShortForm(count, size)) 3 + size else 9 + size }
        DataType.DESCRIBED -> sizeCompound { count, size ->
            when (count) {
                0 -> 3 // 0x00 and two nulls
                1 -> 2 + size // 0x00, the descriptor and a null
                2 -> 1 + size
                else -> null
            }
        }
        else -> null // arrays, and any type added later
    }

    @Suppress("MagicNumber")
    private fun variableSize(length: Int): Int = if (length > SHORT_LENGTH_MAX) 5 + length else 2 + length

    private fun isShortForm(count: Int, size: Int): Boolean = count <= SHORT_FORM_MAX_MEMBERS && size <= SHORT_FORM_MAX_MEMBER_BYTES

    @Suppress("ReturnCount")
    private inline fun sizeCompound(encodedSize: (count: Int, size: Int) -> Int?): Int? {
        val index = compounds++
        if (index == memberBytes.size) {
            memberBytes = memberBytes.copyOf(index * 2)
            memberCounts = memberCounts.copyOf(index * 2)
        }
        data.enter()
        val size = sizeLevel() ?: return null
        val count = levelCount
        data.exit()
        memberBytes[index] = size
        memberCounts[index] = count
        return encodedSize(count, size)
    }

    // Second walk: bytes.

    private fun writeLevel() {
        while (true) {
            write(data.next() ?: break)
        }
    }

    @Suppress("ComplexMethod", "MagicNumber", "LongMethod")
    private fun write(type: DataType) {
        when (type) {
            DataType.NULL -> putByte(NULL_CODE)
            DataType.BOOL -> putByte(if (data.boolean) TRUE_CODE else FALSE_CODE)
            DataType.UBYTE -> {
                putByte(0x50)
                putByte(data.unsignedByte.toInt())
            }
            DataType.BYTE -> {
                putByte(0x51)
                putByte(data.byte.toInt())
            }
            DataType.USHORT -> {
                putByte(0x60)
                putShort(data.unsignedShort.toInt())
            }
            DataType.SHORT -> {
                putByte(0x61)
                putShort(data.short.toInt())
            }
            DataType.UINT -> {
                val value = data.unsignedInteger.toInt()
                when (value) {
                    0 -> putByte(0x43)
                    in 1..255 -> {
                        putByte(0x52)
                        putByte(value)
                    }
                    else -> {
                        putByte(0x70)
                        putInt(value)
                    }
                }
            }
            DataType.INT -> {
                val value = data.int
                if (value in -128..127) {
                    putByte(0x54)
                    putByte(value)
                } else {
                    putByte(0x71)
                    putInt(value)
                }
            }
            DataType.CHAR -> {
                putByte(0x73)
                putInt(data.char)
            }
            DataType.ULONG -> {
                val value = data.unsignedLong.toLong()
                when (value) {
                    0L -> putByte(0x44)
                    in 1L..255L -> {
                        putByte(0x53)
                        putByte(value.toInt())
                    }
                    else -> {
                        putByte(0x80)
                        putLong(value)
                    }
                }
            }
            DataType.LONG -> {
                val value = data.long
                if (value in -128L..127L) {
                    putByte(0x55)
                    putByte(value.toInt())
                } else {
                    putByte(0x81)
                    putLong(value)
                }
            }
            DataType.TIMESTAMP -> {
                putByte(0x83)
                putLong(data.timestamp.time)
            }
            DataType.FLOAT -> {
                putByte(0x72)
                putInt(java.lang.Float.floatToRawIntBits(data.float))
            }
            DataType.DOUBLE -> {
                putByte(0x82)
                putLong(java.lang.Double.doubleToRawLongBits(data.double))
            }
            DataType.DECIMAL32 -> {
                putByte(0x74)
                putInt(data.decimal32.bits)
            }
            DataType.DECIMAL64 -> {
                putByte(0x84)
                putLong(data.decimal64.bits)
            }
            DataType.DECIMAL128 -> {
                val value = data.decimal128
                putByte(0x94)
                putLong(value.mostSignificantBits)
                putLong(value.leastSignificantBits)
            }
            DataType.UUID -> {
                val value = data.uuid
                putByte(0x98)
                putLong(value.mostSignificantBits)
                putLong(value.leastSignificantBits)
            }
            DataType.BINARY -> {
                val value = data.binary
                putLength(value.length, 0xa0, 0xb0)
                putBytes(value.array, value.arrayOffset, value.length)
            }
            DataType.STRING -> {
                val utf8 = strings[stringIndex++]
                putLength(utf8.size, 0xa1, 0xb1)
                putBytes(utf8, 0, utf8.size)
            }
            DataType.SYMBOL -> {
                // At most 255 characters (the first walk left longer ones to Data.encode). As DataImpl, the length in
                // characters, then the characters as US-ASCII.
                val value = data.symbol
                putByte(0xa3)
                putByte(value.length)
                val ascii = value.toString().toByteArray(Charsets.US_ASCII)
                putBytes(ascii, 0, ascii.size)
            }
            DataType.LIST -> {
                val index = compoundIndex++
                val count = memberCounts[index]
                val size = memberBytes[index]
                if (count == 0) {
                    putByte(0x45)
                } else {
                    putCompoundHeader(count, size, 0xc0, 0xd0)
                }
                writeMembers()
            }
            DataType.MAP -> {
                val index = compoundIndex++
                putCompoundHeader(memberCounts[index], memberBytes[index], 0xc1, 0xd1)
                writeMembers()
            }
            DataType.DESCRIBED -> {
                val count = memberCounts[compoundIndex++]
                putByte(0x00)
                writeMembers()
                repeat(2 - count) { putByte(NULL_CODE) }
            }
            else -> throw IllegalStateException("$type was not sized") // the first walk returned null for it
        }
    }

    private fun writeMembers() {
        data.enter()
        writeLevel()
        data.exit()
    }

    @Suppress("MagicNumber")
    private fun putCompoundHeader(count: Int, size: Int, shortCode: Int, longCode: Int) {
        if (isShortForm(count, size)) {
            putByte(shortCode)
            putByte(size + 1)
            putByte(count)
        } else {
            putByte(longCode)
            putInt(size + 4)
            putInt(count)
        }
    }

    private fun putLength(length: Int, shortCode: Int, longCode: Int) {
        if (length <= SHORT_LENGTH_MAX) {
            putByte(shortCode)
            putByte(length)
        } else {
            putByte(longCode)
            putInt(length)
        }
    }

    private fun putByte(value: Int) {
        out[position++] = value.toByte()
    }

    @Suppress("MagicNumber")
    private fun putShort(value: Int) {
        out[position++] = (value ushr 8).toByte()
        out[position++] = value.toByte()
    }

    @Suppress("MagicNumber")
    private fun putInt(value: Int) {
        out[position++] = (value ushr 24).toByte()
        out[position++] = (value ushr 16).toByte()
        out[position++] = (value ushr 8).toByte()
        out[position++] = value.toByte()
    }

    @Suppress("MagicNumber")
    private fun putLong(value: Long) {
        putInt((value ushr 32).toInt())
        putInt(value.toInt())
    }

    private fun putBytes(bytes: ByteArray, offset: Int, length: Int) {
        System.arraycopy(bytes, offset, out, position, length)
        position += length
    }
}
