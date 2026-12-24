package net.corda.core.internal.utilities

import net.corda.core.crypto.SecureHash
import net.corda.core.identity.AbstractParty
import net.corda.core.identity.CordaX500Name
import net.corda.core.identity.Party
import net.corda.core.crypto.generateKeyPair
import org.junit.Test
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PrivateInternerTest {
    @Test(timeout = 300_000)
    fun `default concurrency grows with the processors`() {
        assertEquals(maxOf(64, Runtime.getRuntime().availableProcessors() * 4), PrivateInterner.DEFAULT_CONCURRENCY_LEVEL)
    }

    @Test(timeout = 300_000)
    fun `equal values intern to the first one, at any concurrency level`() {
        for (level in listOf(1, 4, 64, 256, 4096)) {
            val interner = PrivateInterner<SecureHash>(AlwaysInternableVerifier(), level)
            val first = SecureHash.SHA256(ByteArray(32) { 1 })
            val other = SecureHash.SHA256(ByteArray(32) { 2 })
            assertSame(first, interner.intern(first))
            assertSame(first, interner.intern(SecureHash.SHA256(ByteArray(32) { 1 })))
            assertSame(other, interner.intern(other))
            assertNotSame(first, interner.intern(other))
        }
    }

    @Test(timeout = 300_000)
    fun `the verifier still decides`() {
        // AbstractParty's verifier keeps a Party whose name differs from the interned one with the same key.
        val key = generateKeyPair().public
        val alice = Party(CordaX500Name("Alice", "London", "GB"), key)
        val bob = Party(CordaX500Name("Bob", "London", "GB"), key)
        assertSame(alice, AbstractParty.interner.intern(alice))
        assertSame(bob, AbstractParty.interner.intern(bob))
        assertSame(alice, AbstractParty.interner.intern(Party(CordaX500Name("Alice", "London", "GB"), key)))
    }

    @Test(timeout = 300_000)
    fun `threads interning equal values at the same time all get the same instance`() {
        val threads = 64
        val values = 2_000
        val interner = PrivateInterner<SecureHash>(AlwaysInternableVerifier(), PrivateInterner.DEFAULT_CONCURRENCY_LEVEL)
        val barrier = CyclicBarrier(threads)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val results = (1..threads).map {
                pool.submit<List<SecureHash>> {
                    barrier.await()
                    (0 until values).map { v -> interner.intern(SecureHash.SHA256(ByteArray(32) { i -> (v shr (i % 4 * 8)).toByte() })) }
                }
            }.map { it.get(1, TimeUnit.MINUTES) }
            for (v in 0 until values) {
                val canonical = results[0][v]
                assertTrue(results.all { it[v] === canonical }, "value $v interned to different instances")
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
