package net.corda.nodeapi.internal

import net.corda.nodeapi.internal.protonwrapper.netty.JdkHybridGroupCheck

/**
 * Something a node needs of the JDK it runs on, beyond the Java version.
 *
 * @property name What is required, in words for an operator. A firewall writes it to its log, so it must not put a word with "key"
 * before another word: the check for leaked passwords which the firewall's tests run over the log takes that for a secret.
 * @property enforced Whether a node refuses to start on a JDK which does not meet the requirement. A requirement which is not
 * enforced is not looked at when a node starts.
 * @param missing Asks the running JDK. Returns `null` if it meets the requirement, and otherwise what it lacks, in words for an
 * operator.
 */
class JdkRequirement(val name: String, val enforced: Boolean, private val missing: () -> String?) {
    /** `null` if the running JDK meets the requirement, and otherwise what it lacks. */
    fun whatIsMissing(): String? = missing()
}

/**
 * What a node needs of the JDK it runs on, beyond the Java version. A requirement asks the JDK itself and does not compare version
 * numbers: a feature can arrive with an update of a Java release, as the hybrid key exchange group does for Java 17, and at a
 * different time for each vendor.
 *
 * A requirement starts here switched off, with [JdkRequirement.enforced] `false`, while not every JDK which Corda supports has
 * the feature. It is switched on in this one place when they do, and a node or a Corda Firewall then refuses to start on a JDK
 * without the feature ([stopsStartUp]). `JdkRequirementsTest` has an assertion for each requirement that the JDK of the build meets
 * it. That assertion is disabled for as long as the requirement is switched off, and is to be enabled together with it.
 */
object JdkRequirements {
    /**
     * The TLS engine of the JDK offers the hybrid key exchange group, so that the connections on that engine can use it: the P2P
     * connections of a node unless it has `useOpenSsl`, its RPC connections, and every connection of a Corda Firewall.
     *
     * Switched off: no released Java 17 has the group yet. The check is the one a node logs at start-up, for the TLS versions
     * which Corda supports. It follows the system property `jdk.tls.namedGroups`, so a JVM which is told to leave the group out
     * does not meet the requirement either.
     */
    val HYBRID_KEY_EXCHANGE_GROUP = JdkRequirement(
            "TLS 1.3 hybrid named group ${ArtemisTcpTransport.HYBRID_KEY_EXCHANGE_GROUP} in the Java TLS engine",
            enforced = false
    ) {
        val result = JdkHybridGroupCheck.check()
        if (result.offersHybridGroup) null else result.message
    }

    val ALL: List<JdkRequirement> = listOf(HYBRID_KEY_EXCHANGE_GROUP)

    /**
     * What the running JDK lacks of the [requirements] which are enforced: one entry for each which it does not meet, and none if
     * it meets them all. Requirements which are not enforced are not asked.
     */
    fun unmet(requirements: List<JdkRequirement> = ALL): List<String> {
        return requirements.filter { it.enforced }.mapNotNull { requirement ->
            requirement.whatIsMissing()?.let { "${requirement.name}: $it" }
        }
    }

    /**
     * For the start-up of a node or a Corda Firewall. If the running JDK lacks something of the requirements which are enforced,
     * this says what, one line at a time with [say], and returns true: the process must not start then. If nothing is missing
     * it says nothing and returns false.
     *
     * No requirement is switched on yet, so today this stops nothing and asks the JDK nothing.
     */
    fun stopsStartUp(unmet: List<String> = unmet(), say: (String) -> Unit): Boolean {
        if (unmet.isEmpty()) return false
        val runtime = "${System.getProperty("java.vendor")} ${System.getProperty("java.version")}"
        say("This Java runtime ($runtime) lacks what this version of Corda requires:")
        unmet.forEach { say("  $it") }
        say("Corda will now exit...")
        return true
    }
}
