package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * RSS (Resident Set Size) leak regression test.
 *
 * Unlike [JniExceptionLeakTest] which checks QuickJS *internal* heap,
 * this test monitors the **JVM process's native memory** footprint.
 * C-heap leaks (malloc without free) in the JNI bridge do NOT show up
 * in [QuickJs.memoryUsage] — they silently grow the process RSS until
 * the OS (Android LMKD) kills the app.
 *
 * Fixed leak sites:
 *   - exception_util.c: vsnprintf result buffer not freed
 *   - exception_util.c: JNI local ref (jstring message) not deleted
 *   - js_value_util.c:  js_array_join parts[] and result not freed on error path
 *   - js_value_to_jobject.c: full_message not freed, java_message local ref leaked
 *
 * Strategy:
 *   1. Warm up to reach steady-state allocations
 *   2. Snapshot process committed memory (native + heap)
 *   3. Run thousands of exception-heavy evaluations
 *   4. Force GC and re-snapshot
 *   5. Assert native memory growth stays within bounds
 */
class NativeRssLeakTest {

    /**
     * Returns the JVM process's committed virtual memory size in bytes.
     * This includes native (C-heap) allocations — exactly what leaks
     * when malloc'd buffers aren't freed in the JNI layer.
     */
    private fun getProcessNativeMemory(): Long {
        val osBean = ManagementFactory.getOperatingSystemMXBean()
            as com.sun.management.OperatingSystemMXBean
        return osBean.committedVirtualMemorySize
    }

    /**
     * Aggressive GC to release any Java-side references so that
     * only true native leaks remain visible in the RSS delta.
     */
    private fun aggressiveGc() {
        repeat(3) {
            System.gc()
            System.runFinalization()
            Thread.sleep(50)
        }
    }

    // ---------------------------------------------------------------
    // Test 1: Deep stack traces — exercises js_error_to_string,
    //         js_array_join (parts[] leak), and full_message leak
    // ---------------------------------------------------------------
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun deepStackTraceExceptionsDoNotLeakNativeMemory() = runTest {
        val quickJs = QuickJs.create(Dispatchers.Default)
        try {
            // Build a script that creates a deep call stack before throwing
            val deepCallScript = buildString {
                // 20-level deep call chain
                for (i in 0 until 20) {
                    appendLine("function f$i(n) { return f${i + 1}(n); }")
                }
                appendLine("function f20(n) { throw new Error('deep-boom-' + n); }")
                append("f0(0);")
            }

            // Warm up phase
            repeat(WARMUP) {
                assertFailsWith<QuickJsException> {
                    quickJs.evaluate<Any?>(deepCallScript)
                }
            }
            quickJs.gc()
            aggressiveGc()

            val baselineNative = getProcessNativeMemory()

            // Stress phase
            repeat(STRESS_ITERATIONS) { i ->
                val script = deepCallScript.replace("f0(0)", "f0($i)")
                assertFailsWith<QuickJsException> {
                    quickJs.evaluate<Any?>(script)
                }
            }

            quickJs.gc()
            aggressiveGc()

            val afterNative = getProcessNativeMemory()
            val deltaMb = (afterNative - baselineNative) / (1024.0 * 1024.0)

            println(
                "[NativeRssLeakTest:deepStack] " +
                    "baseline=${baselineNative / 1024}KB " +
                    "after=${afterNative / 1024}KB " +
                    "delta=${String.format("%.2f", deltaMb)}MB " +
                    "iterations=$STRESS_ITERATIONS"
            )

            assertTrue(
                afterNative - baselineNative < MAX_NATIVE_GROWTH_BYTES,
                "Native memory grew by ${String.format("%.2f", deltaMb)}MB " +
                    "after $STRESS_ITERATIONS deep-stack exceptions " +
                    "(limit: ${MAX_NATIVE_GROWTH_BYTES / 1024 / 1024}MB)"
            )
        } finally {
            quickJs.close()
        }
    }

    // ---------------------------------------------------------------
    // Test 2: Syntax errors — exercises new_qjs_exception / 
    //         jni_throw_qjs_exception result buffer leak
    // ---------------------------------------------------------------
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun syntaxErrorsDoNotLeakNativeMemory() = runTest {
        val quickJs = QuickJs.create(Dispatchers.Default)
        try {
            // Warm up
            repeat(WARMUP) { i ->
                assertFailsWith<QuickJsException> {
                    quickJs.evaluate<Any?>("@@@ syntax_warmup_$i @@@")
                }
            }
            quickJs.gc()
            aggressiveGc()

            val baselineNative = getProcessNativeMemory()

            // Stress — each iteration creates a unique error message string
            // that must be malloc'd and free'd in exception_util.c
            repeat(STRESS_ITERATIONS) { i ->
                assertFailsWith<QuickJsException> {
                    quickJs.evaluate<Any?>(
                        "const ${"x".repeat(100)}_$i = @@@INVALID@@@;"
                    )
                }
            }

            quickJs.gc()
            aggressiveGc()

            val afterNative = getProcessNativeMemory()
            val deltaMb = (afterNative - baselineNative) / (1024.0 * 1024.0)

            println(
                "[NativeRssLeakTest:syntaxErrors] " +
                    "baseline=${baselineNative / 1024}KB " +
                    "after=${afterNative / 1024}KB " +
                    "delta=${String.format("%.2f", deltaMb)}MB " +
                    "iterations=$STRESS_ITERATIONS"
            )

            assertTrue(
                afterNative - baselineNative < MAX_NATIVE_GROWTH_BYTES,
                "Native memory grew by ${String.format("%.2f", deltaMb)}MB " +
                    "after $STRESS_ITERATIONS syntax errors " +
                    "(limit: ${MAX_NATIVE_GROWTH_BYTES / 1024 / 1024}MB)"
            )
        } finally {
            quickJs.close()
        }
    }

