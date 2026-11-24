package io.github.gua123.mediagate.data.storage.webdav

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Response
import io.github.gua123.mediagate.core.common.AppLog
import io.github.gua123.mediagate.data.storage.api.RangeStream
import io.github.gua123.mediagate.data.storage.api.StorageException
import java.io.InputStream

/**
 * 一次 Range GET 的响应体（[WebDavRangeStream] 内部的可丢弃窗口）。
 *
 * @param startAbs 该响应体第一个字节对应的**文件绝对偏移**：206 时来自 Content-Range，
 *   服务器忽略 Range 回 200 时是 0（整份文件），这时要靠 [skip] 本地跳过去。
 * @param totalSize 文件总大小；未知 -1。
 * @param capacity 该响应体的总字节数；未知 -1（没有 Content-Length 的分块响应）。
 */
internal class WebDavWindow(
    private val response: Response,
    val input: InputStream,
    val startAbs: Long,
    val totalSize: Long,
    private val capacity: Long,
) {

    private var consumed = 0L

    /** 该窗口还剩多少字节可读；-1 表示未知（读到 EOF 为止）。 */
    val remaining: Long
        get() = if (capacity < 0L) -1L else (capacity - consumed).coerceAtLeast(0L)

    fun consume(count: Long) {
        consumed += count
    }

    /** 丢掉 [count] 字节（服务器多回了一段时的对齐操作）；提前 EOF 返回 false。 */
    fun skip(count: Long): Boolean {
        var left = count
        val scratch = ByteArray(SKIP_BUFFER_BYTES)
        while (left > 0L) {
            val step = input.read(scratch, 0, minOf(left, scratch.size.toLong()).toInt())
            if (step < 0) return false
            left -= step
            consumed += step
        }
        return true
    }

    /** 关闭底层响应（同时关掉 [input]）。 */
    fun close() {
        response.close()
    }

    private companion object {
        const val SKIP_BUFFER_BYTES = 8 * 1024
    }
}

/**
 * WebDAV 的随机读流（R4 视频拖拽 / R11 抽帧取音）。
 *
 * 语义遵循 [StorageBackend.openRead]：流的 0 点就是 openRead 的 `offset`，[position] / [seek]
 * 都在这个相对坐标里；对外完全不暴露文件绝对偏移。
 *
 * 关键设计（plan 4.1 表格里 WebDAV 那一行）：
 * - **每次 seek 都打一个新的 Range 请求**：当前响应体直接丢掉，下一次 [read] 重新发
 *   `Range: bytes=<绝对偏移>-`（或到本流末尾的闭区间）。这样拖拽的粒度就是一次 HTTP 往返，
 *   不用维护长连接；
 * - **服务器忽略 Range（回 200）也能读对**：响应体从文件 0 开始，本地 skip 掉 [startOffset]，
 *   同时后端会把 `caps.randomAccess` 降级为 false（plan 4.1 的降级链由上层决定怎么用）；
 * - [length] 在第一次请求拿到 Content-Range / Content-Length 之后才是准确值，之前可能是 -1（未知）。
 *
 * **流内并行读（2026-11-25）**：满足三个前提（文件长度已知且 >= 4 MiB / 服务器认 Range /
 * [WebDavConfig.parallelReadWindows] > 0）时，改由 [WebDavReadWindow] 把区间切成闭区间并行抓，
 * 吞吐不再被单条 TCP 流卡住（服务器按连接限速时尤其明显）。任何时候退回上面那套单窗口逻辑都
 * 是安全的——它就是 fallback，代码一行没动，只是被 [read] 的分支绕开了。
 *
 * 起播加速：窗口开头的一段（起播 8 块 = 8 MiB，seek 后只 1 块）允许比稳态多开一路（最多 4 路）。
 * VLC 起播前要先填满网络缓存（LAN 1500 ms / 公网 4000 ms，见 VlcCachePolicy），这段的并行度
 * 直接决定首帧时间；填满之后瓶颈回到服务器持续带宽，多开只会更容易被限流，所以到点就回落。
 *
 * 线程安全：接口约定「同一实例同一时刻只应有一个协程在用」，本实现不额外加锁。
 */
