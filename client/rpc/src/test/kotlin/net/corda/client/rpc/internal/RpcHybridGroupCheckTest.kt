package net.corda.client.rpc.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class RpcHybridGroupCheckTest {
    @Test(timeout = 300_000)
    fun `the answer of the check is logged once`() {
        val logged = AtomicBoolean()
        var count = 0
        RpcHybridGroupCheck.logOnce(logged) { count++ }
        RpcHybridGroupCheck.logOnce(logged) { count++ }
        assertThat(count).isEqualTo(1)
    }

    @Test(timeout = 300_000)
    fun `the check of the running JDK can be made and logged`() {
        // Makes the real check and writes its line to the log of this test.
        RpcHybridGroupCheck.logOnce(AtomicBoolean())
    }
}
