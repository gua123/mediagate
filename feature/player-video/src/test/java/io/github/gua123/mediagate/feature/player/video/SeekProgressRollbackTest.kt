package io.github.gua123.mediagate.feature.player.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.gua123.mediagate.media.engine.DecoderMode
import io.github.gua123.mediagate.media.engine.EngineKind
import io.github.gua123.mediagate.media.engine.EngineSnapshot
import io.github.gua123.mediagate.media.engine.EngineSwitchPlanner
import io.github.gua123.mediagate.media.engine.MediaSourceRef
import io.github.gua123.mediagate.media.engine.SwitchPlan
import io.github.gua123.mediagate.media.engine.SwitchReason

/**
 * 进度条「快进后回滚」的回归钉子（**2026-11-28**）。
 *
 * 用户原话：「通过滑动画面快进 20 秒，但进度条出现了回滚现象」——画面横滑快进 20 秒后，
 * 进度条先往回掉一下（然后才追上来）。
 *
 * 现场成因：LibVLC 的 `setTime` 是**异步**的、Media3 `seekTo` 之后 `currentPosition` 也可能还是
 * seek 之前的值 ⇒ ViewModel 在 seekTo 之后立刻采一次样拿到的是**旧位置**，归约把
 * [VideoPlayerUiState.positionMs] 覆盖回旧值；随后每 500 ms 的 ticker 也参与这场竞争。
 *
 * 修法：状态机里加 seek 落点守卫（[SeekSettleGuard] + [VideoPlayerUiState.seekTargetMs]）。
 * 下面这些用例是纯状态迁移，跑在 JVM 上；最后一个类用真实 ViewModel 走一遍"横滑松手"的现场。
 */
class SeekProgressRollbackTest {

    private val duration = 600_000L

    /** 走一遍用户现场：起点 100_000，拖到 120_000（快进 20 秒），松手。 */
    private fun committedAt120s(): VideoPlayerUiState =
        VideoPlayerUiState(positionMs = 100_000L, durationMs = duration)
            .reduce(VideoPlayerEvent.SeekStarted)
            .reduce(VideoPlayerEvent.SeekChanged(120_000f / duration.toFloat()))
            .reduce(VideoPlayerEvent.SeekFinished)

    /** 一次内核轮询采样（还在播、没缓冲、没播完）。 */
    private fun sample(positionMs: Long): VideoPlayerEvent.Tick = VideoPlayerEvent.Tick(
        positionMs = positionMs,
        durationMs = duration,
        playing = true,
        buffering = false,
        ended = false,
    )

    private fun plan(): SwitchPlan = EngineSwitchPlanner.plan(
        from = EngineKind.MEDIA3,
        to = EngineKind.VLC,
        snapshot = EngineSnapshot(
            media = MediaSourceRef("fake:video", "Movies/a.mp4", "a.mp4"),
            positionMs = 120_000L,
            durationMs = duration,
            playWhenReady = true,
        ),
        reason = SwitchReason.USER_REQUEST,
    )

    // ---------------------------------------------------------------- ① 主用例（回归钉子）

    @Test
    fun 快进松手后_内核还报旧位置时进度条不回滚() {
        val committed = committedAt120s()
        assertEquals(120_000L, committed.positionMs)

        val afterStaleSample = committed.reduce(sample(100_400L))

        assertEquals(
            "内核 seek 是异步的：旧采样不许把进度条拖回落点之前",
            120_000L,
            afterStaleSample.positionMs,
        )
    }

    // ---------------------------------------------------------------- ② 容差内直接采信

    @Test
    fun 差九百毫秒的采样落在容差内_接受并解除守卫() {
        val accepted = committedAt120s().reduce(sample(119_100L))

        assertEquals(119_100L, accepted.positionMs)
        assertNull("容差内即视为已对准落点，守卫要撤", accepted.seekTargetMs)
        assertEquals(0, accepted.seekHoldTicks)

        // 守卫解除之后，后面的采样照常跟随真实进度（不会卡在落点上）
        assertEquals(121_000L, accepted.reduce(sample(121_000L)).positionMs)
    }

    // ---------------------------------------------------------------- ③ 保持上限

    @Test
    fun 内核完全不认这次seek_保持到上限后接受真实值() {
        var state = committedAt120s()
        repeat(SeekSettleGuard.MAX_HOLD_TICKS) { round ->
            state = state.reduce(sample(100_400L))
            assertEquals("第 " + (round + 1) + " 个采样仍要按在落点上", 120_000L, state.positionMs)
            assertEquals(round + 1, state.seekHoldTicks)
        }
        assertEquals("还没到上限，守卫仍在", 120_000L, state.seekTargetMs ?: -1L)

        val afterLimit = state.reduce(sample(100_400L))
        assertEquals("保持用尽后必须接受真实值：进度条不永久骗人", 100_400L, afterLimit.positionMs)
        assertNull(afterLimit.seekTargetMs)
        assertEquals(0, afterLimit.seekHoldTicks)
    }

    // ---------------------------------------------------------------- ④ 片尾

    @Test
    fun 拖到片尾_略小于落点的采样在容差内被接受() {
        val committed = VideoPlayerUiState(positionMs = 580_000L, durationMs = duration)
            .reduce(VideoPlayerEvent.SeekStarted)
            .reduce(VideoPlayerEvent.SeekChanged(1f))
            .reduce(VideoPlayerEvent.SeekFinished)
        assertEquals(duration, committed.positionMs)

        // 关键帧对齐：落在 598.8 秒（差 1.2 秒，仍在容差内）
        val accepted = committed.reduce(sample(598_800L))

        assertEquals(598_800L, accepted.positionMs)
        assertNull(accepted.seekTargetMs)
    }

