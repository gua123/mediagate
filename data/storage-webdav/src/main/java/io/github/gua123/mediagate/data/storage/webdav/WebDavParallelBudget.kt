package io.github.gua123.mediagate.data.storage.webdav

import io.github.gua123.mediagate.core.common.AppLog

/**
 * WebDAV 流内并行读的**全局并发档位**（进程内所有 WebDAV 连接共享）。
 *
 * 为什么是全局而不是按连接记录各算各的：429 / 503 基本都来自服务器侧的**总量**限流
 * （NAS 的"每 IP 并发上限"、公网反代的令牌桶），一条连接踩到就说明这台机器已经在喊停。
 * 若按连接各算，N 条流会各踩一次、各自再降一次，请求风暴只会更凶；一处踩雷全进程一起收紧
 * 才是对服务器友好的做法。代价是同一台机器上的其它 WebDAV 连接也会被连带降速——正好符合
 * 「这台服务器现在不欢迎并发」的事实。
 *
 * 规则（2026-11-25 用户要求）：
 * - 踩到 429/503：档位**减半**（最小 1）；
 * - 之后**连续 60 s 没有新的 429/503**：回抬一档（一次只抬一档，避免刚恢复就把服务器再打趴）；
 * - 服务器给了 `Retry-After` 就按它压住恢复时间（比我们的 60 s 更权威）；
 * - 档位只是**上限**：每条流实际用的是 `min(配置, 档位)`，起播加速在此基础上 +1（最多 4 路）。
 *
 * 状态机很小（一个整数 + 两个时间戳），刻意不引入依赖，也刻意不落盘：App 重启后重新试探。
 */
internal object WebDavParallelBudget {

    /** 档位上限，与 [WebDavConfig.parallelReadWindows] 的合法上限一致。 */
    private const val CEILING_MAX = 8

    /** 没有任何配置时的一档（与 [WebDavConfig.parallelReadWindows] 的默认值一致）。 */
    private const val DEFAULT_LEVEL = 3

    /** 静默这么久才回抬一档。 */
    private const val RECOVER_AFTER_MS = 60_000L

    private const val TAG = "storage-webdav"

    private val lock = Any()

    /** 见过的最大配置值：回抬最多抬到这里。 */
    private var ceiling = DEFAULT_LEVEL

    /** 当前档位（1..ceiling）。 */
    private var level = DEFAULT_LEVEL

    /** 上一次「踩雷」或「回抬」的时间点；回抬计时从这里算。 */
    private var lastStepAt = 0L

    /** Retry-After 压住的时间点：在此之前不回抬。 */
    private var holdUntilMs = 0L

    /** 是否处于限流冷却中（false = 档位跟随配置，不做回抬计时）。 */
    private var throttled = false

    /** 时钟（单测注入，免得为了验证 60 s 回抬真的 sleep 一分钟）。 */
    internal var clock: () -> Long = { System.currentTimeMillis() }

    /** 上报配置需求：档位不超过见过的最大配置；没被限流过就跟着配置走。 */
    fun noteDesired(configured: Int) {
        val target = configured.coerceIn(1, CEILING_MAX)
        synchronized(lock) {
            if (target > ceiling) ceiling = target
            if (!throttled) level = ceiling
        }
    }

    /** 当前档位（顺带做一次「到点回抬」）。 */
    fun current(): Int = synchronized(lock) {
        recoverIfDue(clock())
        level
    }

    /**
     * 踩到 429/503：档位减半并进入冷却。
     *
     * @param code 原始状态码。
     * @param retryAfterMs 服务器给的 Retry-After（毫秒）；null = 没给。
     */
    fun onThrottled(code: Int, retryAfterMs: Long?) {
        synchronized(lock) {
            val now = clock()
            val before = level
            throttled = true
            level = (level / 2).coerceAtLeast(1)
            lastStepAt = now
            if (retryAfterMs != null && retryAfterMs > 0L) {
                holdUntilMs = maxOf(holdUntilMs, now + retryAfterMs)
            }
            AppLog.w(
                TAG,
                "HTTP $code 限流：并行档位 $before → $level" +
                    (retryAfterMs?.let { "（Retry-After ${it} ms 内不回抬）" } ?: ""),
            )
        }
    }

    /** Retry-After 还剩多久（毫秒，0 = 没有压制）；诊断与单测用。 */
    internal fun holdRemainingMs(): Long = synchronized(lock) { (holdUntilMs - clock()).coerceAtLeast(0L) }

    /** 单测复位（全局状态，不清会把限流带进其它用例）。 */
    internal fun reset() {
        synchronized(lock) {
            ceiling = DEFAULT_LEVEL
            level = DEFAULT_LEVEL
            lastStepAt = 0L
            holdUntilMs = 0L
            throttled = false
            clock = { System.currentTimeMillis() }
        }
    }

    private fun recoverIfDue(now: Long) {
        if (!throttled || level >= ceiling) return
        if (now < holdUntilMs) return
        if (now - lastStepAt < RECOVER_AFTER_MS) return
        level += 1
        lastStepAt = now
        if (level >= ceiling) throttled = false
        AppLog.i(TAG, "限流静默 ${RECOVER_AFTER_MS / 1000} s，并行档位回抬到 $level")
    }
}
