package io.github.gua123.mediagate.feature.player.video

import androidx.lifecycle.ViewModelStore
import io.github.gua123.mediagate.media.engine.EngineKind
import io.github.gua123.mediagate.media.engine.EngineState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 音量恢复路径的真机回归（**2026-11-29**）：进播放页 / 换内核**只写 App 内增益**。
 *
 * 缺陷现场：恢复记忆值走的是「用户手势」那条入口（`setVolume` → `systemVolume.apply`），
 * 于是**一进播放页**就把系统媒体音量按记忆值写成最大档，静音也被解掉——实测被拉到 150/150。
 *
 * 期望（用户拍板）：恢复路径只动 App 内播放增益（VLC `player.volume` / Media3 `player.volume`
 * + LoudnessEnhancer），**绝不写系统媒体音量、绝不解静音**；系统音量只由右侧上下滑（用户手势）联动。
 *
 * 断言方式：假内核把两个入口分开记账（[FakePlayerEngine.gainOnlyCalls] /
 * [FakePlayerEngine.gainSystemCalls]）——恢复路径只能出现在前者，手势只能出现在后者。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VideoVolumeRestorePathTest {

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
     * 清掉 ViewModel（触发 onCleared：取消永不结束的采样循环）。
     *
     * **必须在 runTest 体里调**（不能只放 @After）：播放页有一个永不结束的 500 ms 采样循环，
     * runTest 收尾会推进虚拟时间直到没有排队任务——循环还活着就永远收不了尾。
     */
    private fun clearViewModels() {
        stores.forEach { it.clear() }
        stores.clear()
    }

    /** exitScope 要用 runTest 的 backgroundScope（onCleared 时最后一次写进度），所以挂在 [TestScope] 上。 */
    private fun TestScope.player(env: FakeVideoPlayerEnvironment): VideoPlayerViewModel {
        val vm = VideoPlayerViewModel(
            environment = env,
            initialPath = "Movies/b.mp4",
            io = dispatcher,
            exitScope = backgroundScope,
        )
        val store = ViewModelStore()
        store.put("player-video", vm)
        stores += store
        return vm
    }

    private fun environment(playerVolume: Float = 1f): FakeVideoPlayerEnvironment =
        FakeVideoPlayerEnvironment(
            entries = mapOf("Movies" to listOf(videoEntry("Movies/b.mp4"))),
            preferences = FakeVideoPreferences(playerVolume = playerVolume),
        )

    @Test
    fun 进播放页恢复记忆音量时只写增益不碰系统音量() = runTest(dispatcher) {
        try {
            val env = environment(playerVolume = 1.5f)
            val vm = player(env)
            runCurrent()

            val engine = env.last!!
            assertEquals("恢复记忆值只能走 applyGainOnly", listOf(1.5f), engine.gainOnlyCalls)
            assertTrue(
                "进播放页绝不走联动系统音量的手势入口（那会把系统音量拉到记忆值对应的档位）：" +
                    engine.gainSystemCalls,
                engine.gainSystemCalls.isEmpty(),
            )
            assertEquals("界面上的音量仍是记住的值", 1.5f, vm.state.value.volume, 1e-6f)
        } finally {
            clearViewModels()
        }
    }

    @Test
    fun 换内核恢复现场时同样只写增益() = runTest(dispatcher) {
        try {
            val env = environment(playerVolume = 1.5f)
            val vm = player(env)
            runCurrent()
            val vlc = env.last!!
            assertEquals(listOf(1.5f), vlc.gainOnlyCalls)

            // LibVLC 出错 → 一键降级换到 Media3（唯一还能真正换内核的入口）
            vlc.state.value = EngineState.Error("解码失败")
            runCurrent()
            vm.fallbackFromFailure()
            runCurrent()

            assertEquals("确实换了内核", listOf(EngineKind.VLC, EngineKind.MEDIA3), env.createCalls)
            val media3 = env.last!!
            assertEquals("新内核同样按记忆值恢复增益", listOf(1.5f), media3.gainOnlyCalls)
            assertTrue(
                "换内核恢复现场也不能写系统媒体音量：" + media3.gainSystemCalls,
                media3.gainSystemCalls.isEmpty(),
            )
        } finally {
            clearViewModels()
        }
    }

    @Test
    fun 用户手势调音量才联动系统音量() = runTest(dispatcher) {
        try {
            val env = environment()
            val vm = player(env)
            runCurrent()
            val engine = env.last!!
            assertEquals("进播放页那次是恢复路径", listOf(1f), engine.gainOnlyCalls)

            vm.beginVerticalGesture(PlayerGestureZone.VOLUME)
            vm.updateVerticalGesture(0.6f)

            assertEquals("手势路径才联动系统媒体音量", listOf(0.6f), engine.gainSystemCalls)
            assertEquals("手势不该借道只写增益的恢复入口", listOf(1f), engine.gainOnlyCalls)
            assertEquals(0.6f, vm.state.value.volume, 1e-6f)
            assertEquals(0.6f, engine.volume, 1e-6f)

            vm.commitVerticalGesture()
            runCurrent()
            assertEquals("松手才落盘", listOf(0.6f), env.preferences.volumeWrites)
        } finally {
            clearViewModels()
        }
    }
}
