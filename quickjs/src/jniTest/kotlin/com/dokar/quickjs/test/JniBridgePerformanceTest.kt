package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Performance benchmark tests for quickjs-kt JNI bridge.
 *
 * These tests measure execution time for various JS↔Java bridge operations.
 * Run BEFORE and AFTER optimizations to compare results.
 *
 * Usage:
 *   ./gradlew :quickjs:jvmTest --tests "com.dokar.quickjs.test.JniBridgePerformanceTest" 2>&1 | tee benchmark_results.txt
 */
class JniBridgePerformanceTest {

    /**
     * Benchmark 1: Pure JS execution speed (no JNI crossings).
     * Measures QuickJS engine performance — affected by compiler optimization flags.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun benchPureJsExecution() = runTest {
        val quickJs = QuickJs.create(Dispatchers.Default)
        try {
            // Fibonacci calculation — CPU-intensive pure JS workload
            val warmup = quickJs.evaluate<Any?>("""
                function fib(n) {
                    if (n <= 1) return n;
                    return fib(n - 1) + fib(n - 2);
                }
                fib(20);
            """.trimIndent())

            val iterations = 10
            val times = mutableListOf<Long>()
            for (i in 0 until iterations) {
                val start = System.nanoTime()
                quickJs.evaluate<Any?>("fib(30);")
                val elapsed = System.nanoTime() - start
                times.add(elapsed)
            }

            val avgMs = times.average() / 1_000_000.0
            val minMs = times.min() / 1_000_000.0
            val maxMs = times.max() / 1_000_000.0
            println("=== BENCH: Pure JS Execution (fib(30) x$iterations) ===")
            println("  Avg: %.2f ms | Min: %.2f ms | Max: %.2f ms".format(avgMs, minMs, maxMs))
            assertTrue(true)
        } finally {
            quickJs.close()
        }
    }

    /**
     * Benchmark 2: JS→Java callback overhead.
     * Measures JNI bridge crossing performance in binding_bridge.c.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun benchJsToJavaCallbacks() = runTest {
        val quickJs = QuickJs.create(Dispatchers.Default)
        try {
            quickJs.function("noop") { _: Array<Any?> -> "ok" }

            // Warmup
            quickJs.evaluate<Any?>("""
                for (var i = 0; i < 1000; i++) noop("a", 1);
            """.trimIndent())

            val callCount = 10_000
            val iterations = 5
            val times = mutableListOf<Long>()
            for (i in 0 until iterations) {
                val start = System.nanoTime()
                quickJs.evaluate<Any?>("""
                    for (var i = 0; i < $callCount; i++) {
                        noop("arg1", 123, { key: "val" });
                    }
                    true;
                """.trimIndent())
                val elapsed = System.nanoTime() - start
                times.add(elapsed)
            }

            val avgMs = times.average() / 1_000_000.0
            val perCallUs = (times.average() / callCount) / 1_000.0
            println("=== BENCH: JS→Java Callbacks (${callCount} calls x$iterations) ===")
            println("  Avg total: %.2f ms | Per call: %.2f µs".format(avgMs, perCallUs))
            assertTrue(true)
        } finally {
            quickJs.close()
        }
    }

    /**
     * Benchmark 3: Large collection JS→Java (js_value_to_jobject).
     * Measures Set/Map/Array conversion with type checking overhead.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun benchLargeArrayJsToJava() = runTest {
        val quickJs = QuickJs.create(Dispatchers.Default)
        try {
            val size = 5_000
            val iterations = 5
            val times = mutableListOf<Long>()

            for (i in 0 until iterations) {
                val start = System.nanoTime()
                quickJs.evaluate<Any?>("""
                    var arr = [];
                    for (var i = 0; i < $size; i++) {
                        arr.push({ id: i, name: "item_" + i, active: i % 2 === 0 });
                    }
                    arr;
                """.trimIndent())
                val elapsed = System.nanoTime() - start
                times.add(elapsed)
            }

            val avgMs = times.average() / 1_000_000.0
            val perItemUs = (times.average() / size) / 1_000.0
            println("=== BENCH: Large Array JS→Java ($size objects x$iterations) ===")
            println("  Avg total: %.2f ms | Per object: %.2f µs".format(avgMs, perItemUs))
            assertTrue(true)
        } finally {
            quickJs.close()
        }
    }

    /**
     * Benchmark 4: Large collection Java→JS (jobject_to_js_value).
     * Measures circular ref detection + iterator patterns.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun benchLargeCollectionJavaToJs() = runTest {
        val quickJs = QuickJs.create(Dispatchers.Default)
        try {
            val size = 5_000
            val list = List(size) { i ->
                mapOf("id" to i, "name" to "item_$i", "active" to (i % 2 == 0))
            }
            quickJs.function("getList") { list }

            // Warmup
            quickJs.evaluate<Any?>("getList();")

            val iterations = 5
            val times = mutableListOf<Long>()
            for (i in 0 until iterations) {
                val start = System.nanoTime()
                quickJs.evaluate<Any?>("getList();")
                val elapsed = System.nanoTime() - start
                times.add(elapsed)
            }

            val avgMs = times.average() / 1_000_000.0
            val perItemUs = (times.average() / size) / 1_000.0
            println("=== BENCH: Large Collection Java→JS ($size maps x$iterations) ===")
            println("  Avg total: %.2f ms | Per item: %.2f µs".format(avgMs, perItemUs))
            assertTrue(true)
        } finally {
            quickJs.close()
        }
    }

    /**
     * Benchmark 5: Object type detection overhead.
     * Measures the globalThis property lookup chain (Promise/Set/Map/Uint8Array/Int8Array checks).
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun benchObjectTypeDetection() = runTest {
        val quickJs = QuickJs.create(Dispatchers.Default)
        try {
            // Return plain objects — forces all 5 type checks to miss (worst case path)
            val iterations = 5
            val objectCount = 2_000
            val times = mutableListOf<Long>()

            for (i in 0 until iterations) {
                val start = System.nanoTime()
                quickJs.evaluate<Any?>("""
                    var results = [];
                    for (var i = 0; i < $objectCount; i++) {
                        results.push({ a: 1, b: "str", c: true, d: null, e: [1,2,3] });
                    }
                    results;
                """.trimIndent())
                val elapsed = System.nanoTime() - start
                times.add(elapsed)
            }

            val avgMs = times.average() / 1_000_000.0
            val perObjUs = (times.average() / objectCount) / 1_000.0
            println("=== BENCH: Object Type Detection ($objectCount plain objects x$iterations) ===")
            println("  Avg total: %.2f ms | Per object: %.2f µs".format(avgMs, perObjUs))
            assertTrue(true)
        } finally {
            quickJs.close()
        }
    }

    /**
     * Benchmark 6: String conversion throughput.
     * Measures GetStringUTFChars / NewStringUTF JNI overhead.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun benchStringConversion() = runTest {
        val quickJs = QuickJs.create(Dispatchers.Default)
        try {
            quickJs.function("echo") { args: Array<Any?> -> args[0] }

            // Warmup
            quickJs.evaluate<Any?>("""echo("warmup");""")

            val count = 10_000
            val iterations = 5
            val times = mutableListOf<Long>()
            for (i in 0 until iterations) {
                val start = System.nanoTime()
                quickJs.evaluate<Any?>("""
                    for (var i = 0; i < $count; i++) {
                        echo("test_string_value_" + i);
                    }
                    true;
                """.trimIndent())
                val elapsed = System.nanoTime() - start
                times.add(elapsed)
            }

            val avgMs = times.average() / 1_000_000.0
            val perCallUs = (times.average() / count) / 1_000.0
            println("=== BENCH: String Conversion ($count round-trips x$iterations) ===")
            println("  Avg total: %.2f ms | Per string: %.2f µs".format(avgMs, perCallUs))
            assertTrue(true)
        } finally {
            quickJs.close()
        }
    }

    /**
     * Benchmark 7: Simulated plugin scraping workload.
     * Mimics the real-world NuvioTV plugin scenario: build HTML-like string, 
     * parse objects, invoke callbacks, return large collection.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun benchSimulatedPluginWorkload() = runTest {
        val quickJs = QuickJs.create(Dispatchers.Default)
        try {
            quickJs.function("fetchHtml") { _: Array<Any?> ->
                // Simulates fetching HTML content (300 items)
                buildString {
                    for (i in 0 until 300) {
                        append("<div class='item' data-id='$i'>Item $i - Description text here</div>")
                    }
                }
            }

            // Warmup
            quickJs.evaluate<Any?>("""fetchHtml();""")

            val iterations = 5
            val times = mutableListOf<Long>()
            for (i in 0 until iterations) {
                val start = System.nanoTime()
                quickJs.evaluate<Any?>("""
                    var html = fetchHtml();
                    var items = [];
                    var regex = /data-id='(\d+)'>([^<]+)</g;
                    var match;
                    while ((match = regex.exec(html)) !== null) {
                        items.push({
                            id: parseInt(match[1]),
                            title: match[2],
                            url: "https://example.com/stream/" + match[1],
                            quality: match[1] % 3 === 0 ? "1080p" : "720p",
                            source: "TestProvider"
                        });
                    }
                    items;
                """.trimIndent())
                val elapsed = System.nanoTime() - start
                times.add(elapsed)
            }

            val avgMs = times.average() / 1_000_000.0
            println("=== BENCH: Simulated Plugin Workload (300 items x$iterations) ===")
            println("  Avg total: %.2f ms".format(avgMs))
            assertTrue(true)
        } finally {
            quickJs.close()
        }
    }

    /**
     * Benchmark 8: Map/Set conversion.
     * Tests Java↔JS Map and Set specific conversion paths.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun benchMapSetConversion() = runTest {
        val quickJs = QuickJs.create(Dispatchers.Default)
        try {
            val iterations = 5
            val size = 2_000
            val times = mutableListOf<Long>()

            for (i in 0 until iterations) {
                val start = System.nanoTime()
                quickJs.evaluate<Any?>("""
                    var m = new Map();
                    for (var i = 0; i < $size; i++) {
                        m.set("key_" + i, { value: i, label: "item_" + i });
                    }
                    m;
                """.trimIndent())
                val elapsed = System.nanoTime() - start
                times.add(elapsed)
            }

            val avgMs = times.average() / 1_000_000.0
            val perEntryUs = (times.average() / size) / 1_000.0
            println("=== BENCH: Map Conversion ($size entries x$iterations) ===")
            println("  Avg total: %.2f ms | Per entry: %.2f µs".format(avgMs, perEntryUs))
            assertTrue(true)
        } finally {
            quickJs.close()
        }
    }
}
