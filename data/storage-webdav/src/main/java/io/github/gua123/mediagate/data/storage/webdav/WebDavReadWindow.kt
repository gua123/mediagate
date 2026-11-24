package io.github.gua123.mediagate.data.storage.webdav

import io.github.gua123.mediagate.data.storage.api.StorageException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.Call
import java.io.IOException
import java.util.TreeMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * WebDAV 的**流内并行读窗口**（2026-11-25 用户要求：WebDAV 连接通道与 SFTP 一致）。
 *
 * 背景：[WebDavRangeStream] 改造前是「一次只有一个 Range GET，读完 / seek 才换下一个」，
 * 于是播放吞吐 = 单条 TCP 流的速度。家用 NAS 与公网反代普遍按**单连接**限速，一条流再快
 * 也就那么快；而 HTTP 没有会话约束（不像 SFTP 受单通道窗口限制），完全可以对同一段区间
 * 并行开几条 GET 把吞吐按路数拉起来——这正是 SFTP 侧「多通道」在做的事。
 *
 * 做法：从 [startAbs] 到 [endAbs] 的区间按固定块（默认 1 MiB）推进；每块再按并行数切成
 * [parallel] 个**精确闭区间**（`Range: bytes=a-b`，不带开放区间），最多 [parallel] 个请求
 * 同时在路上。拿到的数据按起点偏移存进 [chunks]（TreeMap，天然按偏移有序），[read] 永远从
 * 最小偏移开始交付，所以字节顺序与单流读**完全一致**，上层无需感知。
 *
 * 内存上限（刻意写死、不开放配置）：待读数据最多 [maxBufferedBlocks] 块（默认 3 MiB），
 * 在飞请求最多 `max(parallel, boostParallel)` 块（起播 4 路 → 1.33 MiB），合计约
 * **4~4.4 MiB / 流**。播放器同时可能开 2~3 条流（播放 + 抽帧 + 读尾 moov），仍在 13 MiB
 * 量级，手机上可以接受；再往上加块数换不来多少吞吐（瓶颈在服务器单连接带宽，不在本地缓冲）。
 *
 * 取消：[close] 做三件事——① 取消所有在飞的 OkHttp [Call]；② 关掉已返回的响应体；
 * ③ 取消工作协程。只置标志位不够：阻塞在 socket 读上的线程会一直活到下次读超时（15 s），
 * 拖动时几十次 seek 就能把线程与连接堆满。
 *
 * **服务器不认 Range 时不能走这条路**：并行请求若被回 200（整份文件），每个请求都得本地
 * 跳过 `startAbs` 字节——拖到 2 GB 处就是 N 倍放大，比单窗口还慢。所以只要 [fetch] 回来的
 * 窗口起点与请求不符，立刻抛 [WebDavRangeIgnoredException]，由上层退回单窗口（那条路径
 * 只放大一次）。同理，429/503 抛 [WebDavRangeThrottledException]，让上层降级并把全局档位压低。
 *
 * 线程模型：[read] 在调用方线程（Dispatchers.IO 上的阻塞读）里跑；[parallel] 个工作协程
 * 各自做同步 OkHttp 调用。共享状态全部由 [lock] 保护，等待用 [changed] 条件变量。
 * 同一实例仍然只允许一个协程读（与 [WebDavRangeStream] 的约定一致），这里不额外做读互斥。
 *
 * @param fetch 取一段绝对区间：`(起点, 长度, 登记 Call 的回调) -> 响应窗口`；返回 null 表示 416。
 *   做成 lambda 是为了让窗口本身不依赖 OkHttp 具体实现，单测可以直接喂假数据。
 * @param startAbs 本窗口第一个字节的**文件绝对偏移**。
 * @param endAbs 本窗口终点（不含）；-1 = 读到文件末尾。
 * @param parallel 稳态在飞请求上限（由配置与全局档位取小值，至少 1）。
 * @param pathForLog 只用于日志/异常文案的树内路径。
 * @param boostBytes 起播加速段：窗口开头的这么多字节内允许 [boostParallel] 路在飞（0 = 不加速）。
 * @param boostParallel 加速段的路数；与 [parallel] 取大值，所以配小了也不会反而变慢。
 */