    // ---------------------------------------------------------------
    // Test 3: Mixed error types with multiple QuickJs instances
    //         Simulates Android TV scenario: many scraper runtimes
    //         created and destroyed in sequence
    // ---------------------------------------------------------------
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun multipleRuntimeLifecyclesDoNotLeakNativeMemory() = runTest {
        // Warm up a throwaway instance
        QuickJs.create(Dispatchers.Default).use { warmup ->
            repeat(50) { i ->
                runCatching { warmup.evaluate<Any?>("throw new Error('warmup-$i')") }
            }
        }
        aggressiveGc()

        val baselineNative = getProcessNativeMemory()

        // Simulate what NuvioTV does: create runtime → run scrapers → close → repeat
        repeat(RUNTIME_CYCLES) { cycle ->
            QuickJs.create(Dispatchers.Default).use { qjs ->
                qjs.evaluationTimeoutMillis = 2_000

                // Mix of error types per cycle
                repeat(EVALS_PER_CYCLE) { i ->
                    // Runtime error with stack
                    runCatching {
                        qjs.evaluate<Any?>(
                            """
                            function scrape_${i}() {
                                var result = JSON.parse('{"items":[]}');
                                if (!result.data) throw new Error("No data in cycle $cycle eval $i");
                                return result;
                            }
                            scrape_${i}();
                            """.trimIndent()
                        )
                    }
                    // Syntax error
                    runCatching {
                        qjs.evaluate<Any?>("var x = {{{invalid json $i}}}")
                    }
                    // Reference error
                    runCatching {
                        qjs.evaluate<Any?>("undefinedFunction_${i}()")
                    }
                    // Type error
                    runCatching {
                        qjs.evaluate<Any?>("null.property_$i")
                    }
                }
                qjs.gc()
            } // .use auto-closes
        }

        aggressiveGc()

        val afterNative = getProcessNativeMemory()
        val deltaMb = (afterNative - baselineNative) / (1024.0 * 1024.0)

        println(
            "[NativeRssLeakTest:multiRuntime] " +
                "baseline=${baselineNative / 1024}KB " +
                "after=${afterNative / 1024}KB " +
                "delta=${String.format("%.2f", deltaMb)}MB " +
                "cycles=$RUNTIME_CYCLES evals/cycle=$EVALS_PER_CYCLE " +
                "total_evals=${RUNTIME_CYCLES * EVALS_PER_CYCLE * 4}"
        )

        assertTrue(
            afterNative - baselineNative < MAX_NATIVE_GROWTH_BYTES,
            "Native memory grew by ${String.format("%.2f", deltaMb)}MB " +
                "after $RUNTIME_CYCLES runtime cycles × $EVALS_PER_CYCLE evals " +
                "(${RUNTIME_CYCLES * EVALS_PER_CYCLE * 4} total evaluations, " +
                "limit: ${MAX_NATIVE_GROWTH_BYTES / 1024 / 1024}MB)"
        )
    }

    // ---------------------------------------------------------------
    // Test 4: Large error messages — amplifies per-allocation leak
    //         size to make even a single missing free() visible
    // ---------------------------------------------------------------
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun largeErrorMessagesDoNotLeakNativeMemory() = runTest {
        val quickJs = QuickJs.create(Dispatchers.Default)
        try {
            // Each error message is ~10KB, so 5000 iterations would leak ~50MB
            // if the vsnprintf result buffer isn't freed
            val bigPayload = "X".repeat(10_000)

            repeat(WARMUP) {
                runCatching {
                    quickJs.evaluate<Any?>("throw new Error('$bigPayload')")
                }
            }
            quickJs.gc()
            aggressiveGc()

            val baselineNative = getProcessNativeMemory()

            repeat(STRESS_ITERATIONS) { i ->
                assertFailsWith<QuickJsException> {
                    quickJs.evaluate<Any?>(
                        "throw new Error('iter${i}_$bigPayload')"
                    )
                }
            }

            quickJs.gc()
            aggressiveGc()

            val afterNative = getProcessNativeMemory()
            val deltaMb = (afterNative - baselineNative) / (1024.0 * 1024.0)

            println(
                "[NativeRssLeakTest:largeErrors] " +
                    "baseline=${baselineNative / 1024}KB " +
                    "after=${afterNative / 1024}KB " +
                    "delta=${String.format("%.2f", deltaMb)}MB " +
                    "iterations=$STRESS_ITERATIONS msgSize=~10KB"
            )

            // With 10KB messages × 5000 iterations, an unfixed leak would
            // accumulate ~50MB. We allow only 10MB headroom.
            assertTrue(
                afterNative - baselineNative < MAX_NATIVE_GROWTH_BYTES,
                "Native memory grew by ${String.format("%.2f", deltaMb)}MB " +
                    "after $STRESS_ITERATIONS large-message exceptions " +
                    "(limit: ${MAX_NATIVE_GROWTH_BYTES / 1024 / 1024}MB)"
            )
        } finally {
            quickJs.close()
        }
    }

    companion object {
        private const val WARMUP = 200
        private const val STRESS_ITERATIONS = 5_000
        private const val RUNTIME_CYCLES = 50
        private const val EVALS_PER_CYCLE = 100
        // 10MB max native growth — Android TV LMKD threshold is typically 100-200MB
        private const val MAX_NATIVE_GROWTH_BYTES = 10L * 1024L * 1024L
    }
}