    // ---------------------------------------------------------------- ⑤ PIP 跳转与断点续播

    @Test
    fun PIP快进快退的SeekedTo同样受保护() {
        val jumped = VideoPlayerUiState(positionMs = 30_000L, durationMs = duration)
            .reduce(VideoPlayerEvent.SeekedTo(40_000L))
        assertEquals(40_000L, jumped.positionMs)
        assertEquals(40_000L, jumped.seekTargetMs ?: -1L)

        // 内核还没走：采样仍报 30.1 秒 ⇒ 不许掉回去
        val held = jumped.reduce(sample(30_100L))
        assertEquals(40_000L, held.positionMs)
        assertEquals("显示口径也要停在落点上", 40_000L, held.dragPositionMs)
        assertEquals(40_000L, held.seekTargetMs ?: -1L)

        // 内核追上来（在容差内）⇒ 解除
        val settled = held.reduce(sample(40_600L))
        assertEquals(40_600L, settled.positionMs)
        assertNull(settled.seekTargetMs)
    }

    @Test
    fun 断点续播的ResumeAvailable同样受保护() {
        val resumed = VideoPlayerUiState(positionMs = 0L, durationMs = duration)
            .reduce(VideoPlayerEvent.ResumeAvailable(230_000L))

        val held = resumed.reduce(sample(2_000L))

        assertEquals("续播 seek 之后的旧采样不许把进度条拖回开头", 230_000L, held.positionMs)
        assertTrue("续播提示不受守卫影响", held.resumeHint)
        assertEquals(230_000L, held.seekTargetMs ?: -1L)
    }

    // ---------------------------------------------------------------- ⑥ 清守卫

    @Test
    fun 换集与重新加载会清掉守卫() {
        val episode = committedAt120s().reduce(
            VideoPlayerEvent.EpisodeOpened(listOf("Movies/a.mp4", "Movies/b.mp4"), 1),
        )
        assertNull("换集后上一集的落点没有意义", episode.seekTargetMs)
        assertEquals(0, episode.seekHoldTicks)
        // 清掉之后新一集的采样照常覆盖（不会把新片子按在上一集的落点上）
        assertEquals(900L, episode.reduce(sample(900L)).positionMs)

        val reloaded = committedAt120s().reduce(VideoPlayerEvent.LoadStarted("Movies/c.mp4"))
        assertNull(reloaded.seekTargetMs)
        assertEquals(0, reloaded.seekHoldTicks)
        assertEquals(0L, reloaded.positionMs)
    }

    @Test
    fun 换内核开始与完成也会清掉守卫() {
        val planned = committedAt120s().reduce(VideoPlayerEvent.SwitchPlanned(plan()))
        assertNull(planned.seekTargetMs)
        assertEquals(0, planned.seekHoldTicks)

        val completed = committedAt120s().reduce(
            VideoPlayerEvent.SwitchCompleted(EngineKind.MEDIA3, DecoderMode.AUTO_HW, 120_000L, playing = true),
        )
        assertNull(completed.seekTargetMs)
        assertEquals(0, completed.seekHoldTicks)
    }

    @Test
    fun 新的拖拽开始会清掉上一次的守卫() {
        val started = committedAt120s().reduce(VideoPlayerEvent.SeekStarted)

        assertNull(started.seekTargetMs)
        assertEquals(0, started.seekHoldTicks)
        // 新拖拽的起点就是当前显示位置（落点），不会因为清守卫而跳走
        assertEquals(120_000L, started.dragPositionMs)
        assertEquals(120_000L, started.positionMs)
    }

    // ---------------------------------------------------------------- ⑦ 守卫不会卡死进度

    @Test
    fun 守卫解除后正常Tick照常覆盖_不会卡死进度() {
        var state = committedAt120s().reduce(sample(120_300L)) // 对准落点，解除
        assertNull(state.seekTargetMs)

        state = state.reduce(sample(121_000L))
        assertEquals(121_000L, state.positionMs)
        state = state.reduce(sample(121_500L))
        assertEquals(121_500L, state.positionMs)
    }

    @Test
    fun 采样越过落点更远_立即采信而不是把进度按住() {
        // 真在播、ticker 被系统拖慢了：采样已经跑过落点很多 ⇒ 那是真实前进，不是旧采样
        val accepted = committedAt120s().reduce(sample(125_000L))

        assertEquals(125_000L, accepted.positionMs)
        assertNull(accepted.seekTargetMs)
    }

    // ---------------------------------------------------------------- 守卫纯函数本身

    @Test
    fun 守卫裁决的三种情形() {
        // 两侧都在容差内都算对准（关键帧对齐可能偏上也可能偏下）
        assertEquals(SeekSettleGuard.Decision.ACCEPT, SeekSettleGuard.decide(120_000L, 118_600L, 0))
        assertEquals(SeekSettleGuard.Decision.ACCEPT, SeekSettleGuard.decide(120_000L, 121_500L, 0))
        // 落后落点 ⇒ 按住
        assertEquals(SeekSettleGuard.Decision.HOLD, SeekSettleGuard.decide(120_000L, 100_400L, 0))
        // 保持用尽 ⇒ 接受
        assertEquals(
            SeekSettleGuard.Decision.ACCEPT,
            SeekSettleGuard.decide(120_000L, 100_400L, SeekSettleGuard.MAX_HOLD_TICKS),
        )
        // 越过落点更远 ⇒ 接受
        assertEquals(SeekSettleGuard.Decision.ACCEPT, SeekSettleGuard.decide(120_000L, 125_000L, 0))
        // 落点与采样都不会是负数（内核偶尔报 -1）
        assertEquals(SeekSettleGuard.Decision.ACCEPT, SeekSettleGuard.decide(0L, -1L, 0))
    }
}
