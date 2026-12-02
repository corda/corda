package net.corda.testing.cordapps.workflows411

import net.corda.core.contracts.Command
import net.corda.core.contracts.CommandData
import net.corda.core.contracts.CommandWithParties
import net.corda.core.crypto.SignatureMetadata
import net.corda.core.identity.Party
import java.security.PublicKey

/**
 * Calls the copy methods of [Command], [CommandWithParties] and [SignatureMetadata] the way a CorDapp built against Corda 4.11 does.
 *
 * This file is compiled against Corda 4.11, so each call is bound to the parameters the copy method had in that version. A call that
 * gives every argument is compiled into a call to the copy method. A call that leaves arguments out is compiled into a call to a helper
 * method, which fills in the arguments left out. A later version of Corda has to keep both, with the same parameters, for a CorDapp
 * built against 4.11 to carry on working without being rebuilt.
 */
object LegacyCopyCalls {
    fun <T : CommandData> copyGivingAllArguments(command: Command<T>, signers: List<PublicKey>): Command<T> {
        return command.copy(command.value, signers)
    }

    fun <T : CommandData> copyLeavingArgumentsOut(command: Command<T>, signers: List<PublicKey>): Command<T> {
        return command.copy(signers = signers)
    }

    fun <T : CommandData> copyGivingAllArguments(
            command: CommandWithParties<T>,
            signers: List<PublicKey>,
            signingParties: List<Party>
    ): CommandWithParties<T> {
        return command.copy(signers, signingParties, command.value)
    }

    fun <T : CommandData> copyLeavingArgumentsOut(command: CommandWithParties<T>, signers: List<PublicKey>): CommandWithParties<T> {
        return command.copy(signers = signers)
    }

    fun copyGivingAllArguments(metadata: SignatureMetadata, platformVersion: Int): SignatureMetadata {
        return metadata.copy(platformVersion, metadata.schemeNumberID)
    }

    fun copyLeavingArgumentsOut(metadata: SignatureMetadata, platformVersion: Int): SignatureMetadata {
        return metadata.copy(platformVersion = platformVersion)
    }
}
