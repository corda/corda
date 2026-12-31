package net.corda.node.utilities.logging

import net.corda.node.internal.NodeStartup
import org.apache.logging.log4j.Level
import org.apache.logging.log4j.core.Appender
import org.apache.logging.log4j.core.LoggerContext
import org.apache.logging.log4j.core.config.ConfigurationFactory
import org.apache.logging.log4j.core.config.ConfigurationSource
import org.apache.logging.log4j.core.impl.ContextDataFactory
import org.apache.logging.log4j.core.impl.Log4jLogEvent
import org.apache.logging.log4j.message.SimpleMessage
import org.assertj.core.api.Assertions.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Loads the log4j2.xml which is shipped in the node with the system properties that [NodeStartup] sets from the command line. Log4j carries on
 * when an appender is missing or a pattern leaves something out, so a mistake in the file silently loses logging.
 */
class NodeLog4jConfigTest {
    private companion object {
        private const val CONSOLE_LOGGING_ENABLED = "consoleLoggingEnabled"
        private const val CONSOLE_LOG_LEVEL = "consoleLogLevel"
        private const val LOG_PATH = "log-path"
        private const val CONSOLE_APPENDER = "Console-Appender"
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

    @Test(timeout=300_000)
    fun `context data is logged to the console and the log files`() {
        for (appenderName in listOf(CONSOLE_APPENDER, "RollingFile-Appender", "Diagnostic-RollingFile-Appender")) {
            assertThat(output(appenderName, contextData = mapOf("flow-id" to "1234"))).`as`(appenderName).contains("test message {flow-id=1234}")
        }
    }

    private fun consoleOutput(consoleLoggingEnabled: String?, consoleLogLevel: String?): String {
        return output(CONSOLE_APPENDER, consoleLoggingEnabled, consoleLogLevel)
    }

    /** Returns what the appender writes for an error with an exception. */
    private fun output(
            appenderName: String,
            consoleLoggingEnabled: String? = null,
            consoleLogLevel: String? = null,
            contextData: Map<String, String> = emptyMap()
    ): String {
        setProperty(CONSOLE_LOGGING_ENABLED, consoleLoggingEnabled)
        setProperty(CONSOLE_LOG_LEVEL, consoleLogLevel)
        val context = LoggerContext("NodeLog4jConfigTest")
        val source = ConfigurationSource.fromUri(NodeStartup::class.java.getResource("/log4j2.xml").toURI())
        context.start(ConfigurationFactory.getInstance().getConfiguration(context, source))
        try {
            val appender = context.configuration.getAppender<Appender>(appenderName)
            assertThat(appender)
                    .`as`("$appenderName with $CONSOLE_LOGGING_ENABLED=$consoleLoggingEnabled, $CONSOLE_LOG_LEVEL=$consoleLogLevel")
                    .isNotNull()
            val event = Log4jLogEvent.newBuilder()
                    .setLoggerName("net.corda.Test")
                    .setLevel(Level.ERROR)
                    .setMessage(SimpleMessage("test message"))
                    .setThrown(IllegalStateException("test exception"))
                    .setContextData(ContextDataFactory.createContextData(contextData))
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
