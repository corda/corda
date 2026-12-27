package net.corda.node.internal

import net.corda.nodeapi.internal.JdkRequirements
import org.assertj.core.api.Assertions.assertThat
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream

/** The check of [JdkRequirements] which a node makes when it starts. */
class NodeJdkRequirementsTest {
    private fun printed(block: () -> Unit): String {
        val original = System.out
        val captured = ByteArrayOutputStream()
        System.setOut(PrintStream(captured, true))
        try {
            block()
        } finally {
            System.setOut(original)
        }
        return captured.toString()
    }

    @Test(timeout = 300_000)
    fun `node starts on a JDK which meets the requirements`() {
        var lacks = true
        val output = printed { lacks = Node.lacksRequiredJdkFeatures(emptyList()) }
        assertThat(lacks).isFalse()
        assertThat(output).isEmpty()
    }

    @Test(timeout = 300_000)
    fun `node says what the JDK lacks and does not start`() {
        var lacks = false
        val output = printed { lacks = Node.lacksRequiredJdkFeatures(listOf("a feature: the JDK says no", "another feature: missing")) }
        assertThat(lacks).isTrue()
        assertThat(output).contains("a feature: the JDK says no").contains("another feature: missing").contains("Corda will now exit")
    }

    @Test(timeout = 300_000)
    fun `no requirement stops a node on the JDK which runs the tests`() {
        // Every requirement is switched off today. When one is switched on, the JDK of the build has to meet it.
        assertThat(JdkRequirements.unmet()).isEmpty()
        assertThat(Node.lacksRequiredJdkFeatures()).isFalse()
    }
}
