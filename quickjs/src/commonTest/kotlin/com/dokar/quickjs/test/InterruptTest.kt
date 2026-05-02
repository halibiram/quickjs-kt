package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.binding.function
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertFailsWith

class InterruptTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun evaluationTimeoutInterruptsInfiniteLoop() = runTest {
        val quickJs = QuickJs.create(Dispatchers.Default)
        try {
            quickJs.evaluationTimeoutMillis = 50
            withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeout(5_000) {
                    assertFailsWith<QuickJsException> {
                        quickJs.evaluate<Any?>("while (true) {}")
                    }
                }
            }
        } finally {
            quickJs.close()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun requestInterruptStopsRunningEvaluation() = runTest {
        val quickJs = QuickJs.create(Dispatchers.Default)
        val started = CompletableDeferred<Unit>()
        try {
            quickJs.function("notifyStarted") {
                started.complete(Unit)
                Unit
            }
            val job = launch(Dispatchers.Default) {
                assertFailsWith<QuickJsException> {
                    quickJs.evaluate<Any?>("notifyStarted(); while (true) {}")
                }
            }
            withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeout(5_000) {
                    started.await()
                    quickJs.requestInterrupt()
                    job.join()
                }
            }
        } finally {
            quickJs.close()
        }
    }
}