internal class WebDavReadWindow(
    private val fetch: (startAbs: Long, length: Long, onCall: (Call) -> Unit) -> WebDavWindow?,
    private val startAbs: Long,
    endAbs: Long,
    private val parallel: Int,
    private val pathForLog: String,
    blockBytes: Int = DEFAULT_BLOCK_BYTES,
    maxBufferedBlocks: Int = DEFAULT_MAX_BUFFERED_BLOCKS,
    private val boostBytes: Long = 0L,
    private val boostParallel: Int = parallel,
) {

    init {
        require(parallel >= 1) { "并行数至少为 1：$parallel" }
        require(blockBytes >= MIN_CHUNK_BYTES) { "块大小不能小于 $MIN_CHUNK_BYTES：$blockBytes" }
        require(maxBufferedBlocks >= 1) { "缓冲块数至少为 1：$maxBufferedBlocks" }
    }

    /**
     * 单个请求的字节数：一块按并行数切开，[parallel] 个在飞请求正好覆盖一块。
     *
     * 为什么按块切而不是「一个请求就是一块」：块是**预读粒度**（决定内存），请求是**并发粒度**
     * （决定吞吐）。两者绑在一起就没法既开 3 路又只缓冲 1 MiB。下限 [MIN_CHUNK_BYTES] 是防止
     * 配置成 8 路时切出几十 KB 的碎请求——那样光是请求开销就吃掉并行收益。
     */
    private val chunkBytes: Int = (blockBytes / parallel).coerceAtLeast(MIN_CHUNK_BYTES)

    /** 预读上限：待读（已下载未交付）最多 [maxBufferedBlocks] 块。 */
    private val lookaheadBytes: Long = blockBytes.toLong() * maxBufferedBlocks

    private val lock = ReentrantLock()

    /** 「有新进展」条件变量：worker 等活干、reader 等数据，都挂在这上面。 */
    private val changed = lock.newCondition()

    /** 已下载未交付的块：块起点（绝对偏移）→ 字节。交付后立即移除，内存随之释放。 */
    private val chunks = TreeMap<Long, ByteArray>()

    /** 在飞的 OkHttp Call（close 时逐个 cancel）。 */
    private val calls = HashSet<Call>()

    /** 已返回但还在读的响应窗口（close 时逐个关掉，否则连接会挂到读超时）。 */
    private val openResponses = HashSet<WebDavWindow>()

    /** 窗口终点（不含）；-1 = 未知（读到 EOF 为止）。416 时会被夹短。 */
    private var endAbs: Long = endAbs

    /** 下一个要交付给 [read] 的绝对偏移。 */
    private var readAbs: Long = startAbs

    /** 下一个要发起请求的绝对偏移（永远 >= [readAbs]）。 */
    private var fetchAbs: Long = startAbs

    private var inFlight = 0
    private var closed = false
    private var started = false

    /** 后台请求的失败：reader 一看到就原样抛出（与单窗口路径的语义一致，上层据此重试）。 */
    private var failure: Throwable? = null

    /** 工作协程作用域；[close] 时整体取消。SupervisorJob：一个 worker 失败不连坐其余的。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 读一段。语义与 [WebDavRangeStream.read] 一致：返回字节数，窗口读完了返回 -1。
     *
     * 只会交付**从 [readAbs] 起连续**的字节；缺的那块还在路上就阻塞等待（阻塞的是
     * Dispatchers.IO 的线程，与单窗口路径一致，接口本来就不保证不阻塞）。
     */
    fun read(buf: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        startWorkers()
        lock.withLock {
            while (true) {
                failure?.let { throw it }
                if (closed) throw IOException("读窗口已关闭：$pathForLog")
                if (endAbs >= 0L && readAbs >= endAbs) return -1
                val key = chunkStartOf(readAbs)
                val data = chunks[key]
                if (data != null) {
                    val from = (readAbs - key).toInt()
                    val n = minOf(len, data.size - from)
                    if (n <= 0) {
                        // 防御：空块（正常不会出现，块读满才入表）
                        chunks.remove(key)
                        continue
                    }
                    System.arraycopy(data, from, buf, off, n)
                    readAbs += n
                    if (from + n == data.size) chunks.remove(key)
                    // 交付了字节 => 预读窗口可以往前推，唤醒等活的 worker
                    changed.signalAll()
                    return n
                }
                // 还没就绪：如果连请求都还没发出去（readAbs == fetchAbs），先叫醒 worker
                if (readAbs >= fetchAbs) changed.signalAll()
                awaitLocked()
            }
        }
    }

    /** 当前允许的在飞路数（诊断 / 单测断言"加速段到点回落没有"）。 */
    internal fun parallelNow(): Int = lock.withLock { parallelNowLocked() }

    /** 关闭窗口：取消在飞请求、关响应体、取消 worker、释放已缓冲的数据。可重复调用。 */
    fun close() {
        val cancelThese: List<Call>
        val closeThese: List<WebDavWindow>
        lock.withLock {
            if (closed) return
            closed = true
            cancelThese = calls.toList()
            closeThese = openResponses.toList()
            calls.clear()
            openResponses.clear()
            chunks.clear()
            changed.signalAll()
        }
        // 先 cancel Call（能打断还在等响应头的请求），再关已拿到的响应体（打断正在读 body 的）
        cancelThese.forEach { runCatching { it.cancel() } }
        closeThese.forEach { runCatching { it.close() } }
        scope.cancel()
    }

    // ---------------------------------------------------------------- 内部实现

    /** 首次读取时才起 worker：只 open 不读的流（探测 / 只取长度）不该占线程。 */
    private fun startWorkers() {
        lock.withLock {
            if (started || closed) return
            started = true
            // 起播段允许的路数可能比稳态多，worker 数量得按两者的大值起——只按稳态起 worker
            // 的话，加速策略等于只有"上限"没有"人"，实测并发永远停在稳态路数（踩过）。
            repeat(maxOf(parallel, boostParallel)) { scope.launch { work() } }
        }
    }

    /**
     * 当前允许的在飞路数：窗口开头的起播段用 [boostParallel]，之后回落到 [parallel]。
     *
     * 判据用 [readAbs]（已交付到哪）而不是抓取前沿：抓取前沿永远比 reader 领先一个预读窗口，
     * 用它判断会让「加速段」提前结束——而我们要的恰恰是**读者感受到的**那一段更快。
     * 只在段内取大值：配置 8 路时 boost=4 不该把并发压下来。
     */
    private fun parallelNowLocked(): Int =
        if (boostBytes > 0L && readAbs - startAbs < boostBytes) {
            maxOf(parallel, boostParallel)
        } else {
            parallel
        }

    /** 块对齐：所有块都从 [startAbs] 起按 [chunkBytes] 切，跟 seek 后的新窗口各自对齐。 */
    private fun chunkStartOf(abs: Long): Long {
        val index = (abs - startAbs) / chunkBytes
        return startAbs + index * chunkBytes
    }

    private fun work() {
        while (true) {
            val task = nextTask() ?: return
            runTask(task.start, task.length)
        }
    }

    /**
     * 领一个请求任务：返回 null 表示「这一段已经全部排完，worker 可以退出」。
     *
     * 约束：① 在飞不超过 [parallel]；② 抓取前沿不超过 readAbs + 预读上限（内存上限的一半）。
     */
    private fun nextTask(): Task? {
        lock.withLock {
            while (true) {
                if (closed || failure != null) return null
                val end = if (endAbs >= 0L) endAbs else Long.MAX_VALUE
                val fetchableUntil = minOf(end, readAbs + lookaheadBytes)
                if (inFlight >= parallelNowLocked() || fetchAbs >= fetchableUntil) {
                    // 全部排完（含文件末尾）就收工；否则是「缓冲已满」，等 reader 消费
                    if (fetchAbs >= end) return null
                    awaitLocked()
                    continue
                }
                val length = minOf(chunkBytes.toLong(), fetchableUntil - fetchAbs)
                val task = Task(fetchAbs, length)
                fetchAbs += length
                inFlight += 1
                return task
            }
        }
    }

    /** 真正发请求 + 读满一块。任何失败都记进 [failure]，由 reader 统一抛出。 */
    private fun runTask(start: Long, length: Long) {
        var window: WebDavWindow? = null
        // 本次请求登记过的 Call：请求完成后要从 [calls] 里摘掉。长片一条流要发上万次请求，
        // 只加不减等于把 Call 一路攒在内存里（每只几百字节，累积到几 MB）。
        val registeredCalls = ArrayList<Call>(2)
        try {
            window = fetch(start, length) { call ->
                registerCall(call)
                registeredCalls += call
            }
            val opened = window
            // 拿到响应 = 这段请求的 Call 已经结束（后续可 cancel 的是响应体，见 openResponses）
            lock.withLock { calls.removeAll(registeredCalls) }
            registeredCalls.clear()
            if (opened == null) {
                // 416：偏移已在文件末尾之后——服务器实际长度比 Content-Range 报的短，就地收尾
                lock.withLock {
                    if (endAbs < 0L || start < endAbs) endAbs = start
                    changed.signalAll()
                }
                return
            }
            lock.withLock { openResponses += opened }
            if (opened.startAbs != start) {
                // 服务器忽略 Range 回了 200：起点是 0，绝不能在这里 skip（并行 N 倍放大）
                throw WebDavRangeIgnoredException(
                    "并行窗口请求 bytes=$start，响应却从 ${opened.startAbs} 开始（服务器忽略 Range）：$pathForLog",
                )
            }
            val expected = lock.withLock { if (endAbs >= 0L) minOf(length, endAbs - start) else length }
            if (expected <= 0L) return
            // 闭区间请求 = 服务器应该回正好 expected 字节；一次性读满再入表，
            // 这样 reader 侧永远是「要么没有、要么整块」，不需要处理半块状态
            val data = ByteArray(expected.toInt())
            var done = 0
            while (done < data.size) {
                val n = opened.input.read(data, done, data.size - done)
                if (n < 0) break
                done += n
            }
            if (done < data.size) {
                // 与单窗口路径同一口径：容量没读完就断 = 被截断，抛网络类异常让上层重试
                throw StorageException.Network(
                    "GET 响应提前结束（还差 ${data.size - done} 字节）：$pathForLog",
                )
            }
            lock.withLock {
                if (!closed && failure == null) {
                    chunks[start] = data
                    changed.signalAll()
                }
            }
        } catch (t: Throwable) {
            lock.withLock {
                if (!closed && failure == null) {
                    failure = t
                    changed.signalAll()
                }
            }
        } finally {
            val w = window
            lock.withLock {
                inFlight -= 1
                // 失败路径上 Call 可能已经不在表里（成功时上面清过），removeAll 是幂等的
                calls.removeAll(registeredCalls)
                if (w != null) openResponses.remove(w)
                changed.signalAll()
            }
            runCatching { w?.close() }
        }
    }

    /** 登记在飞 Call；如果窗口已经关了，立刻取消（避免 close 之后又冒出一条新请求）。 */
    private fun registerCall(call: Call) {
        val cancelNow = lock.withLock {
            if (closed) {
                true
            } else {
                calls += call
                false
            }
        }
        if (cancelNow) call.cancel()
    }

    private fun awaitLocked() {
        try {
            changed.await()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("读窗口等待被中断：$pathForLog", e)
        }
    }

    private class Task(val start: Long, val length: Long)

    companion object {
        /** 预读块大小：1 MiB 与上层分段缓存 / 代理的块大小同量级，seek 粒度不至于太粗。 */
        const val DEFAULT_BLOCK_BYTES: Int = 1024 * 1024

        /** 待读缓冲块数上限（3 块 = 3 MiB）。 */
        const val DEFAULT_MAX_BUFFERED_BLOCKS: Int = 3

        /** 单请求下限：再小就只剩请求开销了。 */
        const val MIN_CHUNK_BYTES: Int = 16 * 1024

        /**
         * 低于这个文件长度不开并行窗口：小文件本来一个请求就回来了，
         * 多开连接只会多花 TCP/TLS 握手，还更容易碰到服务器并发限制。
         */
        const val MIN_PARALLEL_BYTES: Long = 4L * 1024 * 1024
    }
}

/**
 * 「服务器没按 Range 回」的信号：并行窗口收到 200（整份文件）时抛它，
 * 由 [WebDavRangeStream] 退回单窗口（单窗口本地 skip 只放大一次）。
 *
 * 为什么不用 [StorageException]：那是给上层的语义异常（sealed），这里是**内部降级信号**，
 * 必须在流内部被吃掉，绝不能漏给调用方。
 */
internal class WebDavRangeIgnoredException(message: String) : IOException(message)

/**
 * 「服务器限流」的信号：并行窗口的某个 Range 请求收到 429 / 503 时抛它。
 *
 * @param code 原始状态码（429 / 503）。
 * @param retryAfterMs 解析出来的 Retry-After（毫秒）；没给就是 null。
 */
internal class WebDavRangeThrottledException(
    val code: Int,
    val retryAfterMs: Long?,
) : IOException("HTTP $code 服务器限流")
