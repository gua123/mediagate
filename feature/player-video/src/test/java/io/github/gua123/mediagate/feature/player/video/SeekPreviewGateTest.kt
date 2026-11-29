package io.github.gua123.mediagate.feature.player.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 拖拽预览的取帧判据（**2026-11-28** 用户要求：拖动进度时显示该时间点的缩略图，
 * 但「拖动中节流请求」「远端文件不要拖一次拉一堆流量」）。
 *
 * 纯 JVM 单测：这条链路最容易出错的地方全在边界上（去抖窗口、单飞、片尾、失败重试），
 * 真机手感验证不出来，只能靠这里钉住。
 */
class SeekPreviewGateTest {

    @Test
    fun `同一时间桶只请求一次`() {
        val gate = SeekPreviewGate()
        gate.beginGesture()
        assertEquals(SeekPreviewDecision.Wait(140L, 1_000L), gate.onTarget(1_000L, 0L, isLocal = false))
        // 去抖到点后发的是**手指最新位置**（1.2 s），不是最早那个 1.0 s：同一桶里以最后停下的为准
        assertEquals(SeekPreviewDecision.Fetch(1_200L, 0L), gate.onTarget(1_200L, 140L, isLocal = false))
        assertEquals(SeekPreviewDecision.None, gate.onResult(bucket = 0L, success = true, nowMs = 260L))
        // 位置在桶内变了（1.2 s → 4.9 s），但还是第 0 桶 ⇒ 不再发请求
        assertEquals(SeekPreviewDecision.None, gate.onTarget(4_900L, 300L, isLocal = false))
    }

    @Test
    fun `跨到下一个桶才重新请求`() {
        val gate = SeekPreviewGate()
        gate.beginGesture()
        gate.onTarget(1_000L, 0L, isLocal = false)
        assertEquals(SeekPreviewDecision.Fetch(1_000L, 0L), gate.onTarget(1_000L, 140L, isLocal = false))
        assertEquals(SeekPreviewDecision.None, gate.onResult(0L, true, 200L))
        // 第 1 桶：从首见时刻重新计去抖
        assertEquals(SeekPreviewDecision.Wait(140L, 6_000L), gate.onTarget(6_000L, 300L, isLocal = false))
        assertEquals(SeekPreviewDecision.Fetch(6_000L, 1L), gate.onTarget(6_000L, 440L, isLocal = false))
    }

    @Test
    fun `在飞期间只留最新 pending，完成后发最新那个`() {
        val gate = SeekPreviewGate()
        gate.beginGesture()
        gate.onTarget(1_000L, 0L, isLocal = false)
        assertEquals(SeekPreviewDecision.Fetch(1_000L, 0L), gate.onTarget(1_000L, 140L, isLocal = false))
        // 在飞时快速掠过第 1、2 桶：只记最新（第 2 桶），不发请求、不排队
        assertEquals(SeekPreviewDecision.None, gate.onTarget(6_000L, 200L, isLocal = false))
        assertEquals(SeekPreviewDecision.None, gate.onTarget(11_000L, 260L, isLocal = false))
        // 第 0 桶回来 ⇒ 直接发最新的第 2 桶（第 1 桶被丢掉，没有排队的请求）
        assertEquals(SeekPreviewDecision.Fetch(11_000L, 2L), gate.onResult(0L, true, 500L))
    }

    @Test
    fun `去抖窗口内只等，窗口到了才发`() {
        val gate = SeekPreviewGate()
        gate.beginGesture()
        assertEquals(SeekPreviewDecision.Wait(140L, 3_000L), gate.onTarget(3_000L, 0L, isLocal = false))
        assertEquals(SeekPreviewDecision.Wait(80L, 3_000L), gate.onTarget(3_000L, 60L, isLocal = false))
        assertEquals(SeekPreviewDecision.Wait(1L, 3_000L), gate.onTarget(3_000L, 139L, isLocal = false))
        assertEquals(SeekPreviewDecision.Fetch(3_000L, 0L), gate.onTarget(3_000L, 140L, isLocal = false))
    }

    @Test
    fun `连续快速滑动时一个请求都不发`() {
        val gate = SeekPreviewGate()
        gate.beginGesture()
        // 每 40 ms 跨一个桶（约等于整条进度条 1 秒扫完）：全是 Wait，没有一个 Fetch
        var nowMs = 0L
        var fetches = 0
        for (step in 0..90) {
            val decision = gate.onTarget(step * 5_000L, nowMs, isLocal = false)
            if (decision is SeekPreviewDecision.Fetch) fetches++
            assertTrue("第 " + step + " 次滑动不该立刻发请求", decision !is SeekPreviewDecision.Fetch)
            nowMs += 40L
        }
        assertEquals(0, fetches)
    }

    @Test
    fun `本地文件成功后才给邻桶预热`() {
        val gate = SeekPreviewGate()
        gate.beginGesture()
        gate.onTarget(12_500L, 0L, isLocal = true)
        assertEquals(SeekPreviewDecision.Fetch(12_500L, 2L), gate.onTarget(12_500L, 140L, isLocal = true))
        // 第 2 桶 ⇒ 预热第 1、3 桶
        assertEquals(SeekPreviewDecision.Prefetch(listOf(1L, 3L)), gate.onResult(2L, true, 240L))

        // 第 0 桶没有"前一个"，只预热第 1 桶
        val first = SeekPreviewGate()
        first.beginGesture()
        first.onTarget(1_000L, 0L, isLocal = true)
        assertEquals(SeekPreviewDecision.Fetch(1_000L, 0L), first.onTarget(1_000L, 140L, isLocal = true))
        assertEquals(SeekPreviewDecision.Prefetch(listOf(1L)), first.onResult(0L, true, 240L))
    }

