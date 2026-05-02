package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Stress / edge-case coverage for JNI exception handling paths that previously
 * leaked C-heap allocations or could dereference a NULL stack_str:
 *
 * - quickjs/native/jni/exception_util.c
 * - quickjs/native/jni/js_value_util.c
 * - quickjs/native/jni/mapping/js_value_to_jobject.c
 *
 * The tests below repeatedly trigger those paths. A regression that
 * reintroduces the NULL-deref would crash the JVM (SIGSEGV) and fail the
 * build; a regression that reintroduces the leaks would show up as
 * unbounded native memory growth in CI memory-constrained runs.
 */
class JniExceptionLeakTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun syntaxErrorsDoNotCrashOverManyIterations() = runTest {
        val quickJs = QuickJs.create(Dispatchers.Default)
        try {
            repeat(ITERATIONS) { i ->
                assertFailsWith<QuickJsException> {
                    quickJs.evaluate<Any?>("@@@ invalid $i @@@")
                }
            }
        } finally {
            quickJs.close()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun runtimeErrorsWithStackTracesDoNotCrashOverManyIterations() = runTest {
        val quickJs = QuickJs.create(Dispatchers.Default)
        try {
            val before = quickJs.memoryUsage.memoryUsedSize
            repeat(ITERATIONS) { i ->
                assertFailsWith<QuickJsException> {
                    quickJs.evaluate<Any?>(
                        """
                        function inner(i) { throw new Error("boom " + i); }
                        function outer(i) { return inner(i); }
                        outer($i);
                        """.trimIndent()
                    )
                }
            }
            quickJs.gc()
            val after = quickJs.memoryUsage.memoryUsedSize
            // QuickJS-internal memory must not grow unbounded across
            // thousands of thrown-and-freed errors.
            assertTrue(
                after - before < 1_000_000,
                "QuickJS heap grew by ${after - before} bytes after $ITERATIONS errors",
            )
        } finally {
            quickJs.close()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun errorsWithNonStringStackDoNotCrash() = runTest {
        val quickJs = QuickJs.create(Dispatchers.Default)
        try {
            // Plain object stack: JS_ToCString returns "[object Object]".
            assertFailsWith<QuickJsException> {
                quickJs.evaluate<Any?>(
                    """
                    const err = new Error("custom");
                    err.stack = {};
                    throw err;
                    """.trimIndent()
                )
            }
            // Null-prototype object: JS_ToCString may fail and return NULL.
            // Without the fallback fix this would dereference NULL in strlen.
            assertFailsWith<QuickJsException> {
                quickJs.evaluate<Any?>(
                    """
                    const err = new Error("custom");
                    err.stack = Object.create(null);
                    throw err;
                    """.trimIndent()
                )
            }
        } finally {
            quickJs.close()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun interruptExceptionsDoNotCrashOrLeak() = runTest {
        val quickJs = QuickJs.create(Dispatchers.Default)
        try {
            quickJs.evaluationTimeoutMillis = 5
            repeat(INTERRUPT_ITERATIONS) {
                assertFailsWith<QuickJsException> {
                    quickJs.evaluate<Any?>("while (true) {}")
                }
            }
        } finally {
            quickJs.close()
        }
    }

    companion object {
        private const val ITERATIONS = 2_000
        private const val INTERRUPT_ITERATIONS = 20
    }
}
