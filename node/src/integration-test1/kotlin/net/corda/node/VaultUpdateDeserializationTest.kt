package net.corda.node

import co.paralleluniverse.strands.Strand
import junit.framework.TestCase.assertEquals
import junit.framework.TestCase.assertNotNull
import junit.framework.TestCase.assertTrue
import net.corda.core.internal.InputStreamAndHash
import net.corda.core.internal.deleteRecursively
import net.corda.core.messaging.startFlow
import net.corda.core.messaging.vaultQueryBy
import net.corda.core.utilities.getOrThrow
import net.corda.core.utilities.millis
import net.corda.core.utilities.minutes
import net.corda.core.utilities.seconds
import net.corda.flows.incompatible.version1.AttachmentIssueFlow
import net.corda.testing.core.ALICE_NAME
import net.corda.testing.core.BOB_NAME
import net.corda.testing.core.DUMMY_NOTARY_NAME
import net.corda.testing.common.internal.eventually
import net.corda.testing.core.singleIdentity
import net.corda.testing.driver.DriverParameters
import net.corda.testing.driver.NodeHandle
import net.corda.testing.driver.NodeParameters
import net.corda.testing.driver.OutOfProcess
import net.corda.testing.driver.driver
import net.corda.testing.driver.internal.incrementalPortAllocation
import net.corda.testing.flows.waitForAllFlowsToComplete
import net.corda.testing.node.NotarySpec
import net.corda.testing.node.TestCordapp
import net.corda.testing.node.internal.cordappWithPackages
import org.junit.Test
import java.util.concurrent.TimeoutException
import kotlin.io.path.div
import net.corda.contracts.incompatible.version1.AttachmentContract as AttachmentContractV1
import net.corda.flows.incompatible.version1.AttachmentFlow as AttachmentFlowV1

class VaultUpdateDeserializationTest {
    companion object {
        // uses ReceiveFinalityFlow
        val flowVersion1 = cordappWithPackages("net.corda.flows.incompatible.version1")
        // single state field of type SecureHash.SHA256 with system property driven run-time behaviour:
        // -force contract verify failure: -Dnet.corda.contracts.incompatible.AttachmentContract.fail.verify=true
        // -force contract state init failure: -Dnet.corda.contracts.incompatible.AttachmentContract.fail.state=true
        val contractVersion1 = cordappWithPackages("net.corda.contracts.incompatible.version1")

        // How long to wait for a flow that is expected to complete. The first flows of a run can take more than 30 seconds on
        // a slow database, and every test has 300 seconds in total.
        private val flowTimeout = 2.minutes

        fun driverParameters(cordapps: List<TestCordapp>): DriverParameters {
            return DriverParameters(
                portAllocation = incrementalPortAllocation(),
                inMemoryDB = false,
                startNodesInProcess = false,
                notarySpecs = listOf(NotarySpec(DUMMY_NOTARY_NAME)),
                cordappsForAllNodes = cordapps
            )
        }
    }

    /*
     * Transaction sent from A -> B with Notarisation
     * Test that a deserialization error is raised where the receiver node of a transaction has an incompatible contract jar.
     * But only on new transactions, and not in the back chain.
     * In the case of a notarised transaction, a deserialisation error is thrown in the receiver in the second phase of finality
     * when updating the vault.  The sender will not block, and the back chain is successfully recorded
     * on the receiver even though those states have deserialization errors too.  The flow on the receiver is hospitalised.
     * The flow will be retried by the receiver upon installing the correct contract jar
     * version at the receiver and re-starting the node.
     */
    @Test(timeout = 300_000)
    fun `Notarised transaction fails but back chain succeeds upon receiver deserialization failure when using incompatible contract jar`() {
        driver(driverParameters(listOf(flowVersion1, contractVersion1))) {
            val alice = startNode(NodeParameters(additionalCordapps = listOf(flowVersion1, contractVersion1)),
                    providedName = ALICE_NAME).getOrThrow()
            val bob = startNode(NodeParameters(additionalCordapps = listOf(flowVersion1, contractVersion1),
                    systemProperties = mapOf("net.corda.contracts.incompatible.AttachmentContract.fail.state" to "true")),
                    providedName = BOB_NAME).getOrThrow()

            val (inputStream, hash) = InputStreamAndHash.createInMemoryTestZip(1024, 0)
            alice.rpc.uploadAttachment(inputStream)

            val stx = alice.rpc.startFlow(::AttachmentIssueFlow, hash, defaultNotaryIdentity).returnValue.getOrThrow(flowTimeout)
            val spendableState = stx.coreTransaction.outRef<AttachmentContractV1.State>(0)

            alice.rpc.startFlow(::AttachmentFlowV1, bob.nodeInfo.singleIdentity(), defaultNotaryIdentity, hash, spendableState).returnValue.getOrThrow(flowTimeout)

            assertEquals(0, bob.rpc.vaultQueryBy<AttachmentContractV1.State>().states.size)
            assertEquals(1, alice.rpc.vaultQueryBy<AttachmentContractV1.State>().states.size)
            // check transaction records
            @Suppress("DEPRECATION")
            assertEquals(2, alice.rpc.internalVerifiedTransactionsSnapshot().size)  // both
            @Suppress("DEPRECATION")
            assertEquals(1, bob.rpc.internalVerifiedTransactionsSnapshot().size)  // issuance only

            // restart Bob with correct contract jar version
            (bob as OutOfProcess).process.destroyForcibly()
            bob.stop()
            (baseDirectory(BOB_NAME) / "cordapps").deleteRecursively()

            val restartedBob = startNode(NodeParameters(additionalCordapps = listOf(flowVersion1, contractVersion1)),
                    providedName = BOB_NAME).getOrThrow()
            // original hospitalized transaction should now have been re-processed with correct contract jar
            assertEquals(1, waitForVaultUpdate(restartedBob))
            assertEquals(1, alice.rpc.vaultQueryBy<AttachmentContractV1.State>().states.size)
            @Suppress("DEPRECATION")
            assertEquals(2, restartedBob.rpc.internalVerifiedTransactionsSnapshot().size)  // both
            assertEquals(1, restartedBob.rpc.vaultQueryBy<AttachmentContractV1.State>().states.size)
        }
    }

