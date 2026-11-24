package io.github.gua123.mediagate.data.storage.webdav

import io.github.gua123.mediagate.data.storage.api.RangeStream
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * 流内并行读窗口的单测（2026-11-25：WebDAV 连接通道对齐 SFTP）。
 *
 * 覆盖：并行窗口的顺序与闭区间 Range、起播加速段的阈值切换、seek 后重建（且只加速一块、
 * 200 ms 内只发单窗口请求）、429 限流降级、服务器忽略 Range 走单窗口、配置开关 0 走旧路径、
 * 全局档位的减半与回抬。
 */
class WebDavParallelReadTest {

    private lateinit var server: FakeWebDavServer
    private lateinit var backend: WebDavStorageBackend

    /** 12 MiB 的确定性内容：够跨过 4 MiB 门槛 + 8 MiB 起播加速段，还能分段观察回落。 */
    private val payload = ByteArray(FILE_BYTES) { (it % 251).toByte() }

    @Before
    fun setUp() {
        // 档位是进程级全局状态：不清会把上一个用例的"减半"带进来
        WebDavParallelBudget.reset()
        server = FakeWebDavServer()
        server.addDir("dav")
        server.addBinaryFile("dav/big.bin", payload)
        server.start()
        backend = WebDavStorageBackend(WebDavConfig(baseUrl = server.baseUrl + "/dav"))
    }

    @After
    fun tearDown() {
        backend.close()
        server.stop()
        WebDavParallelBudget.reset()
    }

    // ------------------------------------------------------------ 并行窗口本体

    @Test
    fun `并行窗口按精确闭区间抓取且内容顺序正确`() = runTest {
        server.responseDelayMs = 20
        backend.openRead("big.bin").use { stream ->
            assertArrayEquals(payload, readAll(stream, BUFFER))
        }
        val gets = server.requestsFor("GET", "/dav/big.bin")
        // 第一发是开流探长度（开放区间），之后都必须是精确闭区间 bytes=a-b
        assertEquals("bytes=0-", gets.first().range)
        val chunks = gets.drop(1)
        assertTrue("并行没发起来？总共 ${gets.size} 发", chunks.size >= 20)
        assertTrue(chunks.all { it.range != null && it.range!!.matches(CLOSED_RANGE) })

        // 闭区间必须首尾相接、不重不漏地覆盖整个文件（"按序排好"的硬证据）
        val spans = chunks
            .map { it.range!!.removePrefix("bytes=").split("-").let { p -> p[0].toLong() to p[1].toLong() } }
            .sortedBy { it.first }
        assertEquals(0L, spans.first().first)
        for (i in 1 until spans.size) {
            assertEquals("第 $i 段与上一段不相接", spans[i - 1].second + 1, spans[i].first)
        }
        assertEquals(FILE_BYTES.toLong() - 1, spans.last().second)
        // 稳态 3 路（起播段允许 4 路，所以只断言"真的并行起来了"）
        assertTrue("实测并发 ${server.maxConcurrentGets}", server.maxConcurrentGets in 2..4)
    }

    // ------------------------------------------------------------ 起播加速

    @Test
    fun `起播 8 MiB 内 4 路、之后回落到 3 路`() = runTest {
        server.responseDelayMs = 60
        backend.openRead("big.bin").use { stream ->
            consume(stream, BOOST_BYTES)
            assertEquals("起播段应当 4 路", 4, server.maxConcurrentGets)
            // 再读两块，把加速段那几发在飞请求全部消化掉
            consume(stream, 2L * BLOCK)
            server.resetConcurrencyPeak()
            consume(stream, 2L * BLOCK)
            assertTrue("回落段应当 <= 3 路，实测 ${server.maxConcurrentGets}", server.maxConcurrentGets <= 3)
        }
    }

    @Test
    fun `seek 之后重建窗口且只加速一个块`() = runTest {
        server.responseDelayMs = 60
        backend.openRead("big.bin").use { stream ->
            // seek 后 200 ms 内只许单窗口：等过这段保护期再观察并行度
            stream.seek(0)
            Thread.sleep(SEEK_GUARD_MS + 60)
            consume(stream, BLOCK)
            assertEquals("seek 后第一块应当加速到 4 路", 4, server.maxConcurrentGets)
            // 越过 1 块加速段，再多读一块把旧请求消化掉
            consume(stream, 2L * BLOCK)
            server.resetConcurrencyPeak()
            consume(stream, 2L * BLOCK)
            assertTrue("seek 后只该加速 1 块，实测 ${server.maxConcurrentGets}", server.maxConcurrentGets <= 3)
        }
    }

