package net.corda.core.internal.utilities

import com.google.common.collect.Interners
import net.corda.core.CordaInternal
import net.corda.core.internal.packageNameOrNull
import net.corda.core.internal.uncheckedCast
import net.corda.core.serialization.CordaSerializable
import kotlin.reflect.full.companionObjectInstance

/**
 * This class converts instances supplied to [intern] to a common instance within the JVM, amongst all those
 * instances that have been submitted.  It uses weak references to avoid memory leaks.
 *
 * NOTE: the Guava interners are Beta, so upgrading Guava may result in us having to adapt this code.
 *
 * System properties allow disabling, in the event an issue is uncovered in a live environment.  The
 * correct default for the concurrency setting is the result of performance evaluation.
 *
 * Concurrency: the Guava interner is split into segments, each with its own lock, which a thread takes to add a value
 * the interner doesn't hold yet (finding a value that is there takes no lock). Every new hash a node computes is such a
 * value, so with many flow threads too few segments make threads queue on these locks. The default number of segments
 * therefore grows with the number of processors: see [DEFAULT_CONCURRENCY_LEVEL].
 */
@CordaInternal
class PrivateInterner<T> internal constructor(val verifier: IternabilityVerifier<T>, concurrencyLevel: Int) {
    constructor(verifier: IternabilityVerifier<T> = AlwaysInternableVerifier()) : this(verifier, CONCURRENCY_LEVEL)

    companion object {
        /**
         * Four segments per processor, at least 64 (Guava rounds up to a power of two): 64 on 10 processors, 256 on
         * 48. Guava's default of 4 had threads waiting on the segment locks with 128 flow threads (issue-and-pay-25k,
         * T13 round 3). A segment costs a few hundred bytes.
         */
        internal val DEFAULT_CONCURRENCY_LEVEL = maxOf(64, Runtime.getRuntime().availableProcessors() * 4)
        private val CONCURRENCY_LEVEL = Integer.getInteger("net.corda.core.intern.concurrency", DEFAULT_CONCURRENCY_LEVEL).toInt()
        private val DISABLE = java.lang.Boolean.getBoolean("net.corda.core.intern.disable")

        /**
         * This will look at the companion object of a class, and on the super class companion object,
         * to see if they implement [Internable], in which case there is a [PrivateInterner] instance
         * available to do interning.  Tolerant of null class references and a lack of companion objects.
         */
        @Suppress("ComplexMethod")
        fun findFor(clazz: Class<*>?): PrivateInterner<Any>? {
            fun hasCordaSerializable(type: Class<*>): Boolean {
                return type.isAnnotationPresent(CordaSerializable::class.java)
                        || type.interfaces.any(::hasCordaSerializable)
                        || (type.superclass != null && hasCordaSerializable(type.superclass))
            }

            fun isSerializableCore(clazz: Class<*>): Boolean {
                if (clazz.packageNameOrNull?.startsWith("net.corda.core") != true) return false
                return hasCordaSerializable(clazz)
            }

            fun findInterner(clazz: Class<*>?): PrivateInterner<Any>? {
                // Kotlin reflection has a habit of throwing exceptions, so protect just in case.
                return try {
                    clazz?.kotlin?.companionObjectInstance?.let {
                        (it as? Internable<*>)?.let {
                            uncheckedCast(it.interner)
                        }
                    }
                } catch (_: Throwable) {
                    null
                }
            }
            return if (clazz != null) {
                // We try not to ruffle the feathers of kotlin reflection by avoiding throwing all types at it.
                if (!isSerializableCore(clazz)) return null
                findInterner(clazz) ?: findInterner(clazz.superclass)
            } else null
        }
    }

    private val interner = Interners.newBuilder().weak().concurrencyLevel(concurrencyLevel).build<Any>()

    // Guava's interners now carry nullability annotations, so this holds Any rather than T (which may be nullable).
    @Suppress("UNCHECKED_CAST")
    fun <S : T> intern(sample: S): S = if (DISABLE) sample else uncheckedCast(verifier.choose(sample, interner.intern(sample!!) as T))
}

