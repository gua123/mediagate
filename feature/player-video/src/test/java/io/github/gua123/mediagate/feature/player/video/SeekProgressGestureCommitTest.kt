package io.github.gua123.mediagate.feature.player.video

import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * 真实 ViewModel 上的现场回归（**2026-11-28**）：横滑快进 20 秒后松手。
 *
 * 假内核把 `seekTo` 设成"不立刻搬位置"（[FakePlayerEngine.seekMovesPosition] = false），
 * 复现 LibVLC 的行为：setTime 异步、seek 之后采到的仍是旧位置。断言进度条**不回滚**。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SeekProgressGestureCommitTest {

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

    /** 清掉 ViewModel（触发 onCleared：取消永不结束的采样循环，否则 runTest 收尾会一直推进虚拟时间）。 */
    private fun clearViewModels() {
        stores.forEach { it.clear() }
        stores.clear()
    }

    @Test
    fun 横滑快进二十秒_内核还报旧位置时进度条也不回滚() = runTest(dispatcher) {
        val env = FakeVideoPlayerEnvironment(
            entries = mapOf("Movies" to listOf(videoEntry("Movies/b.mp4"))),
        )
        val vm = VideoPlayerViewModel(
            environment = env,
            initialPath = "Movies/b.mp4",
            io = dispatcher,
            exitScope = backgroundScope,
        )
        val store = ViewModelStore()
        store.put("player-video", vm)
        stores += store
        try {
            runCurrent()
            val engine = env.last!!
            // 模拟真机：LibVLC 的 setTime 是异步的，seekTo 之后位置不会立刻变
            engine.seekMovesPosition = false
            engine.duration = 600_000L
            engine.position = 100_000L
            tick(1)
            assertEquals(100_000L, vm.state.value.positionMs)

            vm.beginSeekGesture()
            vm.seekGestureBy(1f / 9f) // 整屏宽 3 分钟 ⇒ 1/9 屏 = 快进 20 秒
            assertEquals("HUD 目标应是快进 20 秒", 120_000L, vm.state.value.gestureSeekMs ?: -1L)

            vm.commitSeekGesture()

            assertEquals("松手当刻进度条就要停在落点上", 120_000L, vm.state.value.positionMs)
            assertEquals(listOf(120_000L), engine.seekCalls)
            assertEquals("守卫已武装", 120_000L, vm.state.value.seekTargetMs ?: -1L)

            // 内核还没走：采样报的是旧位置
            tick(1)
            assertEquals("旧采样不许让进度条回滚", 120_000L, vm.state.value.positionMs)

            // 内核追上来（关键帧对齐，略小于落点）⇒ 守卫解除，之后照常跟随
            engine.position = 119_200L
            tick(1)
            assertEquals(119_200L, vm.state.value.positionMs)
            assertNull(vm.state.value.seekTargetMs)

            engine.position = 119_700L
            tick(1)
            assertEquals(119_700L, vm.state.value.positionMs)
        } finally {
            clearViewModels()
        }
    }
}