    @Test
    fun `seek 后 200 ms 内只发开放区间请求`() = runTest {
        backend.openRead("big.bin").use { stream ->
            consume(stream, BLOCK)
            stream.seek(6L * BLOCK)
            consume(stream, 4096)
            val afterSeek = server.requestsFor("GET", "/dav/big.bin")
            // 保护期内走单窗口：从新偏移起的开放区间 bytes=N-
            assertTrue(
                "没看到 seek 偏移的开放区间请求",
                afterSeek.any { it.range == "bytes=${6L * BLOCK}-" },
            )
            // 且新偏移之后不该出现并行闭区间（旧的在飞请求都落在 6 MiB 之前）
            val closedBeyondSeek = afterSeek
                .mapNotNull { it.range }
                .filter { it.matches(CLOSED_RANGE) }
                .count { it.removePrefix("bytes=").substringBefore("-").toLong() >= 6L * BLOCK }
            assertEquals("seek 保护期内出现了并行闭区间请求", 0, closedBeyondSeek)
        }
    }

    // ------------------------------------------------------------ 降级路径

    @Test
    fun `429 限流后本流退回单窗口且全局档位减半`() = runTest {
        val stream = backend.openRead("big.bin")
        // 开流那一发（探长度）留在限流预算之外，只掐接下来的并行请求
        server.throttleNextGets = 2
        server.throttleStatus = 429
        server.throttleRetryAfterSeconds = 30
        val data = readAll(stream, BUFFER)
        stream.close()
        assertArrayEquals(payload, data)

        // 降级：整份文件只用一条开放区间请求收尾，而不是几十发闭区间
        val gets = server.requestsFor("GET", "/dav/big.bin")
        assertTrue("没有退回单窗口？GET 次数 ${gets.size}", gets.size <= 8)
        assertTrue(
            "缺少单窗口的开放区间收尾请求",
            gets.drop(1).any { it.range != null && it.range!!.matches(OPEN_RANGE) },
        )
        // 全局档位 3 → 1，且 Retry-After 压住了回抬
        assertEquals(1, WebDavParallelBudget.current())
        assertTrue(WebDavParallelBudget.holdRemainingMs() > 0L)
    }

    @Test
    fun `503 同样触发降级`() = runTest {
        val stream = backend.openRead("big.bin")
        server.throttleNextGets = 1
        server.throttleStatus = 503
        val data = readAll(stream, BUFFER)
        stream.close()
        assertArrayEquals(payload, data)
        assertEquals(1, WebDavParallelBudget.current())
    }

    @Test
    fun `服务器忽略 Range 时只走单窗口`() = runTest {
        server.ignoresRange = true
        server.rangeSupport = false
        backend.openRead("big.bin").use { stream ->
            assertArrayEquals(payload, readAll(stream, BUFFER))
        }
        val gets = server.requestsFor("GET", "/dav/big.bin")
        assertEquals("忽略 Range 的服务器上不该并行发请求", 1, gets.size)
        assertEquals("bytes=0-", gets.single().range)
        assertFalse(backend.caps.rangeHeader)
    }

    @Test
    fun `开关为 0 时完全走旧路径`() = runTest {
        val old = WebDavStorageBackend(
            WebDavConfig(baseUrl = server.baseUrl + "/dav", parallelReadWindows = 0),
        )
        try {
            old.openRead("big.bin").use { stream ->
                assertArrayEquals(payload, readAll(stream, BUFFER))
            }
        } finally {
            old.close()
        }
        val gets = server.requestsFor("GET", "/dav/big.bin")
        assertEquals(1, gets.size)
        assertEquals("bytes=0-", gets.single().range)
    }

    @Test
    fun `小文件不走并行窗口`() = runTest {
        val small = ByteArray(1024) { it.toByte() }
        server.addBinaryFile("dav/small.bin", small)
        backend.openRead("small.bin").use { stream ->
            assertArrayEquals(small, readAll(stream, BUFFER))
        }
        assertEquals(1, server.requestsFor("GET", "/dav/small.bin").size)
    }

    // ------------------------------------------------------------ 窗口层的策略判据（不起服务器）

