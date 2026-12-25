package net.corda.coretests.internal

import net.corda.core.crypto.Crypto
import net.corda.core.crypto.SecureHash
import net.corda.core.crypto.SignableData
import net.corda.core.crypto.SignatureMetadata
import net.corda.core.crypto.TransactionSignature
import net.corda.core.crypto.sign
import net.corda.core.flows.NotarisationResponse
import net.corda.core.identity.CordaX500Name
import net.corda.core.identity.Party
import net.corda.core.internal.TransactionSignatureChecks
import net.corda.core.internal.notary.validateSignatures
import net.corda.core.transactions.TransactionWithSignatures
import net.corda.testing.core.SerializationEnvironmentRule
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatExceptionOfType
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.After
import org.junit.Rule
import org.junit.Test
import java.security.KeyPair
import java.security.PublicKey
import java.security.SignatureException
import java.util.concurrent.atomic.AtomicReference
import java.util.function.BiConsumer

/**
 * [TransactionSignatureChecks] (issue-and-pay-25k T13 round 8): core's checks of transaction signatures go through the installed
 * checker, once per signature, with the transaction's ID; with none installed they verify as before.
 */
class TransactionSignatureChecksTest {
    @Rule
    @JvmField
    val testSerialization = SerializationEnvironmentRule()

    private val txId = SecureHash.randomSHA256()
    private val alice = Crypto.generateKeyPair(Crypto.EDDSA_ED25519_SHA512)
    private val bob = Crypto.generateKeyPair(Crypto.EDDSA_ED25519_SHA512)
    private val notary = Party(CordaX500Name("Notary", "London", "GB"), bob.public)

    private class Tx(override val id: SecureHash, override val sigs: List<TransactionSignature>) : TransactionWithSignatures {
        override val requiredSigningKeys: Set<PublicKey> get() = sigs.mapTo(LinkedHashSet()) { it.by }
        override fun getKeyDescriptions(keys: Set<PublicKey>): List<String> = keys.map { it.toString() }
    }

    /** Counts the checks and delegates to [TransactionSignature.verify], as a real checker must give the same results. */
    private class Counting : BiConsumer<SecureHash, TransactionSignature> {
        val checked = ArrayList<Pair<SecureHash, TransactionSignature>>()
        override fun accept(txId: SecureHash, signature: TransactionSignature) {
            checked += txId to signature
            signature.verify(txId)
        }
    }

    private fun KeyPair.signTx(id: SecureHash) = sign(SignableData(id, SignatureMetadata(1, Crypto.findSignatureScheme(public).schemeNumberID)))

    /** Core offers no way to remove a checker; the test resets the hook's private field. */
    @After
    fun uninstall() {
        val field = TransactionSignatureChecks::class.java.getDeclaredField("checker")
        field.isAccessible = true
        (field.get(null) as AtomicReference<*>).set(null)
    }

    @Test(timeout = 300_000)
    fun `without a checker core verifies as before`() {
        assertThat(TransactionSignatureChecks.isInstalled).isFalse()
        Tx(txId, listOf(alice.signTx(txId), bob.signTx(txId))).checkSignaturesAreValid()
        NotarisationResponse(listOf(bob.signTx(txId))).validateSignatures(txId, notary)
        assertThatExceptionOfType(SignatureException::class.java).isThrownBy {
            Tx(txId, listOf(alice.signTx(SecureHash.randomSHA256()))).checkSignaturesAreValid()
        }
    }

    @Test(timeout = 300_000)
    fun `checkSignaturesAreValid and a notary response's signatures go through the checker, once per signature`() {
        val counting = Counting()
        TransactionSignatureChecks.install(counting)
        assertThat(TransactionSignatureChecks.isInstalled).isTrue()
        val sigs = listOf(alice.signTx(txId), bob.signTx(txId))
        Tx(txId, sigs).checkSignaturesAreValid()
        assertThat(counting.checked).containsExactly(txId to sigs[0], txId to sigs[1])

        counting.checked.clear()
        val notarySig = bob.signTx(txId)
        NotarisationResponse(listOf(notarySig)).validateSignatures(txId, notary)
        assertThat(counting.checked).containsExactly(txId to notarySig)
    }

    @Test(timeout = 300_000)
    fun `a failing check throws what the checker throws`() {
        TransactionSignatureChecks.install(Counting())
        val wrong = alice.signTx(SecureHash.randomSHA256())
        assertThatExceptionOfType(SignatureException::class.java).isThrownBy { Tx(txId, listOf(wrong)).checkSignaturesAreValid() }
        assertThatExceptionOfType(SignatureException::class.java).isThrownBy {
            NotarisationResponse(listOf(bob.signTx(SecureHash.randomSHA256()))).validateSignatures(txId, notary)
        }
    }

    @Test(timeout = 300_000)
    fun `core uses only the installed checker`() {
        val seen = ArrayList<SecureHash>()
        TransactionSignatureChecks.install { id, _ -> seen += id }
        // The checker accepts anything, so a signature over another ID passes: core did not verify it itself.
        Tx(txId, listOf(alice.signTx(SecureHash.randomSHA256()))).checkSignaturesAreValid()
        assertThat(seen).containsExactly(txId)
    }

    @Test(timeout = 300_000)
    fun `the same checker may be installed again, another may not`() {
        val counting = Counting()
        TransactionSignatureChecks.install(counting)
        TransactionSignatureChecks.install(counting)
        assertThatThrownBy { TransactionSignatureChecks.install(Counting()) }
                .isInstanceOf(IllegalStateException::class.java)
                .hasMessageContaining("already installed")
    }
}
