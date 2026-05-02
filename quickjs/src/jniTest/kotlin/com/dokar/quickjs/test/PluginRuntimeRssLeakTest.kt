package com.dokar.quickjs.test

import com.dokar.quickjs.binding.define
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.quickJs
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.select.Elements
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.lang.management.ManagementFactory
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * End-to-end RSS leak test replicating NuvioTV's PluginRuntime.
 *
 * Simulates the real Android TV flow:
 *   1. Create QuickJS runtime
 *   2. Register __native_fetch (real HTTP via HttpURLConnection)
 *   3. Register __cheerio_* stubs (Jsoup not available in JVM test)
 *   4. Load polyfills + CryptoJS + provider script
 *   5. Call getStreams() to extract real links
 *   6. Monitor native RSS across multiple runtime lifecycles
 *
 * Providers using JSON APIs (fetch-based) will produce real links.
 * Providers needing HTML scraping (cheerio) will gracefully return [].
 */
class PluginRuntimeRssLeakTest {

    private val gson: Gson = GsonBuilder().create()
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .followRedirects(true).followSslRedirects(true).build()

    private fun getProcessNativeMemory(): Long {
        val osBean = ManagementFactory.getOperatingSystemMXBean()
            as com.sun.management.OperatingSystemMXBean
        return osBean.committedVirtualMemorySize
    }

    private fun aggressiveGc() {
        repeat(3) { System.gc(); System.runFinalization(); Thread.sleep(50) }
    }

    private fun fetchText(url: String): String? = try {
        val req = Request.Builder().url(url).header("User-Agent", "quickjs-kt-test").build()
        httpClient.newCall(req).execute().use { if (it.isSuccessful) it.body?.string() else null }
    } catch (_: Throwable) { null }

    /** Identical to PluginRuntime.performNativeFetch */
    private fun performNativeFetch(
        url: String, method: String, headersJson: String, body: String,
        inFlightCalls: MutableSet<Call>
    ): String = try {
        val headers = mutableMapOf<String, String>()
        runCatching {
            gson.fromJson(headersJson, Map::class.java)?.forEach { (k, v) ->
                if (k != null && v != null) {
                    val key = k.toString()
                    if (!key.equals("Accept-Encoding", ignoreCase = true))
                        headers[key] = v.toString()
                }
            }
        }
        if (!headers.containsKey("User-Agent"))
            headers["User-Agent"] = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"

        val rb = Request.Builder().url(url)
            .headers(Headers.headersOf(*headers.flatMap { listOf(it.key, it.value) }.toTypedArray()))
        when (method.uppercase()) {
            "POST" -> rb.post(body.toByteArray().toRequestBody(
                (headers["Content-Type"] ?: "application/x-www-form-urlencoded").toMediaType()))
            "PUT" -> rb.put(body.toByteArray().toRequestBody(
                (headers["Content-Type"] ?: "application/json").toMediaType()))
            "DELETE" -> rb.delete()
            else -> rb.get()
        }
        val call = httpClient.newCall(rb.build())
        inFlightCalls.add(call)
        try {
            call.execute().use { resp ->
                val enc = resp.header("Content-Encoding")?.lowercase()?.trim()
                val read = try {
                    val s = resp.body?.byteStream()
                    if (s == null) BoundedRead(ByteArray(0), false) else {
                        val ds: InputStream = when (enc) {
                            "gzip" -> GZIPInputStream(s); "deflate" -> InflaterInputStream(s); else -> s
                        }
                        ds.use { readBounded(it, 256 * 1024) }
                    }
                } catch (_: Exception) { BoundedRead(ByteArray(0), false) }

                val cs = resp.body?.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
                val bdy = truncate(try { String(read.bytes, cs) } catch (_: Exception) { String(read.bytes) }, 256 * 1024)
                val rh = mutableMapOf<String, String>()
                resp.headers.forEach { (n, v) -> rh[n.lowercase()] = truncate(v, 8 * 1024) }

                gson.toJson(mapOf("ok" to resp.isSuccessful, "status" to resp.code,
                    "statusText" to resp.message, "url" to resp.request.url.toString(),
                    "body" to bdy, "headers" to rh, "truncated" to read.truncated))
            }
        } finally { inFlightCalls.remove(call) }
    } catch (e: Exception) {
        gson.toJson(mapOf("ok" to false, "status" to 0, "statusText" to (e.message ?: "Fetch failed"),
            "url" to url, "body" to "", "headers" to emptyMap<String, String>()))
    }