    @Test
    fun `窗口在加速段内取 4 路、越过阈值后回落 3 路`() {
        var peak = 0
        val inFlight = AtomicInteger()
        val window = WebDavReadWindow(
            fetch = { start, length, _ ->
                peak = maxOf(peak, inFlight.incrementAndGet())
                // 20 ms 的"网络时间"：让 4 个 worker 真的重叠在一起，峰值才有意义
                Thread.sleep(20)
                inFlight.decrementAndGet()
                windowOf(payload, start, length)
            },
            startAbs = 0L,
            endAbs = FILE_BYTES.toLong(),
            parallel = 3,
            pathForLog = "big.bin",
            boostBytes = BOOST_BYTES,
            boostParallel = 4,
        )
        try {
            assertEquals(4, window.parallelNow())
            val buf = ByteArray(BUFFER)
            var readBytes = 0L
            while (readBytes < BOOST_BYTES) {
                readBytes += window.read(buf, 0, buf.size)
            }
            // 正好跨过阈值：窗口应当已经回落到 3 路
            assertEquals(3, window.parallelNow())
            assertEquals("起播段实测并发峰值为 $peak", 4, peak)
        } finally {
            window.close()
        }
    }

    // ------------------------------------------------------------ 全局档位

    @Test
    fun `限流后档位减半并每 60 s 回抬一档`() {
        var now = 1_000_000L
        WebDavParallelBudget.clock = { now }
        WebDavParallelBudget.noteDesired(3)
        assertEquals(3, WebDavParallelBudget.current())

        WebDavParallelBudget.onThrottled(429, null)
        assertEquals(1, WebDavParallelBudget.current())

        now += 61_000L
        assertEquals(2, WebDavParallelBudget.current())

        now += 61_000L
        assertEquals(3, WebDavParallelBudget.current())
    }

    @Test
    fun `Retry-After 压住回抬`() {
        var now = 1_000_000L
        WebDavParallelBudget.clock = { now }
        WebDavParallelBudget.noteDesired(3)
        WebDavParallelBudget.onThrottled(503, 120_000L)
        assertEquals(1, WebDavParallelBudget.current())
        // 过了 60 s 但没到 Retry-After：仍压着
        now += 61_000L
        assertEquals(1, WebDavParallelBudget.current())
        // 过了 Retry-After：可以回抬一档
        now += 60_000L
        assertEquals(2, WebDavParallelBudget.current())
    }

    // ------------------------------------------------------------ 工具

    /** 读掉 [count] 字节（确认读满，避免把 EOF 当成"读到"）。 */
    private suspend fun consume(stream: RangeStream, count: Long) {
        val buf = ByteArray(BUFFER)
        var left = count
        while (left > 0L) {
            val n = stream.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            check(n > 0) { "流提前结束，还差 $left 字节" }
            left -= n
        }
    }

    /** 用一段字节造一个 206 响应窗口（绕开真服务器，专测窗口自身的调度策略）。 */
    private fun windowOf(all: ByteArray, start: Long, length: Long): WebDavWindow {
        val bytes = all.copyOfRange(start.toInt(), (start + length).toInt())
        val body = bytes.toResponseBody("application/octet-stream".toMediaType())
        val response = Response.Builder()
            .request(Request.Builder().url("http://127.0.0.1/range").build())
            .protocol(Protocol.HTTP_1_1)
            .code(206)
            .message("Partial Content")
            .body(body)
            .build()
        return WebDavWindow(response, body.byteStream(), start, all.size.toLong(), bytes.size.toLong())
    }

    private companion object {
        /** 测试文件大小（见 [payload] 的说明）。 */
        const val FILE_BYTES: Int = 12 * 1024 * 1024

        /** 窗口的块大小（与生产默认一致，断言里的偏移都按它算）。 */
        const val BLOCK: Long = 1024L * 1024L

        /** 起播加速段 8 块（每块 1 MiB）。 */
        const val BOOST_BYTES: Long = 8L * BLOCK

        /** seek 后 200 ms 单窗口保护期。 */
        const val SEEK_GUARD_MS: Long = 200L

        const val BUFFER: Int = 64 * 1024

        val CLOSED_RANGE = Regex("^bytes=\\d+-\\d+$")

        val OPEN_RANGE = Regex("^bytes=\\d+-$")
    }
}
