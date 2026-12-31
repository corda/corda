package net.corda.node.utilities.logging

import net.corda.node.internal.NodeStartup
import org.apache.logging.log4j.Level
import org.apache.logging.log4j.core.LoggerContext
import org.apache.logging.log4j.core.config.ConfigurationFactory
import org.apache.logging.log4j.core.config.ConfigurationSource
import org.apache.logging.log4j.core.impl.Log4jLogEvent
import org.apache.logging.log4j.message.SimpleMessage
import org.assertj.core.api.Assertions.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Loads the log4j2.xml which is shipped in the node with the system properties that [NodeStartup] sets from the command line. Log4j only
 * reports a missing appender on stderr and carries on, so a mistake in the file silently stops the node logging to the console.
 */
class NodeLog4jConfigTest {
    private companion object {
        private const val CONSOLE_LOGGING_ENABLED = "consoleLoggingEnabled"
        private const val CONSOLE_LOG_LEVEL = "consoleLogLevel"
        private const val LOG_PATH = "log-path"
        private const val STACK_TRACE_LINE = "\tat "
    }

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private val originalProperties = listOf(CONSOLE_LOGGING_ENABLED, CONSOLE_LOG_LEVEL, LOG_PATH).associate { it to System.getProperty(it) }

    @Before
    fun setLogPath() {
        System.setProperty(LOG_PATH, tempFolder.root.toString())
    }

    @After
    fun restoreProperties() {
        originalProperties.forEach { (name, value) -> setProperty(name, value) }
    }

    @Test(timeout=300_000)
    fun `errors are logged to the console without a stack trace by default`() {
        val output = consoleOutput(consoleLoggingEnabled = null, consoleLogLevel = null)
        assertThat(output).contains("[ERROR]").contains("test message").doesNotContain(STACK_TRACE_LINE)
    }

    @Test(timeout=300_000)
    fun `log-to-console at info level does not print stack traces`() {
        val output = consoleOutput(consoleLoggingEnabled = "true", consoleLogLevel = "info")
        assertThat(output).contains("[ERROR]").contains("test message").doesNotContain(STACK_TRACE_LINE)
    }

    @Test(timeout=300_000)
    fun `log-to-console at debug and trace level prints stack traces`() {
        for (level in listOf("debug", "trace")) {
            val output = consoleOutput(consoleLoggingEnabled = "true", consoleLogLevel = level)
            assertThat(output).contains("[ERROR]").contains("test message").contains(STACK_TRACE_LINE)
        }
    }

    @Test(timeout=300_000)
    fun `debug level without log-to-console does not print stack traces`() {
        val output = consoleOutput(consoleLoggingEnabled = null, consoleLogLevel = "debug")
        assertThat(output).contains("[ERROR]").contains("test message").doesNotContain(STACK_TRACE_LINE)
    }

    /** Returns what the node's console appender prints for an error with an exception. */
    private fun consoleOutput(consoleLoggingEnabled: String?, consoleLogLevel: String?): String {
        setProperty(CONSOLE_LOGGING_ENABLED, consoleLoggingEnabled)
        setProperty(CONSOLE_LOG_LEVEL, consoleLogLevel)
        val context = LoggerContext("NodeLog4jConfigTest")
        val source = ConfigurationSource.fromUri(NodeStartup::class.java.getResource("/log4j2.xml").toURI())
        context.start(ConfigurationFactory.getInstance().getConfiguration(context, source))
        try {
            val appender = context.configuration.getAppender<org.apache.logging.log4j.core.Appender>("Console-Appender")
            assertThat(appender).`as`("Console-Appender with $CONSOLE_LOGGING_ENABLED=$consoleLoggingEnabled, $CONSOLE_LOG_LEVEL=$consoleLogLevel").isNotNull()
            val event = Log4jLogEvent.newBuilder()
                    .setLoggerName("net.corda.Test")
                    .setLevel(Level.ERROR)
                    .setMessage(SimpleMessage("test message"))
                    .setThrown(IllegalStateException("test exception"))
                    .build()
            return appender.layout.toSerializable(event).toString()
        } finally {
            context.stop()
        }
    }

    private fun setProperty(name: String, value: String?) {
        if (value == null) System.clearProperty(name) else System.setProperty(name, value)
    }
}
