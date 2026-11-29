package io.github.gua123.mediagate.feature.player.video

import androidx.lifecycle.ViewModelStore
import io.github.gua123.mediagate.core.model.RemoteEntry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 拖拽预览帧的**接线**（2026-11-28）：从「手指滑到某个位置」到「`:app` 真的被叫去抽一帧」，
 * 中间那段协程桥（去抖延时、单飞、最新优先、失败重试、缓存回显、松手收尾）在纯 JVM 里钉住。
 *
 * 与 [SeekPreviewGateTest] 分工：那边测「该不该发」的判据（纯状态机），这边测「判据被翻译成协程之后」
 * 的行为——最容易出错的是**延时重问**与**在飞的请求**互相取消、以及结果回来时手势已经结束。
 *
 * 时钟：注入 `testScheduler.currentTime`。虚拟时间既是 delay 的时间、也是 Gate 的去抖时钟，
 * 两者共用同一个值，测试里 advanceTimeBy(140) 就是"手指停了 140 ms"。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SeekPreviewWireTest {

    private val dispatcher = StandardTestDispatcher()

    private val stores = mutableListOf<ViewModelStore>()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        clearViewModels()
        Dispatchers.resetMain()
    }

    /**
     * 每个用例都走它：**必须在 runTest 收尾之前**清掉 ViewModel。
     *
     * 原因与 VideoPlayerViewModelTest 里的 playerTest 同一条：播放页有一个永不结束的进度采样循环
     * （每 500 ms 一次 delay），runTest 在测试体结束后的收尾阶段会一直推进虚拟时间等它结束，
     * 于是永远不返回（现象是测试 JVM 100% CPU 卡死）。onCleared 会取消采样循环，放 finally 最稳。
     */
    private fun wireTest(body: suspend TestScope.() -> Unit) = runTest(dispatcher) {
        try {
            body()
        } finally {
            clearViewModels()
        }
    }

    /** 清掉 ViewModel（触发 onCleared：取消永不结束的采样循环）。 */
    private fun clearViewModels() {
        stores.forEach { it.clear() }
        stores.clear()
    }

    @Test
    fun `首帧要等停顿窗口_窗口到了才抽一次且参数正确`() = wireTest {
        val env = newEnvironment()
        val vm = openPlayer(env)
        vm.beginSeekGesture()
        assertTrue("按下就先进入「生成中」", vm.seekPreview.value.loading)

        dragTo(vm, 78_000L)
        assertEquals(78_000L, vm.state.value.gestureSeekMs ?: -1L)
        assertTrue("拖动当刻不许抽帧（去抖窗口还没到）", env.previewCalls.isEmpty())

        advanceTimeBy(139L)
        settle()
        assertTrue("差 1 ms 也不许发", env.previewCalls.isEmpty())

        advanceTimeBy(1L)
        settle()
        assertEquals(1, env.previewCalls.size)
        assertEquals(PATH, env.previewCalls[0].first)
        assertEquals("发出去的是手指停下的位置", 78_000L, env.previewCalls[0].second)

        val preview = vm.seekPreview.value
        assertEquals(78_000L, preview.positionMs)
        assertEquals(78_000L / SeekPreviewPlan.BUCKET_MS, preview.bucket)
        assertNotNull("成功就要有图", preview.image)
        assertTrue("有图就不再转圈", !preview.loading)
    }

    @Test
    fun `同一个五秒桶里继续拖动不再发第二次请求`() = wireTest {
        val env = newEnvironment()
        val vm = openPlayer(env)
        vm.beginSeekGesture()
        dragTo(vm, 78_000L)
        advanceTimeBy(SeekPreviewPlan.SETTLE_MS)
        settle()
        assertEquals(1, env.previewCalls.size)

        // 78 s → 79.8 s 还是第 15 桶：:app 那边只是缓存命中，这里连问都不该问
        dragTo(vm, 79_800L)
        advanceTimeBy(SeekPreviewPlan.SETTLE_MS * 2)
        settle()
        assertEquals("同一桶不许重发", 1, env.previewCalls.size)
        assertEquals(15L, vm.seekPreview.value.bucket)
    }

    @Test
    fun `快速跨桶拖动只有一次在飞_完成后取最新那一桶`() = wireTest {
        val env = newEnvironment()
        val gate = CompletableDeferred<Unit>()
        env.previewGate = gate
        val vm = openPlayer(env)

        vm.beginSeekGesture()
        dragTo(vm, 78_000L)
        advanceTimeBy(SeekPreviewPlan.SETTLE_MS)
        settle()
        assertEquals(1, env.previewCalls.size)

        // 第 15 桶还在飞：手指继续掠过 17/19/21 桶，一次请求都不该再发（不排队、只记最新）
        dragTo(vm, 87_000L)
        advanceTimeBy(40L)
        settle()
        dragTo(vm, 96_000L)
        advanceTimeBy(40L)
        settle()
        dragTo(vm, 105_000L)
        advanceTimeBy(40L)
        settle()
        assertEquals("单飞：在飞期间不许再发", 1, env.previewCalls.size)

        // 在飞那次回来 ⇒ 只发最新的第 21 桶；中间扫过的 17/19 桶全丢掉
        gate.complete(Unit)
        settle()
        advanceTimeBy(SeekPreviewPlan.SETTLE_MS)
        settle()
        assertEquals(2, env.previewCalls.size)
        assertEquals(105_000L, env.previewCalls[1].second)
        assertEquals(21L, vm.seekPreview.value.bucket)
    }

    @Test
    fun `抽帧失败时不出图_同一桶停住后还能重试`() = wireTest {
        val env = newEnvironment()
        var fail = true
        env.previewBytes = { if (fail) null else ByteArray(4) { 9 } }
        val vm = openPlayer(env)

        vm.beginSeekGesture()
        dragTo(vm, 78_000L)
        advanceTimeBy(SeekPreviewPlan.SETTLE_MS)
        settle()
        assertEquals(1, env.previewCalls.size)
        assertNull("失败就是没图（HUD 显示「生成中…」）", vm.seekPreview.value.image)
        assertTrue("失败了也别一直转圈", !vm.seekPreview.value.loading)

        // 同一桶再停一次：失败不占位，Gate 会再放行一次
        fail = false
        dragTo(vm, 79_000L)
        advanceTimeBy(SeekPreviewPlan.SETTLE_MS)
        settle()
        assertEquals(2, env.previewCalls.size)
        assertNotNull("重试成功后要出图", vm.seekPreview.value.image)
    }

    @Test
    fun `抽帧抛异常也按失败处理_单飞释放且同桶能再试`() = wireTest {
        val env = newEnvironment()
        env.previewFails = IllegalStateException("模拟 MediaMetadataRetriever 抛异常")
        val vm = openPlayer(env)

        vm.beginSeekGesture()
        dragTo(vm, 78_000L)
        advanceTimeBy(SeekPreviewPlan.SETTLE_MS)
        settle()
        assertEquals(1, env.previewCalls.size)
        // 契约说 previewFrame 不抛异常，但真机上 MMR 什么都可能抛：这里必须兜成「没拿到」
        assertNull("异常等于没图，HUD 退回「生成中…」", vm.seekPreview.value.image)
        assertTrue("也不该一直停在加载态", !vm.seekPreview.value.loading)

        // 关键：异常路径也要回报 onResult(success=false)，否则 Gate 的单飞永远不释放，
        // 之后每次拖动都只会拿到 None（HUD 卡死在「生成中」）
        env.previewFails = null
        dragTo(vm, 79_000L)
        advanceTimeBy(SeekPreviewPlan.SETTLE_MS)
        settle()
        assertEquals("单飞已释放，同一桶能再发一次", 2, env.previewCalls.size)
        assertNotNull("这一次成功就要出图", vm.seekPreview.value.image)
    }

    @Test
    fun `拖回已取过的桶不重新请求_直接用缓存帧`() = wireTest {
        val env = newEnvironment()
        val first = ByteArray(4) { 1 }
        val second = ByteArray(4) { 2 }
        env.previewBytes = { positionMs -> if (positionMs < 90_000L) first else second }
        val vm = openPlayer(env)

        vm.beginSeekGesture()
        dragTo(vm, 78_000L)
        advanceTimeBy(SeekPreviewPlan.SETTLE_MS)
        settle()
        assertSame(first, vm.seekPreview.value.image)

        dragTo(vm, 100_000L)
        advanceTimeBy(SeekPreviewPlan.SETTLE_MS)
        settle()
        assertEquals(2, env.previewCalls.size)
        assertSame(second, vm.seekPreview.value.image)

        // 拖回第 15 桶：不抽帧，直接把刚才那帧换回去（"拖回来不该再转圈"）
        dragTo(vm, 78_500L)
        advanceTimeBy(SeekPreviewPlan.SETTLE_MS)
        settle()
        assertEquals("拖回已取过的桶不许再发请求", 2, env.previewCalls.size)
        assertSame(first, vm.seekPreview.value.image)
        assertEquals(15L, vm.seekPreview.value.bucket)
    }

    @Test
    fun `在飞的那一桶回来时手指已滑走_不许把旧图配到新位置上`() = wireTest {
        val env = newEnvironment()
        val gate = CompletableDeferred<Unit>()
        env.previewGate = gate
        val vm = openPlayer(env)

        vm.beginSeekGesture()
        dragTo(vm, 78_000L) // 第 15 桶
        advanceTimeBy(SeekPreviewPlan.SETTLE_MS)
        settle()
        assertEquals(1, env.previewCalls.size)

        // 手指已经滑到第 17 桶（只记在 Gate 的 pending 里，不再发请求）
        dragTo(vm, 87_000L)
        advanceTimeBy(40L)
        settle()

        // 放行第 15 桶的结果：它已经不是用户在看的画面了
        gate.complete(Unit)
        settle()
        assertNull("15 的图不许显示在写着 17 的 HUD 上", vm.seekPreview.value.image)
        assertEquals(
            "流的 bucket 还停在上一次真正显示的那一帧（手势起点 60 s 的第 12 桶）",
            12L,
            vm.seekPreview.value.bucket,
        )
        assertTrue("这段时间 HUD 该是加载态", vm.seekPreview.value.loading)

        // 第 17 桶抽回来才换图
        advanceTimeBy(SeekPreviewPlan.SETTLE_MS)
        settle()
        assertEquals(2, env.previewCalls.size)
        assertEquals(87_000L, env.previewCalls[1].second)
        assertEquals(17L, vm.seekPreview.value.bucket)
        assertNotNull(vm.seekPreview.value.image)
    }

    @Test
    fun `手势级缓存最多八帧_超出后最早的那桶要重新抽`() = wireTest {
        val env = newEnvironment()
        val vm = openPlayer(env)
        vm.beginSeekGesture()

        // 一路拖过 9 个桶（每桶停够去抖窗口）：第 1 个桶这时应已按上限被淘汰
        for (positionMs in 50_000L..90_000L step SeekPreviewPlan.BUCKET_MS) {
            dragTo(vm, positionMs)
            advanceTimeBy(SeekPreviewPlan.SETTLE_MS)
            settle()
        }
        assertEquals("九个桶各抽一次", 9, env.previewCalls.size)

        // 拖回最早那桶：缓存里已经没了 ⇒ 要重新抽（这正是"有上限"的表现）
        dragTo(vm, 50_000L)
        advanceTimeBy(SeekPreviewPlan.SETTLE_MS)
        settle()
        assertEquals("最早那桶已被淘汰，得重抽", 10, env.previewCalls.size)

        // 最近看过的桶仍然命中缓存：不再抽
        dragTo(vm, 90_000L)
        advanceTimeBy(SeekPreviewPlan.SETTLE_MS)
        settle()
        assertEquals("最近用过的桶不该重抽", 10, env.previewCalls.size)
    }

    @Test
    fun `松手后迟到的抽帧不改界面也不再发请求`() = wireTest {
        val env = newEnvironment()
        val gate = CompletableDeferred<Unit>()
        env.previewGate = gate
        val vm = openPlayer(env)

        vm.beginSeekGesture()
        dragTo(vm, 78_000L)
        advanceTimeBy(SeekPreviewPlan.SETTLE_MS)
        settle()
        assertEquals(1, env.previewCalls.size)

        vm.commitSeekGesture()
        // 松手之后那一帧才回来：HUD 都收掉了，不许把图写回去
        gate.complete(Unit)
        settle()

        assertNull("迟到的帧不许改界面", vm.seekPreview.value.image)
        assertEquals("更不许因此补发请求", 1, env.previewCalls.size)
    }

    @Test
    fun `换集清空预览_上一集的帧不许挂在新视频上`() = wireTest {
        val env = newEnvironment(extra = videoEntry("Movies/c.mp4"))
        val vm = openPlayer(env)
        vm.beginSeekGesture()
        dragTo(vm, 78_000L)
        advanceTimeBy(SeekPreviewPlan.SETTLE_MS)
        settle()
        assertNotNull(vm.seekPreview.value.image)

        vm.openEpisodeAt(1)
        settle()

        assertEquals("换集后桶号要归零", -1L, vm.seekPreview.value.bucket)
        assertNull("换集后不许留着上一集的帧", vm.seekPreview.value.image)
    }

    @Test
    fun `HUD 占位文案_没图给生成中_有图不占位`() {
        assertEquals("生成中…", SeekPreviewHud.placeholder(hasImage = false))
        assertNull(SeekPreviewHud.placeholder(hasImage = true))
    }

    // ------------------------------------------------------------------ 夹具

    private fun newEnvironment(extra: RemoteEntry? = null) =
        FakeVideoPlayerEnvironment(
            entries = mapOf(
                "Movies" to listOfNotNull(videoEntry(PATH), extra),
            ),
        )

    /**
     * 建一个已经起播的播放页：跑完 init 里的 load，再把内核的时长/位置摆到拖拽起点。
     *
     * 时序要注意：ViewModel 的 init 只 `launch`（StandardTestDispatcher 不立刻跑），
     * 所以必须先 [runCurrent] 让内核建出来，才能设置 [FakePlayerEngine.duration]。
     */
    private fun TestScope.openPlayer(env: FakeVideoPlayerEnvironment): VideoPlayerViewModel {
        val vm = VideoPlayerViewModel(
            environment = env,
            initialPath = PATH,
            io = dispatcher,
            exitScope = backgroundScope,
            // 虚拟时间既是 delay 的时钟，也是 Gate 的去抖时钟（真机上这两个都来自 uptime）
            nowMs = { testScheduler.currentTime },
        )
        val store = ViewModelStore()
        store.put("seek-preview-wire", vm)
        stores += store
        runCurrent()
        val engine = env.last ?: error("夹具前提：内核没建出来")
        engine.duration = DURATION
        engine.position = START
        tick(1)
        assertEquals("夹具前提：时长已经进状态", DURATION, vm.state.value.durationMs)
        return vm
    }

    /** 横滑到某个目标位置：把绝对位置换算成 `SeekGestureMath` 吃的位移比例。 */
    private fun dragTo(vm: VideoPlayerViewModel, targetMs: Long) {
        val current = vm.state.value
        val span = SeekGestureMath.spanFor(current.durationMs)
        vm.seekGestureBy((targetMs - current.gestureStartMs).toFloat() / span.toFloat())
    }

    private companion object {
        const val PATH = "Movies/b.mp4"
        const val DURATION = 600_000L
        const val START = 60_000L
    }
}
