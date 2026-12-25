package net.corda.core.internal

import net.corda.core.crypto.SecureHash
import net.corda.core.crypto.TransactionSignature
import java.util.concurrent.atomic.AtomicReference
import java.util.function.BiConsumer

/**
 * How core checks a [TransactionSignature] over a transaction ID: [TransactionWithSignatures.checkSignaturesAreValid]
 * (and so [net.corda.core.transactions.SignedTransaction.verify] and `verifyRequiredSignatures`),
 * [net.corda.core.transactions.WireTransaction.checkSignature] and the check of a notary's response
 * ([net.corda.core.internal.notary.validateSignatures], which [net.corda.core.flows.NotaryFlow.Client] calls).
 *
 * By default each check is [TransactionSignature.verify]. A node may [install] a checker once, before its flows run, that
 * gives exactly the same results and throws exactly as [TransactionSignature.verify] does, but at less cost: Corda
 * Enterprise installs one that remembers the checks that passed, so that a signature core checked once is not verified
 * again when the node checks it later, or when a notary's batch signature arrives again for another transaction of the
 * same batch (issue-and-pay-25k T13 round 8).
 */
object TransactionSignatureChecks {
    private val checker = AtomicReference<BiConsumer<SecureHash, TransactionSignature>?>()

    /**
     * Makes [newChecker] the way core checks transaction signatures, for the rest of the JVM's life. It must give the same
     * result as [TransactionSignature.verify] for every input, and throw the same exceptions. Installing the same instance
     * again does nothing (several nodes in one JVM, in tests); installing another one fails. There is no way to remove
     * a checker: once installed, it stays (tests reset the private field by reflection).
     */
    @JvmStatic
    fun install(newChecker: BiConsumer<SecureHash, TransactionSignature>) {
        if (!checker.compareAndSet(null, newChecker)) {
            check(checker.get() === newChecker) { "A transaction signature checker is already installed" }
        }
    }

    /** Whether a checker is installed (for start-up reporting and tests). */
    @JvmStatic
    val isInstalled: Boolean get() = checker.get() != null

    /** Checks [signature] over [txId]: as [TransactionSignature.verify], through the installed checker if there is one. */
    @JvmStatic
    fun verify(txId: SecureHash, signature: TransactionSignature) {
        val check = checker.get()
        if (check == null) {
            signature.verify(txId)
        } else {
            check.accept(txId, signature)
        }
    }
}