    private data class BoundedRead(val bytes: ByteArray, val truncated: Boolean)
    private fun truncate(s: String, max: Int) = if (s.length <= max) s else s.take(max - 15) + "\n...[truncated]"
    private fun readBounded(stream: InputStream, max: Int): BoundedRead {
        val out = ByteArrayOutputStream(minOf(max, 16384)); val buf = ByteArray(8192); var rem = max
        while (rem > 0) { val n = stream.read(buf, 0, minOf(buf.size, rem)); if (n <= 0) break; out.write(buf, 0, n); rem -= n }
        return BoundedRead(out.toByteArray(), rem == 0 && stream.read() != -1)
    }

    /**
     * Runs a single provider like PluginRuntime.executePluginInternal does.
     * Returns the JSON result string from __capture_result.
     */
    private suspend fun runProvider(
        providerCode: String, cryptoJs: String?, polyfillCode: String,
        tmdbId: String, mediaType: String, season: Int?, episode: Int?
    ): String {
        var resultJson = "[]"
        val documentCache = ConcurrentHashMap<String, Document>()
        val elementCache = ConcurrentHashMap<String, Element>()
        val inFlightCalls = ConcurrentHashMap.newKeySet<Call>()
        val containsRegex = Regex(""":contains\(["']([^"']+)["']\)""")

        try {
        quickJs(Dispatchers.Default) {
            // console
            define("console") {
                function("log") { args -> null.also { println("[JS] ${args.joinToString(" ")}") } }
                function("error") { args -> null.also { System.err.println("[JS:ERR] ${args.joinToString(" ")}") } }
                function("warn") { args -> null }
                function("info") { args -> null }
                function("debug") { args -> null }
            }

            // __native_fetch — OkHttp, identical to PluginRuntime
            function("__native_fetch") { args ->
                val u = args.getOrNull(0)?.toString() ?: ""
                val m = args.getOrNull(1)?.toString() ?: "GET"
                val h = args.getOrNull(2)?.toString() ?: "{}"
                val b = args.getOrNull(3)?.toString() ?: ""
                performNativeFetch(u, m, h, b, inFlightCalls)
            }

            // __parse_url
            function("__parse_url") { args ->
                val u = args.getOrNull(0)?.toString() ?: ""
                try {
                    val url = URL(u)
                    """{"protocol":"${url.protocol}:","host":"${url.host}","hostname":"${url.host}","port":"","pathname":"${url.path ?: "/"}","search":"${if (url.query != null) "?${url.query}" else ""}","hash":""}"""
                } catch (_: Exception) {
                    """{"protocol":"","host":"","hostname":"","port":"","pathname":"/","search":"","hash":""}"""
                }
            }

            // Real Jsoup-based cheerio — matches PluginRuntime exactly
            function("__cheerio_load") { args ->
                val html = args.getOrNull(0)?.toString() ?: ""
                val docId = UUID.randomUUID().toString()
                documentCache[docId] = Jsoup.parse(html)
                docId
            }
            function("__cheerio_select") { args ->
                val docId = args.getOrNull(0)?.toString() ?: ""
                var selector = args.getOrNull(1)?.toString() ?: ""
                val doc = documentCache[docId] ?: return@function "[]"
                try {
                    selector = selector.replace(containsRegex, ":contains($1)")
                    val elements = if (selector.isEmpty()) Elements() else doc.select(selector)
                    val ids = elements.mapIndexed { index, el ->
                        val elId = "$docId:$index:${el.hashCode()}"
                        elementCache[elId] = el
                        elId
                    }
                    "[" + ids.joinToString(",") { "\"${it.replace("\"", "\\\"")}\"" } + "]"
                } catch (_: Exception) { "[]" }
            }
            function("__cheerio_find") { args ->
                val docId = args.getOrNull(0)?.toString() ?: ""
                val elementId = args.getOrNull(1)?.toString() ?: ""
                var selector = args.getOrNull(2)?.toString() ?: ""
                val element = elementCache[elementId] ?: return@function "[]"
                try {
                    selector = selector.replace(containsRegex, ":contains($1)")
                    val elements = element.select(selector)
                    val ids = elements.mapIndexed { index, el ->
                        val elId = "$docId:find:$index:${el.hashCode()}"
                        elementCache[elId] = el
                        elId
                    }
                    "[" + ids.joinToString(",") { "\"${it.replace("\"", "\\\"")}\"" } + "]"
                } catch (_: Exception) { "[]" }
            }
            function("__cheerio_text") { args ->
                val elementIds = args.getOrNull(1)?.toString() ?: ""
                elementIds.split(",").filter { it.isNotEmpty() }
                    .mapNotNull { elementCache[it]?.text() }.joinToString(" ")
            }
            function("__cheerio_html") { args ->
                val docId = args.getOrNull(0)?.toString() ?: ""
                val elementId = args.getOrNull(1)?.toString() ?: ""
                if (elementId.isEmpty()) documentCache[docId]?.html() ?: ""
                else elementCache[elementId]?.html() ?: ""
            }
            function("__cheerio_inner_html") { args ->
                val elementId = args.getOrNull(1)?.toString() ?: ""
                elementCache[elementId]?.html() ?: ""
            }
            function("__cheerio_attr") { args ->
                val elementId = args.getOrNull(1)?.toString() ?: ""
                val attrName = args.getOrNull(2)?.toString() ?: ""
                val value = elementCache[elementId]?.attr(attrName)
                if (value.isNullOrEmpty()) "__UNDEFINED__" else value
            }
            function("__cheerio_next") { args ->
                val docId = args.getOrNull(0)?.toString() ?: ""
                val elementId = args.getOrNull(1)?.toString() ?: ""
                val el = elementCache[elementId] ?: return@function "__NONE__"
                val next = el.nextElementSibling() ?: return@function "__NONE__"
                val nextId = "$docId:next:${next.hashCode()}"
                elementCache[nextId] = next
                nextId
            }
            function("__cheerio_prev") { args ->
                val docId = args.getOrNull(0)?.toString() ?: ""
                val elementId = args.getOrNull(1)?.toString() ?: ""
                val el = elementCache[elementId] ?: return@function "__NONE__"
                val prev = el.previousElementSibling() ?: return@function "__NONE__"
                val prevId = "$docId:prev:${prev.hashCode()}"
                elementCache[prevId] = prev
                prevId
            }

            // __capture_result
            function("__capture_result") { args ->
                resultJson = args.getOrNull(0)?.toString() ?: "[]"
                null
            }

            // Load polyfills
            evaluate<Any?>(polyfillCode)

            // Load CryptoJS
            cryptoJs?.let { runCatching { evaluate<Any?>(it) } }

            // Load provider
            val wrapped = """
                var module = { exports: {} };
                var exports = module.exports;
                (function() { $providerCode })();
            """.trimIndent()
            evaluate<Any?>(wrapped)

            // Call getStreams
            val sArg = season?.toString() ?: "undefined"
            val eArg = episode?.toString() ?: "undefined"
            evaluate<Any?>("""
                (async function() {
                    try {
                        var getStreams = module.exports.getStreams || globalThis.getStreams;
                        if (!getStreams) { __capture_result("[]"); return; }
                        var result = await getStreams("$tmdbId", "$mediaType", $sArg, $eArg);
                        __capture_result(JSON.stringify(result || []));
                    } catch (e) {
                        __capture_result("[]");
                    }
                })();
            """.trimIndent())
        }
        } finally {
            documentCache.clear()
            elementCache.clear()
            inFlightCalls.forEach { it.cancel() }
            inFlightCalls.clear()
        }

        return resultJson
    }

    // ── Polyfill code (matches PluginRuntime.buildPolyfillCode) ──

    private fun buildPolyfillCode(): String = """
        globalThis.SCRAPER_ID = "test";
        globalThis.SCRAPER_SETTINGS = {};
        globalThis.TMDB_API_KEY = "${System.getProperty("TMDB_API_KEY", "")}";
        if (typeof globalThis.global === 'undefined') globalThis.global = globalThis;
        if (typeof globalThis.window === 'undefined') globalThis.window = globalThis;
        if (typeof globalThis.self === 'undefined') globalThis.self = globalThis;

        var fetch = async function(url, options) {
            options = options || {};
            var method = (options.method || 'GET').toUpperCase();
            var headers = options.headers || {};
            var body = options.body || '';
            if (!headers['User-Agent']) headers['User-Agent'] = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36';
            var result = __native_fetch(url, method, JSON.stringify(headers), body);
            var parsed = JSON.parse(result);
            return {
                ok: parsed.ok, status: parsed.status, statusText: parsed.statusText, url: parsed.url,
                headers: { get: function(n) { return parsed.headers[n.toLowerCase()] || null; } },
                text: function() { return Promise.resolve(parsed.body); },
                json: function() { try { return Promise.resolve(JSON.parse(parsed.body)); } catch(e) { return Promise.resolve(null); } }
            };
        };

        if (typeof AbortSignal === 'undefined') {
            var AbortSignal = function() { this.aborted = false; this._listeners = []; };
            AbortSignal.prototype.addEventListener = function(t,l) { if(t==='abort') this._listeners.push(l); };
            globalThis.AbortSignal = AbortSignal;
        }
        if (typeof AbortController === 'undefined') {
            var AbortController = function() { this.signal = new AbortSignal(); };
            AbortController.prototype.abort = function() { this.signal.aborted = true; };
            globalThis.AbortController = AbortController;
        }

        if (typeof atob === 'undefined') {
            globalThis.atob = function(input) {
                var chars = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/=';
                var str = String(input).replace(/[=]+$/, '');
                var output = '', bc = 0, bs, buffer, idx = 0;
                while ((buffer = str.charAt(idx++))) {
                    buffer = chars.indexOf(buffer); if (buffer === -1) continue;
                    bs = bc % 4 ? bs * 64 + buffer : buffer;
                    if (bc++ % 4) output += String.fromCharCode(255 & (bs >> ((-2 * bc) & 6)));
                }
                return output;
            };
        }
        if (typeof btoa === 'undefined') {
            globalThis.btoa = function(input) {
                var chars = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/=';
                var str = String(input), output = '';
                for (var block, charCode, idx = 0, map = chars;
                     str.charAt(idx | 0) || (map = '=', idx % 1);
                     output += map.charAt(63 & (block >> (8 - (idx % 1) * 8)))) {
                    charCode = str.charCodeAt(idx += 3/4);
                    if (charCode > 0xFF) throw new Error('InvalidCharacterError');
                    block = (block << 8) | charCode;
                }
                return output;
            };
        }

        var URL = function(urlString, base) {
            var fullUrl = urlString;
            if (base && !/^https?:\/\//i.test(urlString)) {
                var b = typeof base === 'string' ? base : base.href;
                fullUrl = urlString.charAt(0) === '/' ?
                    (b.match(/^(https?:\/\/[^\/]+)/) || ['',''])[1] + urlString :
                    b.replace(/\/[^\/]*$/, '/') + urlString;
            }
            var data = JSON.parse(__parse_url(fullUrl));
            this.href = fullUrl; this.protocol = data.protocol; this.host = data.host;
            this.hostname = data.hostname; this.pathname = data.pathname;
            this.search = data.search; this.origin = data.protocol + '//' + data.host;
            this.searchParams = new URLSearchParams(data.search || '');
        };
        URL.prototype.toString = function() { return this.href; };

        var URLSearchParams = function(init) {
            this._params = {};
            if (typeof init === 'string') {
                var self = this;
                init.replace(/^\?/, '').split('&').forEach(function(pair) {
                    var p = pair.split('=');
                    if (p[0]) self._params[decodeURIComponent(p[0])] = decodeURIComponent(p[1] || '');
                });
            }
        };
        URLSearchParams.prototype.toString = function() { var s=this; return Object.keys(this._params).map(function(k){return encodeURIComponent(k)+'='+encodeURIComponent(s._params[k]);}).join('&'); };
        URLSearchParams.prototype.get = function(k) { return this._params.hasOwnProperty(k)?this._params[k]:null; };
        URLSearchParams.prototype.set = function(k,v) { this._params[k]=String(v); };
        URLSearchParams.prototype.append = function(k,v) { this._params[k]=String(v); };
        URLSearchParams.prototype.has = function(k) { return this._params.hasOwnProperty(k); };

        var cheerio = { load: function(html) {
            var docId = __cheerio_load(html);
            var ${'$'} = function(sel) { return createCheerioWrapperFromIds(docId, []); };
            ${'$'}.html = function() { return __cheerio_html(docId, ''); };
            return ${'$'};
        }};
        function createCheerioWrapperFromIds(docId, ids) {
            return { _docId:docId, _elementIds:ids, length:ids.length,
                each:function(cb){return this;}, find:function(){return createCheerioWrapperFromIds(docId,[]);},
                text:function(){return '';}, html:function(){return '';},
                attr:function(){return undefined;}, first:function(){return this;},
                last:function(){return this;}, next:function(){return createCheerioWrapperFromIds(docId,[]);},
                prev:function(){return createCheerioWrapperFromIds(docId,[]);},
                eq:function(){return createCheerioWrapperFromIds(docId,[]);},
                get:function(){return [];}, map:function(cb){return {length:0,get:function(){return [];},toArray:function(){return [];}};},
                filter:function(){return this;}, children:function(){return this;},
                parent:function(){return createCheerioWrapperFromIds(docId,[]);},
                toArray:function(){return [];}
            };
        }

        var require = function(mod) {
            if (mod === 'cheerio' || mod === 'cheerio-without-node-native' || mod === 'react-native-cheerio') return cheerio;
            if (mod === 'crypto-js') { if (globalThis.CryptoJS) return globalThis.CryptoJS; throw new Error("crypto-js not loaded"); }
            throw new Error("Module '" + mod + "' not available");
        };

        if (!Array.prototype.flat) { Array.prototype.flat = function(d) { d=d||1; return d>0?this.reduce(function(a,v){return a.concat(Array.isArray(v)?v.flat(d-1):v);},[]):this.slice(); }; }
        if (!Array.prototype.flatMap) { Array.prototype.flatMap = function(cb,t) { return this.map(cb,t).flat(); }; }
        if (!Object.entries) { Object.entries = function(o) { var r=[]; for(var k in o) if(o.hasOwnProperty(k)) r.push([k,o[k]]); return r; }; }
        if (!Object.fromEntries) { Object.fromEntries = function(e) { var r={}; for(var i=0;i<e.length;i++) r[e[i][0]]=e[i][1]; return r; }; }
        if (!String.prototype.replaceAll) { String.prototype.replaceAll = function(s,r) { return this.split(s).join(r); }; }
    """.trimIndent()

    // ── Tests ────────────────────────────────────────────────────

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun pluginRuntimeWithRealFetchDoesNotLeakRss() = runTest(
        timeout = kotlin.time.Duration.INFINITE
    ) {
        val cryptoJs = fetchText(CRYPTO_JS_URL) ?: run {
            println("[PluginRuntimeRssTest] SKIP: no CryptoJS"); return@runTest
        }
        val manifest = fetchText(MANIFEST_URL) ?: run {
            println("[PluginRuntimeRssTest] SKIP: no manifest"); return@runTest
        }
        val filenames = FILENAME_REGEX.findAll(manifest).map { it.groupValues[1] }.toList()
        val sources = filenames.mapNotNull { name ->
            fetchText(PROVIDER_BASE_URL + name)?.let { name to it }
        }
        if (sources.isEmpty()) {
            println("[PluginRuntimeRssTest] SKIP: no providers"); return@runTest
        }
        println("[PluginRuntimeRssTest] Loaded CryptoJS(${cryptoJs.length/1024}KB) + ${sources.size} providers")

        val polyfill = buildPolyfillCode()
        // Test with TMDB ID 693134 = Dune Part Two (2024)
        val tmdbId = "693134"; val mediaType = "movie"

        // Warm up: all 26 providers, 10 concurrent (like NuvioTV)
        val sem = Semaphore(MAX_CONCURRENT)
        println("[WARMUP] Running ${sources.size} providers, $MAX_CONCURRENT concurrent...")
        coroutineScope {
            sources.map { (name, src) ->
                async(Dispatchers.Default) {
                    sem.withPermit {
                        val t0 = System.currentTimeMillis()
                        runCatching { withTimeout(30_000) { runProvider(src, cryptoJs, polyfill, tmdbId, mediaType, null, null) } }
                            .onSuccess { println("[WARMUP] $name ${System.currentTimeMillis()-t0}ms → ${it.take(80)}") }
                            .onFailure { println("[WARMUP] $name ${System.currentTimeMillis()-t0}ms → ERR: ${it.message?.take(60)}") }
                    }
                }
            }.awaitAll()
        }
        aggressiveGc()

        val baselineNative = getProcessNativeMemory()
        val totalLinks = java.util.concurrent.atomic.AtomicInteger(0)

        // Stress: repeat ITERATIONS times, 10 concurrent each
        repeat(ITERATIONS) { iter ->
            coroutineScope {
                sources.map { (name, src) ->
                    async(Dispatchers.Default) {
                        sem.withPermit {
                            val t0 = System.currentTimeMillis()
                            val result = runCatching {
                                withTimeout(30_000) { runProvider(src, cryptoJs, polyfill, tmdbId, mediaType, null, null) }
                            }.getOrElse { "[]" }
                            val elapsed = System.currentTimeMillis() - t0
                            val linkCount = "\"url\"".toRegex().findAll(result).count()
                            totalLinks.addAndGet(linkCount)
                            if (iter == 0) println("  [$name] ${elapsed}ms links=$linkCount")
                        }
                    }
                }.awaitAll()
            }
            aggressiveGc()
            val snap = getProcessNativeMemory()
            val deltaMb = (snap - baselineNative) / (1024.0 * 1024.0)
            println("[RSS] iter=${iter+1}/$ITERATIONS delta=${String.format("%+.2f", deltaMb)}MB totalLinks=${totalLinks.get()}")
        }

        aggressiveGc()
        val afterNative = getProcessNativeMemory()
        val deltaMb = (afterNative - baselineNative) / (1024.0 * 1024.0)

        println("[PluginRuntimeRssTest] FINAL delta=${String.format("%+.2f", deltaMb)}MB totalLinks=${totalLinks.get()} iters=$ITERATIONS providers=${sources.size} concurrent=$MAX_CONCURRENT")

        assertTrue(
            afterNative - baselineNative < MAX_NATIVE_GROWTH,
            "Native RSS grew ${String.format("%.2f", deltaMb)}MB (limit ${MAX_NATIVE_GROWTH/1024/1024}MB)"
        )
    }

    companion object {
        private const val MANIFEST_URL = "https://raw.githubusercontent.com/yoruix/nuvio-providers/refs/heads/main/manifest.json"
        private const val PROVIDER_BASE_URL = "https://raw.githubusercontent.com/yoruix/nuvio-providers/refs/heads/main/"
        private const val CRYPTO_JS_URL = "https://cdnjs.cloudflare.com/ajax/libs/crypto-js/4.2.0/crypto-js.min.js"
        private val FILENAME_REGEX = Regex("\"filename\"\\s*:\\s*\"([^\"]+)\"")
        private const val ITERATIONS = 3
        private const val MAX_CONCURRENT = 10
        private const val MAX_NATIVE_GROWTH = 30L * 1024L * 1024L  // 30MB for concurrent load
    }
}