internal class WebDavRangeStream private constructor(
    private val backend: WebDavStorageBackend,
    private val path: String,
    private val startOffset: Long,
    private val requestedLength: Long,
) : RangeStream {

    private var window: WebDavWindow? = null
    private var pos = 0L
    private var closed = false

    @Volatile
    private var totalSize = -1L

    /** 并行开关（来自配置）：0 = 完全旧行为（kill switch），1..8 = 稳态路数。 */
    private val parallelSwitch: Int = backend.config.parallelReadWindows

    /** 本流是否已经退回单窗口（服务器不认 Range，或被 429/503 限流过）。 */
    private var parallelDisabled = false

    /** 流内并行读窗口；null = 当前走单窗口路径。 */
    private var parallelWindow: WebDavReadWindow? = null

    /** seek 之后「只许单窗口」的截止时间点（nanoTime）。 */
    private var serialOnlyUntilNanos = 0L

    /**
     * 下一个并行窗口的加速段有多长（块数）。
     *
     * 一条流**没被拖过**就是起播（8 块 = 8 MiB，够填满 VLC 的 LAN 网络缓存）；
     * 一旦 seek 过就缩到 1 块——拖动后首帧别等，但也不该在连续拖动时按 8 MiB 的量级开 4 路。
     * 注意这个状态由 [seek] 改写、而不是"窗口建完就改"：先拖再读（VLC 记着上次的播放位置）
     * 同样算拖动，别让这条路径又退回 8 块。
     */
    private var nextWindowBoostBlocks: Int = BOOST_BLOCKS_ON_START

    override val length: Long
        get() {
            val remaining = if (totalSize >= 0L) (totalSize - startOffset).coerceAtLeast(0L) else -1L
            return when {
                requestedLength < 0L -> remaining
                remaining < 0L -> requestedLength
                else -> minOf(requestedLength, remaining)
            }
        }

    override suspend fun read(buf: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (len < 0) throw StorageException.Unknown("len 不能为负：$len")
        checkOpen()
        return withContext(Dispatchers.IO) {
            // 三个前提都满足才走并行窗口；任何一条不满足就原样落回 readInternal 的单窗口路径
            if (parallelEligible()) {
                readParallel(buf, off, len)
            } else {
                // 状态刚翻（例如并行窗口里发现服务器不认 Range）：先把窗口收掉再走老路径
                closeParallelWindowIfAny()
                readInternal(buf, off, len)
            }
        }
    }

    /** [read] 的本体：跑在 Dispatchers.IO 上；窗口用完就按新偏移再开一个 Range 请求。 */
    private fun readInternal(buf: ByteArray, off: Int, len: Int): Int {
        var emptyWindows = 0
        while (true) {
            val streamLength = length
            if (streamLength >= 0L && pos >= streamLength) return -1
            val current = window
            if (current == null || current.remaining == 0L) {
                if (!openWindow(startOffset + pos)) return -1
                continue
            }
            val available = if (current.remaining < 0L) len.toLong() else minOf(len.toLong(), current.remaining)
            val cap = (if (streamLength < 0L) available else minOf(available, streamLength - pos)).toInt()
            if (cap <= 0) return -1
            val n = current.input.read(buf, off, cap)
            if (n > 0) {
                pos += n
                current.consume(n.toLong())
                return n
            }
            // 响应体提前结束：容量还没读完就是被截断了（上层据此走 R7 重试），否则按读完处理
            val capacityLeft = current.remaining
            closeWindow()
            if (capacityLeft > 0L) throw StorageException.Network("GET 响应提前结束（还差 $capacityLeft 字节）：$path")
            if (streamLength >= 0L && pos < streamLength && ++emptyWindows < MAX_EMPTY_WINDOWS) continue
            return -1
        }
    }

    override suspend fun seek(position: Long) = withContext(Dispatchers.IO) {
        checkOpen()
        val streamLength = length
        val target = if (streamLength >= 0L) position.coerceIn(0L, streamLength) else position.coerceAtLeast(0L)
        // plan 4.1：每次 seek 都丢掉当前响应体，下一次 read 重新发一个 Range 请求
        closeWindow()
        // 并行窗口同理：按新偏移整个重建（窗口内部状态是「从某偏移起的一段」，改不了方向）
        closeParallelWindowIfAny()
        // 拖动时 VLC 会连续 seek：重建一次并行窗口要开 N 个请求，200 ms 内先用单窗口顶着，
        // 免得「拖一下 → N 个请求 → 全被丢掉」把服务器打成限流；停手 200 ms 后自动回到并行
        if (parallelSwitch > 0) serialOnlyUntilNanos = System.nanoTime() + SEEK_SERIAL_MS * 1_000_000L
        // seek 之后的窗口只加速 1 块（见 nextWindowBoostBlocks 的注释）
        nextWindowBoostBlocks = BOOST_BLOCKS_AFTER_SEEK
        pos = target
    }

    override fun position(): Long = pos

    override fun close() {
        closed = true
        closeWindow()
        closeParallelWindowIfAny()
    }

    /** 打开一个覆盖 [abs] 起到本流末尾的窗口；返回 false 表示已经是文件末尾（不做任何请求）。 */
    private fun openWindow(abs: Long): Boolean {
        closeWindow()
        val span = if (requestedLength < 0L) -1L else startOffset + requestedLength - abs
        if (span == 0L) return false
        val opened = backend.getRange(path, abs, span) ?: return false // 416：偏移已在文件末尾之后
        if (opened.startAbs > abs) {
            opened.close()
            throw StorageException.Unknown("Range 响应起点异常：期望 $abs，实际 ${opened.startAbs}（$path）")
        }
        if (opened.startAbs < abs && !opened.skip(abs - opened.startAbs)) {
            opened.close()
            return false
        }
        if (opened.totalSize >= 0L) totalSize = opened.totalSize
        if (opened.remaining == 0L) {
            opened.close()
            return false
        }
        window = opened
        return true
    }

    private fun closeWindow() {
        window?.close()
        window = null
    }

    // ---------------------------------------------------------------- 流内并行读

    /**
     * 是否走并行窗口（改造前只有单窗口，这里是**唯一**的启用判据）。
     *
     * 四个条件缺一不可：
     * 1) 配置开关 > 0（0 = kill switch，完全旧行为）；
     * 2) 服务器认 Range（后端探测到「忽略 Range 回 200」后 caps 降级，这里立刻跟着关）——
     *    并行窗口对被忽略的 Range 会把 skip 放大 N 倍（拖到 2 GB 就是 N×2 GB 的流量）；
     * 3) 文件长度**已知**且 >= 4 MiB：长度未知就没法给闭区间切块，小文件一个请求就回来了；
     * 4) 本流没被限流过；seek 后 200 ms 内也不走（防拖动风暴）。
     */
    private fun parallelEligible(): Boolean {
        if (parallelSwitch <= 0) return false
        if (parallelDisabled) return false
        if (!backend.isRangeSupported()) return false
        if (totalSize < WebDavReadWindow.MIN_PARALLEL_BYTES) return false
        val streamLength = length
        // 本次只读一小段（例如抽帧取 64 KiB）时多开连接纯属浪费：剩余量也要够大
        if (streamLength >= 0L && streamLength < WebDavReadWindow.MIN_PARALLEL_BYTES) return false
        if (System.nanoTime() - serialOnlyUntilNanos < 0L) return false
        return true
    }

    /** 并行读一段；任何一条降级信号都当场退回单窗口，读的字节一个不丢（[pos] 没动过）。 */
    private fun readParallel(buf: ByteArray, off: Int, len: Int): Int {
        val active = parallelWindow ?: openParallelWindow()
        val n = try {
            active.read(buf, off, len)
        } catch (e: WebDavRangeIgnoredException) {
            // 服务器不认 Range：永久退回单窗口（老路径本地 skip，一条流只放大一次）
            degradeToSingleWindow("服务器忽略 Range（回 200）", e)
            return readInternal(buf, off, len)
        } catch (e: WebDavRangeThrottledException) {
            // 限流：本流立刻降级，同时把全局档位减半（其它流下次开窗口就会更保守）
            WebDavParallelBudget.onThrottled(e.code, e.retryAfterMs)
            degradeToSingleWindow("HTTP " + e.code + " 限流", e)
            return readInternal(buf, off, len)
        } catch (t: Throwable) {
            // 其它错误（截断 / 超时 / 取消）：窗口作废、释放缓冲，异常原样抛给上层。
            // 上层重试时会按当时的偏移重开窗口，与单窗口路径"下次 read 再发请求"的语义一致。
            closeParallelWindowIfAny()
            throw t
        }
        if (n > 0) pos += n
        return n
    }

    /**
     * 建并行窗口（懒建：开流时那次 Range 只用来探长度/报 404，真正并行从第一次 read 开始）。
     *
     * 顺带算两个路数：
     * - 稳态 = min(配置, 全局档位)；
     * - 起播 = min(4, 档位 + 1)，且窗口内与稳态取大值（配置 8 路时不该被"加速"压回 4 路）。
     */
    private fun openParallelWindow(): WebDavReadWindow {
        val configured = parallelSwitch
        WebDavParallelBudget.noteDesired(configured)
        val level = WebDavParallelBudget.current()
        val steady = minOf(configured, level).coerceAtLeast(1)
        val boost = minOf(BOOST_PARALLEL, level + 1)
        val boostBlocks = nextWindowBoostBlocks

        // 开流时那第一个「探长度」的响应体到这里就没用了：留着会白占一条连接
        closeWindow()
        val streamLength = length
        val endAbs = when {
            streamLength >= 0L -> startOffset + streamLength
            totalSize >= 0L -> totalSize
            else -> -1L
        }
        val opened = WebDavReadWindow(
            fetch = { startAbs, span, onCall ->
                backend.getRange(path, startAbs, span, throttleAsSignal = true, onCall = onCall)
            },
            startAbs = startOffset + pos,
            endAbs = endAbs,
            parallel = steady,
            pathForLog = path,
            boostBytes = WebDavReadWindow.DEFAULT_BLOCK_BYTES.toLong() * boostBlocks,
            boostParallel = boost,
        )
        parallelWindow = opened
        AppLog.d(
            TAG,
            "启用流内并行读：" + path + "（偏移 " + pos + "，稳态 " + steady + " 路，起播 " +
                maxOf(steady, boost) + " 路 × " + boostBlocks + " 块）",
        )
        return opened
    }

    /** 退回单窗口：关掉并行窗口（取消在飞请求）并标记本流不再并行。 */
    private fun degradeToSingleWindow(reason: String, cause: Throwable) {
        parallelDisabled = true
        closeParallelWindowIfAny()
        AppLog.w(TAG, "并行读退回单窗口（" + reason + "）：" + path + " / " + cause.message)
    }

    private fun closeParallelWindowIfAny() {
        parallelWindow?.close()
        parallelWindow = null
    }

    private fun checkOpen() {
        if (closed) throw StorageException.Unknown("流已关闭：$path")
    }

    companion object {
        private const val TAG = "storage-webdav"

        private const val MAX_EMPTY_WINDOWS = 2

        /** seek 之后只允许单窗口的时间（毫秒）：拖动风暴防护。 */
        private const val SEEK_SERIAL_MS = 200L

        /**
         * 起播加速段：一条流的**开头**按 8 块（块 1 MiB → 8 MiB）用更高并行度。
         *
         * 为什么按块而不是写死字节：窗口的缓冲/预读都以块为单位，写成块数后改块大小不会
         * 让"加速段"突然变成半个缓冲或八倍缓冲。8 MiB 这个量级来自 VLC 的起播缓存：
         * LAN 1500 ms 在 40 Mbps 下约 7.5 MB，正好一段加速能覆盖；公网 4000 ms 时更长的
         * 加速段收益递减（那时瓶颈已经是链路本身，多开只会更容易被反代限流）。
         */
        private const val BOOST_BLOCKS_ON_START = 8

        /** seek 之后的加速段：1 块，够把拖动后的首帧顶出来就收手。 */
        private const val BOOST_BLOCKS_AFTER_SEEK = 1

        /** 起播加速最多几路：稳态 3 路上再 +1，超过 4 路对首帧没什么帮助，反而更容易被限流。 */
        private const val BOOST_PARALLEL = 4

        /**
         * 建流并**立刻发第一个 Range 请求**。
         *
         * 这样做有两个好处：404 / 403 /「目标是目录」在 openRead 阶段就按 [StorageException] 报出来
         * （与 FileStorageBackend 的行为一致），且拿到 Content-Range 后 [length] 立刻是准确值。
         *
         * 必须在 `Dispatchers.IO` 上调用（内部是同步 OkHttp 调用）。
         */
        internal fun open(
            backend: WebDavStorageBackend,
            path: String,
            startOffset: Long,
            requestedLength: Long,
        ): WebDavRangeStream {
            val stream = WebDavRangeStream(backend, path, startOffset, requestedLength)
            stream.openWindow(startOffset)
            return stream
        }
    }
}

/** `openRead(length = 0)` 的空流：一个请求都不发，立刻读到 EOF。 */
internal class EmptyRangeStream : RangeStream {

    override val length: Long = 0L

    override suspend fun read(buf: ByteArray, off: Int, len: Int): Int = -1

    override suspend fun seek(position: Long) = Unit

    override fun position(): Long = 0L

    override fun close() = Unit
}
