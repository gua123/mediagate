package io.github.gua123.mediagate.feature.player.video

import kotlin.math.abs

/**
 * seek 落点守卫（**2026-11-28**：修「画面横滑快进 20 秒，进度条先回滚一下」）。
 *
 * 为什么需要它：两个内核的 seek 都是**异步**的——LibVLC 的 `setTime` 要等解码器/关键帧对上，
 * Media3 `seekTo` 之后 `currentPosition` 也可能还是 seek 之前的值。ViewModel 在 seekTo 之后
 * 立刻采一次样，随后每 500 ms 的 ticker 也照采，于是**旧位置**会被当成事实写回
 * [VideoPlayerUiState.positionMs]：进度条先往回掉一下，等内核追上来再弹回落点。
 *
 * 口径：**进度条宁可短暂停在落点，也不回滚**。用户刚亲手把进度拖到哪儿，那才是他要去的地方；
 * "采样还没跟上"属于内核没准备好，不该让界面替内核否认用户刚才的动作。
 *
 * 守卫怎么用（迁移见 [VideoPlayerUiState.reduce]）：
 * - 武装（[VideoPlayerUiState.seekTargetMs] = 落点）：SeekFinished（拖拽松手）、SeekedTo（PIP/通知栏
 *   跳转、横滑松手）、ResumeAvailable（断点续播 seek）——凡是"刚让内核对准跳过去"的事件；
 * - 清除：LoadStarted、EpisodeOpened、SwitchPlanned、SwitchCompleted、SeekStarted（新的拖拽开始，
 *   以用户最新动作为准）；
 * - Tick：[decide] 给 ACCEPT 就照旧覆盖并解除守卫，给 HOLD 就把位置按在落点上、记一个"保持"。
 *
 * 常量为什么这么取：
 * - [TOLERANCE_MS] = 1500 ms：LibVLC 的 `setTime` 落在**关键帧**上，Media3 也会 clip 到 sync frame，
 *   与目标位置的偏差通常在 1 个 GOP（1~2 秒）以内；1500 ms 覆盖绝大多数片子，又不至于把
 *   "用户其实只想退一小段"误判成没生效的旧采样（那样进度条会钉在落点上不跟人走）。
 * - [MAX_HOLD_TICKS] = 6：ticker 500 ms 一次 ⇒ 最多 3 秒。内核真不认这次 seek（格式不支持、
 *   直播流、索引坏了…）时守卫必须自己放弃——**进度条可以短暂停在落点，但不能永久骗人**。
 */
object SeekSettleGuard {

    /** 采样与落点相差多少毫秒以内算"已经对准"（关键帧对齐口径）。 */
    const val TOLERANCE_MS: Long = 1_500L

    /** 最多连续保持多少个采样周期（ticker 500 ms ⇒ 3 秒）后必须接受真实值。 */
    const val MAX_HOLD_TICKS: Int = 6

    /** 守卫对一次采样的裁决。 */
    enum class Decision {

        /** 采样可信（已对准落点，或守卫用尽/采样已越过落点）：覆盖位置并解除守卫。 */
        ACCEPT,

        /** 采样落后于落点（典型是 seek 还没生效的旧值）：位置按在落点上，等下一次采样。 */
        HOLD,
    }

    /**
     * 裁决一次采样。
     *
     * @param targetMs 落点（[VideoPlayerUiState.seekTargetMs]）。
     * @param sampledMs 内核这次报的位置。
     * @param heldTicks 本次守卫已经保持过几个采样。
     */
    fun decide(targetMs: Long, sampledMs: Long, heldTicks: Int): Decision {
        val target = targetMs.coerceAtLeast(0L)
        val sampled = sampledMs.coerceAtLeast(0L)
        // 1) 已经对准落点（含关键帧对齐的少许偏差）⇒ 接受，守卫解除
        if (abs(sampled - target) <= TOLERANCE_MS) return Decision.ACCEPT
        // 2) 采样落在落点之前：要么是 seek 还没生效的旧值，要么是内核压根没跳过去。
        //    只要还允许保持，就宁可把进度条钉在落点上，也不让它往回掉。
        if (sampled < target && heldTicks < MAX_HOLD_TICKS) return Decision.HOLD
        // 3) 保持用尽，或采样已越过落点更远（那是真实的前进，不是旧采样）⇒ 接受，不许按着
        return Decision.ACCEPT
    }
}
