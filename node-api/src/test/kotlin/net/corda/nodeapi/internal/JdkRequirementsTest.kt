package net.corda.nodeapi.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.Ignore
import org.junit.Test

/**
 * What Corda requires of the JDK, see [JdkRequirements].
 *
 * The first part tests how requirements are applied. The second part asserts, one test for each requirement, that the JDK which
 * runs the tests meets it. Such a test is disabled while its requirement is switched off, and is enabled together with it.
 */
class JdkRequirementsTest {
    private fun met(enforced: Boolean) = JdkRequirement("a feature the JDK has", enforced) { null }

    private fun notMet(enforced: Boolean) = JdkRequirement("a feature the JDK lacks", enforced) { "the JDK says no" }

    @Test(timeout = 300_000)
    fun `enforced requirement which the JDK meets is not reported`() {
        assertThat(JdkRequirements.unmet(listOf(met(enforced = true)))).isEmpty()
    }

    @Test(timeout = 300_000)
    fun `enforced requirement which the JDK does not meet is reported with its name and what is missing`() {
        val unmet = JdkRequirements.unmet(listOf(met(enforced = true), notMet(enforced = true)))
        assertThat(unmet).containsExactly("a feature the JDK lacks: the JDK says no")
    }

    @Test(timeout = 300_000)
    fun `requirement which is switched off is not asked`() {
        var asked = false
        val switchedOff = JdkRequirement("a feature nobody asks for", enforced = false) {
            asked = true
            "the JDK says no"
        }
        assertThat(JdkRequirements.unmet(listOf(switchedOff, notMet(enforced = false)))).isEmpty()
        assertThat(asked).isFalse()
    }

    @Test(timeout = 300_000)
    fun `the JDK which runs the tests meets every requirement which is enforced`() {
        assertThat(JdkRequirements.unmet()).isEmpty()
    }

    @Test(timeout = 300_000)
    fun `every requirement can be asked without an exception`() {
        // Also the ones which are switched off: the answer may be yes or no, but asking must not throw.
        for (requirement in JdkRequirements.ALL) {
            requirement.whatIsMissing()
        }
    }

    @Test(timeout = 300_000)
    fun `start-up goes on and nothing is said when nothing is missing`() {
        val said = mutableListOf<String>()
        assertThat(JdkRequirements.stopsStartUp(emptyList()) { said += it }).isFalse()
        assertThat(said).isEmpty()
    }

    @Test(timeout = 300_000)
    fun `start-up stops and says what is missing`() {
        val said = mutableListOf<String>()
        val stops = JdkRequirements.stopsStartUp(listOf("a feature: the JDK says no", "another feature: missing")) { said += it }
        assertThat(stops).isTrue()
        assertThat(said).hasSize(4)
        assertThat(said[0]).startsWith("This Java runtime (").contains(System.getProperty("java.version"))
        assertThat(said.subList(1, 3)).containsExactly("  a feature: the JDK says no", "  another feature: missing")
        assertThat(said[3]).isEqualTo("Corda will now exit...")
    }

    @Test(timeout = 300_000)
    fun `no requirement stops a start-up on the JDK which runs the tests`() {
        assertThat(JdkRequirements.stopsStartUp { throw AssertionError("Nothing should be said, but this was: $it") }).isFalse()
    }

    @Test(timeout = 300_000)
    fun `no name of a requirement has the word which the check for leaked passwords of the firewall tests reacts to`() {
        // A firewall writes the name to its log. That check takes a word with "key" before another word for the start of a secret.
        for (requirement in JdkRequirements.ALL) {
            assertThat(requirement.name.lowercase()).doesNotContain("key")
        }
    }

    // ---- What the JDK of the build is expected to have. One test for each requirement.

    @Ignore("No released Java 17 has the hybrid group yet. Enable this test, and JdkRequirements.HYBRID_KEY_EXCHANGE_GROUP, when " +
            "the JDKs which Corda supports have it.")
    @Test(timeout = 300_000)
    fun `the JDK has the hybrid key exchange group`() {
        assertThat(JdkRequirements.HYBRID_KEY_EXCHANGE_GROUP.whatIsMissing()).isNull()
    }
}