    /*
     * Transaction sent from A -> B with Notarisation
     *
     * Test original deserialization failure behaviour by setting a new configurable java system property.
     * The ledger will enter an inconsistent state from which is cannot auto-recover.
     */
    @Test(timeout=300_000)
    fun `Notarised transaction when using incompatible contract jar and overriden system property`() {
        driver(driverParameters(listOf(flowVersion1, contractVersion1))) {
            val alice = startNode(NodeParameters(additionalCordapps = listOf(flowVersion1, contractVersion1)),
                    providedName = ALICE_NAME).getOrThrow()
            val bob = startNode(NodeParameters(additionalCordapps = listOf(flowVersion1, contractVersion1),
                    systemProperties = mapOf("net.corda.contracts.incompatible.AttachmentContract.fail.state" to "true",
                    "net.corda.vaultupdate.ignore.transaction.deserialization.errors" to "true",
                    "net.corda.recordtransaction.signature.verification.disabled" to "true")),
                    providedName = BOB_NAME).getOrThrow()

            val (inputStream, hash) = InputStreamAndHash.createInMemoryTestZip(1024, 0)
            alice.rpc.uploadAttachment(inputStream)

            val stx = alice.rpc.startFlow(::AttachmentIssueFlow, hash, defaultNotaryIdentity).returnValue.getOrThrow(flowTimeout)
            val spendableState = stx.coreTransaction.outRef<AttachmentContractV1.State>(0)

            // Flow completes successfully (deserialisation error on Receiver node is ignored)
            alice.rpc.startFlow(::AttachmentFlowV1, bob.nodeInfo.singleIdentity(), defaultNotaryIdentity, hash, spendableState).returnValue.getOrThrow(flowTimeout)

            // sender node correctly updated
            @Suppress("DEPRECATION")
            assertEquals(2, alice.rpc.internalVerifiedTransactionsSnapshot().size)
            assertEquals(1, alice.rpc.vaultQueryBy<AttachmentContractV1.State>().states.size)

            // receiver node has transaction but vault not updated!
            // The receiver records the transaction after the sender's flow has returned, so wait for it.
            eventually(duration = flowTimeout, waitBetween = 500.millis) {
                @Suppress("DEPRECATION")
                assertEquals(2, bob.rpc.internalVerifiedTransactionsSnapshot().size)
            }
            assertEquals(0, bob.rpc.vaultQueryBy<AttachmentContractV1.State>().states.size)
        }
    }

