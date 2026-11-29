package io.github.gua123.mediagate.feature.player.video

/**
 * 拖拽进度条的缩略图：**什么时候该抽一帧**（纯逻辑 / 纯状态机；2026-11-28）。
 *
 * 用户原话（2026-11-28）：
 * 「播放页横向拖动进度时，在拖动位置附近显示该时间点的缩略图」，
 * 并给了四条口径：「拖动中节流请求」「有内存缓存」「取不到时显示『生成中』而不是空白」
 * 「远端文件不要拖一次拉一堆流量（按时间桶取，邻桶预热可选）」。
 *
 * 为什么单独一个文件：**抽帧本身不在这里**。真正的解码在 :app（那里才有
 * MediaMetadataRetriever / RandomAccessSource / 32 条内存缓存），本模块只回答「发不发」。
 * 把判据做成状态机，就可以在 JVM 里把边界（去抖、单飞、同桶不重发、失败重试、片尾）
 * 全部钉死，不用真机来回试——历史上这套节流是直接写死在 ViewModel 里的
 * （0.1.42 的 PreviewBucket + loadPreviewFrame），只能靠手感验证，删改一次就丢。
 *
 * 分工（阶段 2 的接线也按这个来）：
 * - 本文件：SeekPreviewGate 决定「发 / 等 / 预取」，SeekPreviewPlan 给时间桶口径；
 * - :app 的 VideoPlayerEnvironment.previewFrame：真抽帧 + LRU + **本地**邻桶预热；
 * - ViewModel：把 SeekPreviewDecision 翻译成协程（Fetch → previewFrame，Wait → delay 后重问）。
 */
object SeekPreviewPlan {

    /**
     * 一个时间桶多长（毫秒）。
     *
     * **必须与 :app 侧预览缓存的 key 同一口径**（path + "@" + positionMs / BUCKET_MS），
     * 否则「同桶不重发」会失效：界面以为换了一桶、缓存以为是同一桶，两边就这么错开。
     * 5 秒的理由（沿用 0.1.42）：拖动时相邻 5 秒的画面几乎一样，省下的是**解码次数**，
     * 而解码才是这条链路上最贵的一步（本地直读 30~120 ms，远端还要先过网拉数据）。
     */
    const val BUCKET_MS: Long = 5_000L

    /**
     * 「停顿去抖」窗口（毫秒）：手指在**同一个桶**里停够这么久才真的去抽帧。
     *
     * 用户要求「远端文件不要拖一次拉一堆流量」，而拖动事件的密度是「每个像素一次」，
     * 一帧却要几十到几百毫秒 ⇒ 连续快速滑动时**一个请求都不该发**（发了也追不上手指，
     * 还会把远端的读带宽占满，反而拖慢真正的 seek）。
     * 取 140 的理由：120 太贴近手指换向的间隔（快速来回滑会不断误触发），
     * 160 会让「停手 → 出图」慢半拍（真机本地直读一帧约 30~120 ms）。
     */
    const val SETTLE_MS: Long = 140L

    /**
     * 在飞请求的兜底超时（毫秒）。
     *
     * 抽帧偶尔会卡在远端的 socket 上（MMR 读到一半对端不响应）。没有这条兜底的话，
     * 一次卡死会让之后每次拖动都被「单飞」挡住 ⇒ HUD 永远停在「生成中」，
     * 用户只能退出重进。6 秒 = 远端起播都该有结果的量级，再久就当它丢了。
     */
    const val IN_FLIGHT_TIMEOUT_MS: Long = 6_000L

    /**
     * positionMs 落在第几个桶。
     *
     * 负数/0 一律归到第 0 桶（沿用 0.1.42 的修法）：拖到开头时位置可能算出 -1，
     * 不夹住就会出现「负桶」，缓存 key 与预热下标全乱。
     */
    fun bucketOf(positionMs: Long): Long = if (positionMs <= 0L) 0L else positionMs / BUCKET_MS

    /** 第 bucket 桶的代表位置（桶起点，毫秒）——预热就取这个点，与缓存 key 对得上。 */
    fun positionOf(bucket: Long): Long = bucket.coerceAtLeast(0L) * BUCKET_MS

    /**
     * 该预热哪几个邻桶。
     *
     * **只对本地文件**（isLocal）预热 ±1 桶：远端每抽一帧都要过网拉数据，
     * 预热等于「用户还没看就先花掉两份流量」，正撞上「远端文件不要拖一次拉一堆流量」这条要求；
     * 本地是磁盘直读，两份解码换来下一次拖动几乎瞬时出图，划算。
     *
     * @param lastBucket 片子的最后一个桶（时长 / BUCKET_MS）；未知时传 Long.MAX_VALUE。
     *   拖到片尾时 +1 桶已经越过 EOF，抽也是白抽——夹住它，别让「拖到片尾」变成每次都多抽一帧空。
     */
    fun neighbourBuckets(
        bucket: Long,
        isLocal: Boolean,
        lastBucket: Long = Long.MAX_VALUE,
    ): List<Long> {
        if (!isLocal) return emptyList()
        val result = ArrayList<Long>(2)
        val previous = bucket - 1L
        if (previous >= 0L) result += previous
        val next = bucket + 1L
        if (next <= lastBucket) result += next
        return result
    }
}

