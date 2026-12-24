package net.corda.core.internal.utilities

import net.corda.core.crypto.SecureHash
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.lang.management.ManagementFactory
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.LongAdder
import kotlin.concurrent.thread

/**
 * Micro-benchmark of [PrivateInterner] under contention (issue-and-pay-25k, T13 round 3). Runs only with
 * `FLOW_LOCKS_BENCHMARK=1` in the environment:
 * `FLOW_LOCKS_BENCHMARK=1 ./gradlew :core:test --tests '*PrivateInternerContentionBenchmark'`.
 *
 * Each thread repeats what a node does when it hashes a transaction's components: a double SHA-256 of new data (a
 * component or nonce hash, interned as a new value), then looks up a value the interner already holds (an existing
 * hash, as deserialisation does). The old code interned the inner hash of the double SHA-256 too ("2 new values per
 * hash"); the new code doesn't ("1"). Measured per concurrency level and thread count: hashes per second and process
 * CPU per hash.
 */
class PrivateInternerContentionBenchmark {
    private val measureMillis = Integer.getInteger("flowlocks.measureMillis", 3_000).toLong()
    private val rounds = Integer.getInteger("flowlocks.rounds", 3)
    private val hot = (0 until 1_000).map { i -> SecureHash.SHA256(MessageDigest.getInstance("SHA-256").digest(byteArrayOf(i.toByte(), (i shr 8).toByte()))) }

    private class Variant(val name: String, val level: Int, val internInner: Boolean)

    private class Result(val hashesPerSecond: Double, val cpuMicrosPerHash: Double)

    private fun measure(variant: Variant, threads: Int): Result {
        val interner = PrivateInterner<SecureHash>(AlwaysInternableVerifier(), variant.level)
        hot.forEach { interner.intern(it) }
        val hotCopies = hot.map { it.bytes.copyOf() }
        val running = AtomicBoolean(true)
        val done = LongAdder()
        val started = CountDownLatch(threads)
        val workers = (0 until threads).map { t ->
            thread(name = "interner-bench-$t") {
                val digest = MessageDigest.getInstance("SHA-256")
                val data = ByteArray(40)
                data[0] = t.toByte()
                data[1] = (t shr 8).toByte()
                var n = 0L
                started.countDown()
                while (running.get()) {
                    n++
                    for (i in 0 until 8) data[8 + i] = (n shr (i * 8)).toByte()
                    val inner = digest.digest(data)
                    if (variant.internInner) interner.intern(SecureHash.SHA256(inner))
                    interner.intern(SecureHash.SHA256(digest.digest(inner)))
                    interner.intern(SecureHash.SHA256(hotCopies[(n % hotCopies.size).toInt()]))
                    done.increment()
                }
            }
        }
        started.await()
        Thread.sleep(1_000) // warm-up
        val cpu = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
        val before = done.sum()
        val cpu0 = cpu.processCpuTime
        val t0 = System.nanoTime()
        Thread.sleep(measureMillis)
        val elapsed = System.nanoTime() - t0
        val hashes = done.sum() - before
        val cpuNanos = cpu.processCpuTime - cpu0
        running.set(false)
        workers.forEach { it.join() }
        System.gc()
        return Result(hashes * 1e9 / elapsed, cpuNanos / 1e3 / hashes)
    }

    @Test(timeout = 1_800_000)
    fun `interner under contention`() {
        assumeTrue("Set FLOW_LOCKS_BENCHMARK=1 to run", System.getenv("FLOW_LOCKS_BENCHMARK") != null)
        val variants = listOf(
                Variant("before: level 4, 2 new values per hash", 4, true),
                Variant("level 4, 1 new value per hash", 4, false),
                Variant("level 16, 1 new value per hash", 16, false),
                Variant("level 64, 1 new value per hash", 64, false),
                Variant("level 256, 1 new value per hash", 256, false),
                Variant("after: default level ${PrivateInterner.DEFAULT_CONCURRENCY_LEVEL}, 2 new values per hash", PrivateInterner.DEFAULT_CONCURRENCY_LEVEL, true),
                Variant("after: default level ${PrivateInterner.DEFAULT_CONCURRENCY_LEVEL}, 1 new value per hash", PrivateInterner.DEFAULT_CONCURRENCY_LEVEL, false)
        )
        val threadCounts = listOf(8, 128, 256)
        val results = LinkedHashMap<Pair<Int, Variant>, MutableList<Result>>()
        repeat(rounds) { round ->
            for (threads in threadCounts) {
                val order = if (round % 2 == 0) variants else variants.reversed()
                for (variant in order) {
                    val result = measure(variant, threads)
                    results.getOrPut(threads to variant) { mutableListOf() } += result
                    println("round ${round + 1}, $threads threads, ${variant.name}: %.0f hashes/s, CPU %.2f µs/hash"
                            .format(result.hashesPerSecond, result.cpuMicrosPerHash))
                }
            }
        }
        val report = buildString {
            appendLine("${Runtime.getRuntime().availableProcessors()} processors, $rounds rounds of ${measureMillis / 1000.0} s per variant (median)")
            appendLine()
            appendLine("| Threads | Variant | Hashes/s | CPU µs per hash |")
            appendLine("|---:|---|---:|---:|")
            for ((key, list) in results.entries.sortedBy { it.key.first }) {
                fun median(f: (Result) -> Double) = list.map(f).sorted()[list.size / 2]
                appendLine("| ${key.first} | ${key.second.name} | %.0f | %.2f |".format(median { it.hashesPerSecond }, median { it.cpuMicrosPerHash }))
            }
        }
        println(report)
        File("build/flow-locks-benchmark").apply { mkdirs() }.resolve("interner.md").writeText(report)
    }
}