    /*
     * Transaction sent from A -> B without Notarisation
     * Test that a deserialization error is raised where the receiver node of a finality flow has an incompatible contract jar.
     * The ledger will be temporarily inconsistent until the correct contract jar version is installed and the receiver node is re-started.
     */
    @Test(timeout=300_000)
	fun `un-notarised transaction is hospitalized at receiver upon deserialization failure in vault update when using incompatible contract jar`() {
        driver(driverParameters(emptyList())) {
            val alice = startNode(NodeParameters(additionalCordapps = listOf(flowVersion1, contractVersion1)),
                    providedName = ALICE_NAME).getOrThrow()
            val bob = startNode(NodeParameters(additionalCordapps = listOf(flowVersion1, contractVersion1),
                    systemProperties = mapOf("net.corda.contracts.incompatible.AttachmentContract.fail.state" to "true")),
                    providedName = BOB_NAME).getOrThrow()

            val (inputStream, hash) = InputStreamAndHash.createInMemoryTestZip(1024, 0)
            alice.rpc.uploadAttachment(inputStream)

            // ISSUE: exception is not propagating from Receiver
            try {
                alice.rpc.startFlow(::AttachmentFlowV1, bob.nodeInfo.singleIdentity(), defaultNotaryIdentity, hash, null).returnValue.getOrThrow(30.seconds)
            }
            catch(e: TimeoutException) {
                println("Alice: Timeout awaiting flow completion.")
            }
            assertEquals(0, bob.rpc.vaultQueryBy<AttachmentContractV1.State>().states.size)
            // check transaction records
            @Suppress("DEPRECATION")
            assertTrue(alice.rpc.internalVerifiedTransactionsSnapshot().isNotEmpty())
            @Suppress("DEPRECATION")
            assertTrue(bob.rpc.internalVerifiedTransactionsSnapshot().isEmpty())

            // restart Bob with correct contract jar version
            (bob as OutOfProcess).process.destroyForcibly()
            bob.stop()
            (baseDirectory(BOB_NAME) / "cordapps").deleteRecursively()

            val restartedBob = startNode(NodeParameters(additionalCordapps = listOf(flowVersion1, contractVersion1)),
                    providedName = BOB_NAME).getOrThrow()
            // original hospitalized transaction should now have been re-processed with correct contract jar
            assertEquals(1, waitForVaultUpdate(restartedBob))
            @Suppress("DEPRECATION")
            assertTrue(restartedBob.rpc.internalVerifiedTransactionsSnapshot().isNotEmpty())
        }
    }

    /*
     * Transaction sent from A -> B without Notarisation
     * Test original deserialization failure behaviour by setting a new configurable java system property.
     * The ledger will enter an inconsistent state from which is cannot auto-recover.
     */
    @Test(timeout = 300_000)
    fun `un-notarised transaction ignores deserialization failure in vault update when using incompatible contract jar and overriden system property`() {
        driver(driverParameters(emptyList())) {
            val alice = startNode(NodeParameters(additionalCordapps = listOf(flowVersion1, contractVersion1)),
                    providedName = ALICE_NAME).getOrThrow()
            val bob = startNode(NodeParameters(additionalCordapps = listOf(flowVersion1, contractVersion1),
                    systemProperties = mapOf(
                            "net.corda.contracts.incompatible.AttachmentContract.fail.state" to "true",
                            "net.corda.vaultupdate.ignore.transaction.deserialization.errors" to "true",
                            "net.corda.recordtransaction.signature.verification.disabled" to "true")),
                    providedName = BOB_NAME).getOrThrow()

            val (inputStream, hash) = InputStreamAndHash.createInMemoryTestZip(1024, 0)
            alice.rpc.uploadAttachment(inputStream)

            // Note: TransactionDeserialisationException is swallowed on the receiver node (without updating the vault).
            val stx = alice.rpc.startFlow(::AttachmentFlowV1, bob.nodeInfo.singleIdentity(), defaultNotaryIdentity, hash, null).returnValue.getOrThrow(flowTimeout)
            println("Alice txId: ${stx.id}")

            waitForAllFlowsToComplete(bob)
            val txId = bob.rpc.stateMachineRecordedTransactionMappingSnapshot().single().transactionId
            println("Bob txId: $txId")

            assertEquals(0, bob.rpc.vaultQueryBy<AttachmentContractV1.State>().states.size)

            // restart Bob with correct contract jar version
            (bob as OutOfProcess).process.destroyForcibly()
            bob.stop()
            (baseDirectory(BOB_NAME) / "cordapps").deleteRecursively()

            val restartedBob = startNode(NodeParameters(additionalCordapps = listOf(flowVersion1, contractVersion1)),
                    providedName = BOB_NAME).getOrThrow()
            // transaction recorded
            @Suppress("DEPRECATION")
            assertNotNull(restartedBob.rpc.internalFindVerifiedTransaction(txId))
            // but vault states not updated
            assertEquals(0, restartedBob.rpc.vaultQueryBy<AttachmentContractV1.State>().states.size)
        }
    }

    private fun waitForVaultUpdate(nodeHandle: NodeHandle, maxIterations: Int = 5, iterationDelay: Long = 500): Int {
        repeat((0..maxIterations).count()) {
            val count = nodeHandle.rpc.vaultQueryBy<AttachmentContractV1.State>().states
            if (count.isNotEmpty()) {
                return count.size
            }
            Strand.sleep(iterationDelay)
        }
        return 0
    }
}