/**
 * 一次判定的结果（对应需求里的 NONE / WAIT / FETCH / PREFETCH）。
 *
 * 刻意保持「无副作用、可直接比较」：单测里 assertEquals(Fetch(6000, 1), decision) 就能钉住行为。
 */
sealed interface SeekPreviewDecision {

    /** 什么都不用做（这一桶已经取过 / 正在取 / 手势已经结束）。 */
    data object None : SeekPreviewDecision

    /**
     * 还没到发请求的时候：调用方 delay(dueInMs) 之后拿同一个 positionMs 再问一次
     * SeekPreviewGate.onTarget —— 不 delay 的话，手指停住时不会再有事件进来，
     * 这一帧就永远发不出去，HUD 也就永远停在「生成中」。
     */
    data class Wait(val dueInMs: Long, val positionMs: Long) : SeekPreviewDecision

    /**
     * 现在去抽这一帧。
     *
     * @param positionMs 传给 previewFrame 的位置（已夹在 0..时长 内；正常就是手指停下的位置）。
     * @param bucket 这次请求占用的桶（完成后原样回传给 SeekPreviewGate.onResult：
     *   用它挡住「超时放弃之后才回来的旧结果」）。
     */
    data class Fetch(val positionMs: Long, val bucket: Long) : SeekPreviewDecision

    /**
     * 顺手预热这几个桶（**只会在本地文件 + 本次抽帧成功**时出现）。
     *
     * 提示性决策：:app 的 previewFrame 抽帧成功后会自己预热同一组桶（历史行为，保持），
     * 所以调用方不实现它也完全正确；真要自己发，也只会命中 LRU，不产生流量。
     */
    data class Prefetch(val buckets: List<Long>) : SeekPreviewDecision
}

/**
 * 拖拽预览的**单飞 + 去抖 + 最新优先**状态机（非线程安全：只在主线程/ViewModel 里用）。
 *
 * 三条硬约束（缺一条都会重演历史缺陷）：
 * 1. **单飞**：同一时刻只允许一次抽帧在飞。抽帧几百毫秒、拖动事件几十毫秒一次，
 *    不单飞就会堆出一队请求——用户早滑走了，还在为中间那些帧解码（这也是「越拖越卡」的来源）。
 * 2. **最新优先**：在飞期间来的目标只记「最新的那一个」（pending），绝不排队；
 *    在飞的那次回来时直接发最新的那个，中间扫过的桶全部丢掉。
 * 3. **停顿去抖**：同桶连续事件不重置计时（首见时刻 Target.firstSeenMs），
 *    停够 SeekPreviewPlan.SETTLE_MS 才发；快速滑动全程一个请求都不发。
 *
 * 生命周期：beginGesture() → onTarget()* →（Fetch）→ onResult() → … → endGesture()。
 * 跨手势会重置「同桶不重发」的记忆（:app 侧是内存缓存，再问一次几乎零成本；
 * 不重置的话，第二次在同一位置按下就永远拿不到帧，只能一直显示「生成中」）。
 */
