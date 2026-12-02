package net.corda.coretests.contracts

import net.corda.core.contracts.Command
import net.corda.core.contracts.CommandWithParties
import net.corda.core.contracts.TypeOnlyCommandData
import net.corda.core.contracts.newKeyRotationProofChainMap
import net.corda.core.crypto.Crypto
import net.corda.core.crypto.SignatureMetadata
import net.corda.core.crypto.keyrotation.crossprovider.KeyRotationProof
import net.corda.core.crypto.keyrotation.crossprovider.KeyRotationProofChain
import net.corda.testing.cordapps.workflows411.LegacyCopyCalls
import org.junit.Test
import kotlin.test.assertEquals

/**
 * Runs [LegacyCopyCalls], which is code of a CorDapp built with Kotlin 1.2 against Corda 4.11, against the current version of the
 * classes it calls. Those classes have gained a property for key rotation proofs since 4.11. If they do not keep the copy methods they
 * had in 4.11, the calls fail with [NoSuchMethodError].
 */
class LegacyCordappCopyTest {
    private class TestCommand : TypeOnlyCommandData()

    private val oldKey = Crypto.generateKeyPair(Crypto.EDDSA_ED25519_SHA512)
    private val newKey = Crypto.generateKeyPair(Crypto.EDDSA_ED25519_SHA512)
    private val signers = listOf(newKey.public)
    private val otherSigners = listOf(Crypto.generateKeyPair(Crypto.EDDSA_ED25519_SHA512).public)
    private val commandData = TestCommand()

    // The legacy CorDapp knows nothing about key rotation proofs: a copy it makes must keep the ones of the original.
    private val proofChain = KeyRotationProofChain(listOf(
            KeyRotationProof(oldKey.public, newKey.public, Crypto.doSign(oldKey.private, newKey.public.encoded))
    ))
    private val proofChains = newKeyRotationProofChainMap().apply { put(newKey.public, proofChain) }

    @Test(timeout = 300_000)
    fun `legacy CorDapp copies a Command`() {
        val command = Command(commandData, signers, proofChains)
        val expected = Command(commandData, otherSigners, proofChains)

        assertEquals(expected, LegacyCopyCalls.copyGivingAllArguments(command, otherSigners))
        assertEquals(expected, LegacyCopyCalls.copyLeavingArgumentsOut(command, otherSigners))
    }

    @Test(timeout = 300_000)
    fun `legacy CorDapp copies a CommandWithParties`() {
        val command = CommandWithParties(signers, emptyList(), commandData, proofChains)
        val expected = CommandWithParties(otherSigners, emptyList(), commandData, proofChains)

        assertEquals(expected, LegacyCopyCalls.copyGivingAllArguments(command, otherSigners, emptyList()))
        assertEquals(expected, LegacyCopyCalls.copyLeavingArgumentsOut(command, otherSigners))
    }

    @Test(timeout = 300_000)
    fun `legacy CorDapp copies a SignatureMetadata`() {
        val schemeNumberID = Crypto.EDDSA_ED25519_SHA512.schemeNumberID
        val metadata = SignatureMetadata(1, schemeNumberID, proofChain)
        val expected = SignatureMetadata(2, schemeNumberID, proofChain)

        assertEquals(expected, LegacyCopyCalls.copyGivingAllArguments(metadata, 2))
        assertEquals(expected, LegacyCopyCalls.copyLeavingArgumentsOut(metadata, 2))
    }
}
