package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class JniLocalRefOverflowTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testLocalRefOverflowWithManyCallbacks() = runTest {
        val quickJs = QuickJs.create(Dispatchers.Default)
        try {
            quickJs.function("leakFunc") { args ->
                "hello"
            }

            // Execute 80,000 callbacks in a single evaluation (single JNI method frame)
            // HotSpot JVM JNI limit is typically 65,536. Exceeding it will crash JVM.
            val count = quickJs.evaluate<Int>(
                """
                var callCount = 0;
                for (var i = 0; i < 80000; i++) {
                    leakFunc("arg1", 123, { prop: "test" });
                    callCount++;
                }
                callCount;
                """.trimIndent()
            )
            assertEquals(80000, count)
        } finally {
            quickJs.close()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testLocalRefOverflowWithLargeCollection() = runTest {
        val quickJs = QuickJs.create(Dispatchers.Default)
        try {
            // Map a large collection from Kotlin to JS (20,000 items)
            // Since each item leaks multiple JNI local references, this will crash.
            val list = List(20000) { i ->
                mapOf("id" to i, "name" to "item $i")
            }
            quickJs.function("getLargeList") { list }
            
            quickJs.evaluate<Any?>("getLargeList()")
        } finally {
            quickJs.close()
        }
    }
}