class SeekPreviewGate(
    private val settleMs: Long = SeekPreviewPlan.SETTLE_MS,
    private val inFlightTimeoutMs: Long = SeekPreviewPlan.IN_FLIGHT_TIMEOUT_MS,
) {

    /**
     * 一个目标（想看的帧）。
     *
     * @param firstSeenMs 这个桶**第一次**被选中的时刻：去抖从它开始算，
     *   手指在同一桶里抖动不会把窗口一直往后推（否则手一直微动就永远不发）。
     * @param dispatchedMs 真正发出去的时刻（只在 inFlight 里有意义），超时兜底用。
     */
    private data class Target(
        val positionMs: Long,
        val bucket: Long,
        val firstSeenMs: Long,
        val isLocal: Boolean,
        val lastBucket: Long,
        val dispatchedMs: Long = Long.MIN_VALUE,
    )

    /** 正在飞的那次请求；null = 空闲。 */
    private var inFlight: Target? = null

    /** 在飞期间攒下的「最新想要的那一帧」；只留一个，后来的覆盖前面的。 */
    private var pending: Target? = null

    /** 本次手势里已经发过（或已拿到）的桶：同桶不重发。失败时会清掉，允许再试一次。 */
    private var servedBucket: Long? = null

    /** 手指是否还按着（false 时结果只做清理，不再预热——松手了，HUD 也没了）。 */
    private var active: Boolean = false

    /** 按下：允许同一桶重新请求，丢掉上一次手势遗留的 pending。 */
    fun beginGesture() {
        active = true
        pending = null
        servedBucket = null
    }

    /**
     * 松手：不再补最后那一帧（HUD 已经消失，补了也没人看）。
     *
     * 已经发出去的那次**不取消**：抽帧是幂等的，回来还能用（与历史实现「不取消上一帧」一致）。
     */
    fun endGesture() {
        active = false
        pending = null
    }

    /**
     * 手指到了 positionMs（拖动中每个事件都调）。
     *
     * @param nowMs 单调时钟（SystemClock.uptimeMillis()）；**必须单调**，墙钟跳变会让去抖失效。
     * @param isLocal 这个文件是不是本地真实文件（只有本地才预热邻桶）。
     * @param durationMs 总时长；>0 时会把目标夹在 0..时长，并据此挡住片尾的越界预热。
     */
    fun onTarget(
        positionMs: Long,
        nowMs: Long,
        isLocal: Boolean,
        durationMs: Long = 0L,
    ): SeekPreviewDecision {
        // 漏调 beginGesture 也不该整条链路哑掉：来目标就算手势在进行
        active = true
        val clamped = if (durationMs > 0L) {
            positionMs.coerceIn(0L, durationMs)
        } else {
            positionMs.coerceAtLeast(0L)
        }
        val bucket = SeekPreviewPlan.bucketOf(clamped)
        val lastBucket = if (durationMs > 0L) SeekPreviewPlan.bucketOf(durationMs) else Long.MAX_VALUE

        // 在飞超时兜底：卡死的那次当它丢了，否则后面所有拖动都被单飞挡住
        val flying = inFlight
        if (flying != null && nowMs - flying.dispatchedMs > inFlightTimeoutMs) {
            inFlight = null
            servedBucket = null
        }

        // 同桶不重发（这一桶已经拿到，或者正在取）
        val current = inFlight
        if (servedBucket == bucket || current?.bucket == bucket) {
            pending = null
            return SeekPreviewDecision.None
        }

        // 记下最新目标：同桶保留最早的首见时刻（见 Target.firstSeenMs）
        val previous = pending
        pending = if (previous != null && previous.bucket == bucket) {
            previous.copy(positionMs = clamped, isLocal = isLocal, lastBucket = lastBucket)
        } else {
            Target(clamped, bucket, nowMs, isLocal, lastBucket)
        }

        // 单飞：在飞期间只记下来，等 onResult 再决定（不排队、不叠加）
        if (current != null) return SeekPreviewDecision.None
        return flushPending(nowMs)
    }

    /**
     * 一次抽帧结束了（成功与否都要调，否则单飞永远不释放）。
     *
     * @param bucket 刚结束的那次请求的桶（SeekPreviewDecision.Fetch.bucket 原样回传）。
     *   与在飞的那次对不上 = 迟到的旧结果（已超时放弃 / 已换片），只做清理，不预热。
     * @param success 有没有拿到非空字节：失败不占位（同一桶还能再试一次），也绝不预热
     *   （连当前帧都解不出来，邻桶大概率也解不出来，白烧 CPU）。
     */
    fun onResult(bucket: Long, success: Boolean, nowMs: Long): SeekPreviewDecision {
        val done = inFlight
        if (done == null || done.bucket != bucket) {
            // 陈旧结果：还能发的 pending 顺手发掉，但不预热（这一帧已经不是用户在看的那一段了）
            return if (active) flushPending(nowMs) else SeekPreviewDecision.None
        }
        inFlight = null
        if (!success) servedBucket = null
        if (!active) {
            pending = null
            return SeekPreviewDecision.None
        }
        val target = pending
        // 有更新的目标 ⇒ 最新优先；失败时哪怕是同一桶也允许再来一次（最多两次：pending 发完就空）
        if (target != null && (target.bucket != bucket || !success)) {
            return flushPending(nowMs)
        }
        pending = null
        if (!success || !done.isLocal) return SeekPreviewDecision.None
        val buckets = SeekPreviewPlan.neighbourBuckets(
            bucket = done.bucket,
            isLocal = true,
            lastBucket = done.lastBucket,
        )
        return if (buckets.isEmpty()) SeekPreviewDecision.None else SeekPreviewDecision.Prefetch(buckets)
    }

    /** 把 pending 变成 Fetch（到点了）或者 Wait（还没停够）。 */
    private fun flushPending(nowMs: Long): SeekPreviewDecision {
        val target = pending ?: return SeekPreviewDecision.None
        val waited = nowMs - target.firstSeenMs
        if (waited < settleMs) {
            return SeekPreviewDecision.Wait(settleMs - waited, target.positionMs)
        }
        pending = null
        servedBucket = target.bucket
        inFlight = target.copy(dispatchedMs = nowMs)
        return SeekPreviewDecision.Fetch(target.positionMs, target.bucket)
    }
}