    @Test
    fun `远端文件绝不预热`() {
        val gate = SeekPreviewGate()
        gate.beginGesture()
        gate.onTarget(12_500L, 0L, isLocal = false)
        assertEquals(SeekPreviewDecision.Fetch(12_500L, 2L), gate.onTarget(12_500L, 140L, isLocal = false))
        // 远端每抽一帧都要过网：「不要拖一次拉一堆流量」⇒ 完成后什么都不做
        assertEquals(SeekPreviewDecision.None, gate.onResult(2L, true, 240L))
        assertEquals(emptyList<Long>(), SeekPreviewPlan.neighbourBuckets(2L, isLocal = false))
    }

    @Test
    fun `失败不预热，但同一桶允许再试一次`() {
        val gate = SeekPreviewGate()
        gate.beginGesture()
        gate.onTarget(1_000L, 0L, isLocal = true)
        assertEquals(SeekPreviewDecision.Fetch(1_000L, 0L), gate.onTarget(1_000L, 140L, isLocal = true))
        // 远端抖动/文件坏帧：既没有字节，也不该去预热
        assertEquals(SeekPreviewDecision.None, gate.onResult(0L, success = false, nowMs = 300L))
        // 这一桶不占位：同一个桶再停一次还能重试（否则一次抖动就让 HUD 永远「生成中」）
        assertEquals(SeekPreviewDecision.Wait(140L, 2_000L), gate.onTarget(2_000L, 400L, isLocal = true))
        assertEquals(SeekPreviewDecision.Fetch(2_000L, 0L), gate.onTarget(2_000L, 540L, isLocal = true))
    }

    @Test
    fun `负数与 0 都归到第 0 桶`() {
        assertEquals(0L, SeekPreviewPlan.bucketOf(-5_000L))
        assertEquals(0L, SeekPreviewPlan.bucketOf(-1L))
        assertEquals(0L, SeekPreviewPlan.bucketOf(0L))
        assertEquals(0L, SeekPreviewPlan.bucketOf(4_999L))
        assertEquals(1L, SeekPreviewPlan.bucketOf(5_000L))
        assertEquals(0L, SeekPreviewPlan.positionOf(-3L))
        assertEquals(10_000L, SeekPreviewPlan.positionOf(2L))

        val gate = SeekPreviewGate()
        gate.beginGesture()
        assertEquals(SeekPreviewDecision.Wait(140L, 0L), gate.onTarget(-8_000L, 0L, isLocal = false))
        assertEquals(SeekPreviewDecision.Fetch(0L, 0L), gate.onTarget(-8_000L, 140L, isLocal = false))
    }

    @Test
    fun `拖到片尾不越界`() {
        val duration = 600_000L // 10 分钟 = 第 0..120 桶
        val gate = SeekPreviewGate()
        gate.beginGesture()
        // 拖过头（900 s）也夹回时长本身
        assertEquals(
            SeekPreviewDecision.Wait(140L, 600_000L),
            gate.onTarget(900_000L, 0L, isLocal = true, durationMs = duration),
        )
        assertEquals(
            SeekPreviewDecision.Fetch(600_000L, 120L),
            gate.onTarget(900_000L, 140L, isLocal = true, durationMs = duration),
        )
        // 最后一个桶没有 +1（越过 EOF 抽也是白抽），只预热 119
        assertEquals(SeekPreviewDecision.Prefetch(listOf(119L)), gate.onResult(120L, true, 200L))
    }

    @Test
    fun `松手后回来的帧不预热`() {
        val gate = SeekPreviewGate()
        gate.beginGesture()
        gate.onTarget(12_500L, 0L, isLocal = true)
        assertEquals(SeekPreviewDecision.Fetch(12_500L, 2L), gate.onTarget(12_500L, 140L, isLocal = true))
        gate.endGesture()
        // HUD 都没了，再抽两张邻桶没人看
        assertEquals(SeekPreviewDecision.None, gate.onResult(2L, true, 240L))
    }

    @Test
    fun `卡死的在飞请求会被超时兜底放掉`() {
        val gate = SeekPreviewGate()
        gate.beginGesture()
        gate.onTarget(0L, 0L, isLocal = false)
        assertEquals(SeekPreviewDecision.Fetch(0L, 0L), gate.onTarget(0L, 140L, isLocal = false))
        // 6 秒都没回来：当它丢了，允许重新发（否则之后每次拖动都被单飞挡住）
        assertEquals(SeekPreviewDecision.Wait(140L, 6_000L), gate.onTarget(6_000L, 6_200L, isLocal = false))
        assertEquals(SeekPreviewDecision.Fetch(6_000L, 1L), gate.onTarget(6_000L, 6_340L, isLocal = false))
        // 旧的那次迟到 ⇒ 忽略，不把新的在飞清掉
        assertEquals(SeekPreviewDecision.None, gate.onResult(0L, true, 6_400L))
    }
}
