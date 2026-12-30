package net.corda.opentelemetrydriver

import org.junit.Assert.assertTrue
import org.junit.Test

class OpenTelemetryDriverTest {
    /**
     * Creating the driver creates the OTLP exporters, which fails if the OkHttp, Okio and Kotlin versions do not work together.
     */
    @Test(timeout = 300_000)
    fun `driver can be created and records spans`() {
        val driver = OpenTelemetryDriver("test-service")
        try {
            val span = driver.openTelemetry.getTracer("test").spanBuilder("test-span").startSpan()
            assertTrue(span.isRecording)
            span.end()
        } finally {
            driver.shutdown()
        }
    }
}
