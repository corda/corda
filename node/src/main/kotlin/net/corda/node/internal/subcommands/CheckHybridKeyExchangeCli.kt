package net.corda.node.internal.subcommands

import net.corda.cliutils.CliWrapperBase
import net.corda.cliutils.ExitCodes
import net.corda.core.utilities.loggerFor
import net.corda.node.SharedNodeCmdLineOptions
import net.corda.node.internal.initLogging
import net.corda.nodeapi.internal.ArtemisTcpTransport
import net.corda.nodeapi.internal.protonwrapper.netty.JdkHybridGroupCheck
import net.corda.nodeapi.internal.protonwrapper.netty.JdkHybridGroupCheckResult
import picocli.CommandLine.Mixin
import kotlin.io.path.exists

/**
 * Runs the check which a node makes at start-up, see [JdkHybridGroupCheck], without starting the node: whether the TLS engine of
 * the JDK which runs this command offers the hybrid key exchange group. An operator can so try a JDK, or a JVM setting, before a
 * node is started with it.
 *
 * The exit code is [ExitCodes.SUCCESS] if the group is offered, and [ExitCodes.FAILURE] if it is not or the check failed.
 */
internal class CheckHybridKeyExchangeCli(
        private val check: (List<String>) -> JdkHybridGroupCheckResult = { JdkHybridGroupCheck.check(it) },
        private val print: (String) -> Unit = ::println
) : CliWrapperBase(COMMAND, "Check whether the TLS implementation of this JVM offers the hybrid key exchange group " +
        "${ArtemisTcpTransport.HYBRID_KEY_EXCHANGE_GROUP}, without starting the node.") {
    internal companion object {
        const val COMMAND = "check-hybrid-key-exchange"
        private val logger by lazy { loggerFor<CheckHybridKeyExchangeCli>() }
    }

    @Mixin
    private val cmdLineOptions = SharedNodeCmdLineOptions()

    override fun initLogging(): Boolean = initLogging(cmdLineOptions.baseDirectory)

    override fun runProgram(): Int {
        val configured = configuredTlsVersions()
        val tlsVersions = configured ?: ArtemisTcpTransport.TLS_VERSIONS
        if (configured == null) {
            val configFile = cmdLineOptions.configFile
            if (configFile.exists()) {
                say("The node configuration $configFile has errors, so the TLS versions of the node are not known. The check is made " +
                        "for the default TLS versions $tlsVersions, which the node may not use.")
            } else {
                say("No node configuration was read from $configFile. The check is made for the default TLS versions $tlsVersions.")
            }
        }
        val result = check(tlsVersions)
        result.logTo(logger)
        print(result.message)
        return if (result.offersHybridGroup) ExitCodes.SUCCESS else ExitCodes.FAILURE
    }

    private fun say(message: String) {
        logger.info(message)
        print(message)
    }

    /**
     * The TLS versions of the node whose configuration the command line names, or `null` if there is no configuration which can be
     * read. The command is also for a JDK which no node runs on yet, so a missing configuration is not an error. A configuration
     * with errors is none either: the command says so, because its answer may then be for other versions than the node's.
     */
    private fun configuredTlsVersions(): List<String>? {
        val rawConfig = cmdLineOptions.rawConfiguration().optional ?: return null
        return cmdLineOptions.parseConfiguration(rawConfig).optional?.p2pSslOptions?.tlsVersions
    }
}
