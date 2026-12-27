package net.corda.node.internal.subcommands

import net.corda.cliutils.ExitCodes
import net.corda.nodeapi.internal.ArtemisTcpTransport
import net.corda.nodeapi.internal.protonwrapper.netty.JdkHybridGroupCheck
import net.corda.nodeapi.internal.protonwrapper.netty.JdkHybridGroupCheckResult
import org.assertj.core.api.Assertions.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import picocli.CommandLine
import java.nio.file.Path
import kotlin.io.path.div
import kotlin.io.path.writeText

class CheckHybridKeyExchangeCliTest {
    @Rule
    @JvmField
    val temporaryFolder = TemporaryFolder()

    private val printed = mutableListOf<String>()
    private val checkedTlsVersions = mutableListOf<List<String>>()

    private fun command(baseDirectory: Path, result: JdkHybridGroupCheckResult): CheckHybridKeyExchangeCli {
        val command = CheckHybridKeyExchangeCli(check = { checkedTlsVersions += it; result }, print = { printed += it })
        CommandLine(command).parseArgs("--base-directory", baseDirectory.toString())
        return command
    }

    private fun result(offers: Boolean, failed: Boolean = false) = JdkHybridGroupCheckResult(offers, failed, "the answer")

    @Test(timeout = 300_000)
    fun `exit code is success when the group is offered`() {
        val command = command(temporaryFolder.root.toPath(), result(offers = true))
        assertThat(command.runProgram()).isEqualTo(ExitCodes.SUCCESS)
        assertThat(printed.last()).isEqualTo("the answer")
    }

    @Test(timeout = 300_000)
    fun `exit code is failure when the group is not offered or the check failed`() {
        assertThat(command(temporaryFolder.root.toPath(), result(offers = false)).runProgram()).isEqualTo(ExitCodes.FAILURE)
        assertThat(command(temporaryFolder.root.toPath(), result(offers = false, failed = true)).runProgram()).isEqualTo(ExitCodes.FAILURE)
        assertThat(printed).contains("the answer")
    }

    @Test(timeout = 300_000)
    fun `without a node configuration the default TLS versions are checked and the output says so`() {
        val baseDirectory = temporaryFolder.root.toPath()
        command(baseDirectory, result(offers = false)).runProgram()
        assertThat(checkedTlsVersions).containsExactly(ArtemisTcpTransport.TLS_VERSIONS)
        assertThat(printed.first()).startsWith("No node configuration was read from ${baseDirectory / "node.conf"}.")
        assertThat(printed).hasSize(2)
    }

    @Test(timeout = 300_000)
    fun `with a node configuration which has errors the default TLS versions are checked and the output says so`() {
        val baseDirectory = temporaryFolder.root.toPath()
        // No legal name, so this is not a node configuration, and the versions it sets are not used.
        (baseDirectory / "node.conf").writeText("""
            p2pAddress = "localhost:10002"
            tlsVersions = ["TLSv1.2"]
        """.trimIndent())
        command(baseDirectory, result(offers = false)).runProgram()
        assertThat(checkedTlsVersions).containsExactly(ArtemisTcpTransport.TLS_VERSIONS)
        assertThat(printed.first()).startsWith("The node configuration ${baseDirectory / "node.conf"} has errors")
        assertThat(printed).hasSize(2)
    }

    @Test(timeout = 300_000)
    fun `the TLS versions of the node configuration are checked`() {
        val baseDirectory = temporaryFolder.root.toPath()
        (baseDirectory / "node.conf").writeText("""
            myLegalName = "O=Bank A,L=London,C=GB"
            p2pAddress = "localhost:10002"
            rpcSettings { address = "localhost:10003", adminAddress = "localhost:10004" }
            devMode = true
            tlsVersions = ["TLSv1.2"]
        """.trimIndent())
        command(baseDirectory, result(offers = false)).runProgram()
        assertThat(checkedTlsVersions).containsExactly(listOf(ArtemisTcpTransport.TLS_1_2))
        assertThat(printed).containsExactly("the answer")
    }

    @Test(timeout = 300_000)
    fun `the command makes the check of the running JDK by default`() {
        val command = CheckHybridKeyExchangeCli(print = { printed += it })
        CommandLine(command).parseArgs("--base-directory", temporaryFolder.root.toPath().toString())
        val expected = JdkHybridGroupCheck.check()
        assertThat(command.runProgram()).isEqualTo(if (expected.offersHybridGroup) ExitCodes.SUCCESS else ExitCodes.FAILURE)
        assertThat(printed.last()).isEqualTo(expected.message)
    }
}
