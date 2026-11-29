package io.github.gua123.mediagate.feature.player.video

import android.view.View
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import io.github.gua123.mediagate.core.common.AppLog
import io.github.gua123.mediagate.core.common.Breadcrumbs
import io.github.gua123.mediagate.core.common.redactForLog
import io.github.gua123.mediagate.core.common.redactPath
import io.github.gua123.mediagate.media.engine.DecoderMode
import io.github.gua123.mediagate.media.engine.EngineCatalog
import io.github.gua123.mediagate.media.engine.EngineKind
import io.github.gua123.mediagate.media.engine.EngineSelection
import io.github.gua123.mediagate.media.engine.EngineState
import io.github.gua123.mediagate.media.engine.MediaSourceRef
import io.github.gua123.mediagate.media.engine.PlayerEngine
import io.github.gua123.mediagate.media.engine.SwitchReason
import io.github.gua123.mediagate.media.playback.PlaybackProgress
import kotlin.random.Random

/** 日志 TAG。 */
private const val TAG = "player-video"

/**
 * 视频播放页的 ViewModel（R4 拖拽 / R9 多内核 / R10 硬软解 / R18 断点续播）。
 *
 * 职责边界：
 * - **造/换内核**交给宿主（[VideoPlayerEnvironment.createEngine]）：Media3 的数据源、LibVLC 的回环代理
 *   与视频输出视图都在 :app 侧，本模块只持有 [PlayerEngine] 抽象；
 * - **状态**：内核状态机（StateFlow）由 [observe] 收敛成 [VideoPlayerUiState]，位置/时长/缓冲由
 *   [startTicker] 定时采样（Media3 与 LibVLC 都没有统一的进度回调，轮询是两个内核都成立的做法）；
 * - **切换**（R9/R10）：读现场 → [VideoEngineSwitch.planFor] 出计划 → 释放旧内核 → 建新内核 →
 *   按计划恢复；切换期间状态为 [VideoPlayerUiState.switching]（页面显示「正在切换解码器…」）；
 * - **降级**（plan 4.6）：内核报 [EngineState.Error] 时给出「一键切 LibVLC 续播」
 *   （[fallbackFromFailure]，判定与 PlayerEngineSwitcher 同一份纯逻辑，位置用 UI 观测值兜底）；
 * - **断点续播**（R18）：进入时读一次、播放中每 5 秒写一次、暂停补写一次、[onCleared] 再写一次；
 * - **拖拽**（R4）：拖拽中不被进度回调覆盖（[VideoPlayerEvent.SeekChanged]），松手才 seek 内核；
 *
 * 线程约定：所有内核调用都发生在 viewModelScope（主线程）上；读偏好、列目录、读写断点走 [io]。
 *
 * @param environment 宿主能力（:app 实现）。
 * @param initialPath 进入时要播的视频路径（来自路由参数）。
 * @param io 列目录 / 断点读写 / 偏好写入所在的调度器；单测注入测试调度器。
 * @param tickMs 进度采样间隔（毫秒）；单测用虚拟时间推进。
 * @param exitScope onCleared 时最后一次写进度用的作用域（此时 viewModelScope 已被取消）。
 * @param nowMs 单调时钟（毫秒），拖拽预览的去抖/单飞判据吃它。**不能用 SystemClock**：
 *   纯 JVM 单测里 android.* 是返回 0 的桩（build.gradle 里 isReturnDefaultValues = true），
 *   时钟永远不动 ⇒ 「停顿 140 ms」这个窗口永远等不到，HUD 就永远不出图。单测注入测试调度器的虚拟时间。
 */
class VideoPlayerViewModel(
    private val environment: VideoPlayerEnvironment,
    private val initialPath: String,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val tickMs: Long = TICK_MS,
    private val exitScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) : ViewModel() {

    // 诊断标记：上次切 LibVLC 把进程带走过 → 界面在再切之前先解释一句（2026-10-03 真机）
    private val _state = MutableStateFlow(
        VideoPlayerUiState(
            vlcSuspectCrash = environment.vlcPreviouslyCrashed,
            vlcUsable = environment.vlcUsable,
            engineUsable = environment.engineUsable,
            engineProbeReason = environment.engineProbeReason,
            // 极简模式是持久化偏好：进页面就按上次的选择显示
            simpleMode = environment.preferences.simpleMode,
            // 记住的音量/亮度（2026-10-03 用户要求）：进入播放页就按上次的值来
            volume = PlayerEngine.sanitizeVolume(environment.preferences.playerVolume),
            brightness = environment.preferences.screenBrightness,
            loopMode = environment.preferences.loopMode,
            pipAutoEnter = environment.preferences.pipAutoEnterEnabled,
            controlsHideSeconds = ControlsAutoHide.normalizeSeconds(environment.preferences.controlsHideSecondsValue),
        ),
    )

    /** 页面唯一状态源（StateFlow，见 plan 第 3 章）。 */
    val state: StateFlow<VideoPlayerUiState> = _state.asStateFlow()

    private val _videoOutput = MutableStateFlow<View?>(null)

    /**
     * 当前内核的视频输出视图：ExoPlayer 是它自己懒建的 PlayerView，LibVLC 是官方 VLCVideoLayout。
     *
     * 单独一条流而不是塞进 [VideoPlayerUiState]：View 不是纯数据，放进去会让状态归约没法纯 JVM 测。
     */
    val videoOutput: StateFlow<View?> = _videoOutput.asStateFlow()

    private val _seekPreview = MutableStateFlow(SeekPreviewUi())

    /**
     * 横滑拖拽时的预览帧（HUD 里的那张缩略图）。
     *
     * 与 [state] 分开的理由见 [SeekPreviewUi]：图片字节进不了纯数据的归约层。
     */
    val seekPreview: StateFlow<SeekPreviewUi> = _seekPreview.asStateFlow()

    /**
     * 「什么时候该抽这一帧」的状态机（去抖 / 单飞 / 同桶不重发）。
     *
     * 放在这里而不是状态里：它要记住"在飞的是哪一桶""这一桶最早什么时候被选中"，
     * 这些是过程量，摊平成不可变状态反而会丢。
     */
    private var seekGate = SeekPreviewGate()

    /** 「停顿到点后再问一次」的协程。**只取消它**：在飞的那次抽帧另算，回来还能用。 */
    private var seekWaitJob: Job? = null

    /** 正在抽帧的协程（单飞：同一时刻只有一个）。 */
    private var seekFetchJob: Job? = null

    /**
     * 本次手势里已经取到的帧，按**时间桶**存（最多 8 条，按访问顺序淘汰）。
     *
     * 为什么不省掉这一层、直接靠 :app 的 32 条 LRU：那边命中也要走一次 suspend 调用
     * （本地要 hop 到 IO，远端还要过网），而「拖回刚才看过的位置」应该在手指还没抬起来时就把图换回去。
     * 这里存的是纯内存引用，拖回去立刻能画。上限 8 = 手指大致会来回的那几段，再多交给 :app。
     */
    private val seekFrames = object : LinkedHashMap<Long, ByteArray>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean =
            size > SEEK_FRAME_CACHE_MAX
    }

    private var engine: PlayerEngine? = null

    /**
     * 已经为哪些文件触发过"播完自动续播"（防止同一集被重复触发：采样每 500 ms 一次，
     * 而 Ended 状态会持续若干次采样）。
     */
    private val advancedEpisodes = mutableSetOf<String>()

    /** 当前播放源（断点续播的 key 与换集都要它）。 */
    private var source: MediaSourceRef? = null

    /** 回环代理是否可用（决定能不能切 LibVLC / 能不能给降级动作），进页面时读一次。 */
    private var proxyAvailable: Boolean = false

    private var loadJob: Job? = null
    private var engineJob: Job? = null

    private var tickJob: Job? = null
    private var switchJob: Job? = null
    private var blackoutJob: Job? = null
    private var resumeJob: Job? = null
    private var repairJob: Job? = null
    private var tsIndexJob: Job? = null

    private var hostJob: Job? = null
    private var msSinceSave: Long = 0L
    private var wasPlaying: Boolean = false

    /**
     * 「自研引擎播不了 → 自动换回 Media3」本轮打开是否已经做过。
     *
     * 只做一次：换回 Media3 之后再出错就是别的问题了（数据层、文件本身），
     * 反复自动切换只会让用户看到画面来回跳。
     */
    private var autoFallbackDone: Boolean = false

    /** 本次打开是否已经上报过播放指标（一个文件只报一次，避免刷屏）。 */
    private var metricsReported: Boolean = false
    private var endedSaved: Boolean = false

    init {
        environment.setPlayerVisible(true)
        attachHosts()
        load(initialPath)
    }

    // ------------------------------------------------------------------ 宿主能力（R13 画中画 / R18 会话 / R19 让路）

    /**
     * 接上宿主能力（**R13** 画中画 + **R18** 视频会话 + **R19** 播放让路）。
     *
     * 只做三件事，全部是"把页面的状态翻译成宿主要的形式"：
     * 1. 注册 PIP 动作落点（PIP 里的播放/暂停、±10 秒点击会回调 [onPipAction]）；
     * 2. 状态一变就更新 PIP 动作按钮与"按 Home 自动进 PIP"开关（[VideoPipMath] 的纯判定）；
     * 3. 把"正在前台播放"上报给宿主——R19 的 ASR 让路闸门就吃这个信号，
     *    口径是 **READY + 在播 + 没播完**（暂停/加载中/播完/失败都不算，识别任务该跑就跑）。
     */
    private fun attachHosts() {
        environment.pip.setActionSink(VideoPipActionSink(::onPipAction))
        // 通知栏/锁屏的上一集/下一集（2026-10-03 用户要求）：复用页面自己的队列逻辑
        environment.playback.setSessionActionSink(
            object : VideoSessionActionSink {
                override fun onPrevious() = previous()
                override fun onNext() = next()
            },
        )
        hostJob = viewModelScope.launch {
            state.collect { snapshot ->
                environment.pip.updateActions(VideoPipMath.showsPauseAction(snapshot))
                // 用户开关（设置 → 播放）与"当前状态允许吗"两个条件都要满足
                environment.pip.setAutoEnterEnabled(
                    _state.value.pipAutoEnter && VideoPipMath.autoEnterEnabled(snapshot),
                )
                environment.playback.setActive(isPlaybackActive(snapshot))
            }
        }
    }

    /** R19 让路口径：真的在播才算"占用前台播放"（暂停/失败/播完都让开）。 */
    private fun isPlaybackActive(snapshot: VideoPlayerUiState): Boolean =
        snapshot.playing && snapshot.status == VideoPlayerStatus.READY && !snapshot.ended

    /**
     * PIP 内的动作（**R13**）：播放/暂停 + 快退/快进 10 秒。
     *
     * 由宿主的 PIP 动作按钮（Android 13+ 的 RemoteAction）回调进来，最终驱动**当前内核**。
     */
    fun onPipAction(action: VideoPipAction) {
        when (action) {
            VideoPipAction.TOGGLE_PLAY_PAUSE -> togglePlayPause()
            VideoPipAction.REWIND_10S -> seekBy(-VideoPipMath.SEEK_STEP_MS)
            VideoPipAction.FORWARD_10S -> seekBy(VideoPipMath.SEEK_STEP_MS)
        }
    }

    /**
     * 相对跳转（**R13** PIP 内的 ±10 秒）。
     *
     * 位置以**内核现场**为准（UI 采样值最多滞后 500 ms，快退 10 秒这种小步长会明显不准），
     * 越界由 [VideoPipMath.seekTarget] 钳在 0..时长。
     */
    fun seekBy(deltaMs: Long) {
        val target = engine ?: return
        val next = VideoPipMath.seekTarget(target.positionMs(), deltaMs, target.durationMs())
        target.seekTo(next)
        // 跳到哪儿就从哪儿重新计 5 秒落盘（R18）
        msSinceSave = 0L
        _state.update { it.reduce(VideoPlayerEvent.SeekedTo(next)) }
    }

    /**
     * 把当前视频会话交给宿主（**R18**：通知栏 / 锁屏 / 蓝牙要看它）。
     *
     * ⚠️ **会话是附属能力，连不上不算播放失败**（2026-10-15 真机事故）：清单里视频服务少了 Media3 的
     * 会话 action ⇒ SessionToken 解析抛 IllegalArgumentException ⇒ 起播那条路把异常吞了（只是通知栏一直
     * 连不上），而换内核那条路没吞 ⇒ **自研引擎直接被判成「播不了」并自动回退 Media3**，用户根本切不过去。
     * 现在把兜底收在这一个函数里：所有调用点（起播 / 换集 / 换内核）都安全，将来新增调用点也自动安全；
     * 失败只记日志 + 面包屑（诊断卡能看到），不影响播放。
     */
    private fun bindSession(engine: PlayerEngine, ref: MediaSourceRef, view: View?) {
        runCatching {
            environment.playback.bindSession(
                VideoSession(
                    engine = engine,
                    // 展示名与播放页标题同口径（title 为空时回落到路径末段）
                    title = ref.title?.takeIf { it.isNotBlank() } ?: VideoPlayerMath.fileNameOf(ref.path),
                    backendId = ref.backendId,
                    path = ref.path,
                    videoView = view,
                    // 通知栏/锁屏按的暂停是"用户意图"：记下来，回前台别把它当成"被系统停掉"又续播
                    onSessionPause = { pausedFromSession = true },
                ),
            )
        }.onFailure { error ->
            AppLog.w(TAG, "绑定播放会话失败（通知栏/锁屏控制可能不可用）", error)
            // 2026-11-18 日志脱敏：会话失败的原因里可能带地址；面包屑会落盘并抄进崩溃报告，按自由文本过一遍
            runCatching { Breadcrumbs.mark("绑定播放会话失败：" + redactForLog(error.message ?: error::class.java.simpleName)) }
        }
    }

    /** 收掉视频会话（离开播放页 / 退出）；同样不让它影响播放与页面退出。 */
    private fun unbindSession() {
        runCatching { environment.playback.bindSession(null) }
            .onFailure { AppLog.w(TAG, "收起播放会话失败", it) }
    }

    // ------------------------------------------------------------------ 页面动作

    /** 是否真的经历过一次后台（避免播放页首次 ON_RESUME 就 detach/attach 打断起播）。 */
    private var hostPaused = false

    /** 进后台那一刻内核是否在播（回前台续播的唯一依据之一）。 */
    private var playingBeforeBackground = false

    /** 后台期间用户是否在通知栏 / 锁屏上按过暂停（按过就不替他续播）。 */
    private var pausedFromSession = false

    fun onHostPause() {
        hostPaused = true
        // 记下"进后台那一刻在不在播"：回前台时内核若被系统停掉，靠它决定要不要续播
        playingBeforeBackground = engine?.isPlaying == true
        pausedFromSession = false
    }

    /**
     * 用户**主动退出播放页**（返回键 / 左上角关闭）：停播并释放内核。
     *
     * 与 [onHostPause] 的分工（2026-11-18 用户要求）：
     * - 返回 / 左上角退出 → **停止播放**，不留后台会话；
     * - 按 HOME 回桌面、锁屏 → 走 ON_PAUSE，**保持后台播放**（那是用户要的后台行为）。
     */
    fun stop() {
        // 必须先取消所有可能持有引擎引用的协程，再释放引擎（2026-11-18 真机崩溃实测）。
        // 引擎释放后，resumeJob 里的 while (!target.isPlaying) 与 target.seekTo() 仍在跑，
        // 会抛 IllegalStateException: can not get VLCObject instance（native use-after-release），
        // 主线程直接被杀，表现为弹回桌面。
        resumeJob?.cancel()
        repairJob?.cancel()
        tickJob?.cancel()
        blackoutJob?.cancel()
        tsIndexJob?.cancel()
        loadJob?.cancel()
        engineJob?.cancel()
        switchJob?.cancel()
        hostJob?.cancel()
        resetSeekPreview()
        releaseEngine()
        _state.value = _state.value.copy(playing = false)
        environment.setPlayerVisible(false)
        environment.playback.setActive(false)
    }

    /** Activity 回前台：只有真正从后台回来才重新挂载 VLC 输出。 */
    fun onHostResume() {
        if (!hostPaused) return
        hostPaused = false
        val current = engine ?: return
        current.recoverVideoOutput()
        // 2026-11-20：锁屏期间内核可能被系统停掉（surface 销毁 / 网络抖动），这时界面采样值
        // 也已经是"暂停"了，用 [_state.playing] 作判据就永远不会续播。改为按**进后台前在播** +
        // **后台期间用户没按过暂停**来判（用户自己暂停过就尊重他）。
        val resume = !current.isPlaying && !pausedFromSession && playingBeforeBackground
        playingBeforeBackground = false
        pausedFromSession = false
        if (resume) current.play()
    }

    /** 失败后重试（释放现有内核，按当前路径重新来一遍）。 */
    fun retry() {
        reload(_state.value.path.ifEmpty { initialPath })
    }

    /** 播放 / 暂停；已经播完时先回到开头再播。 */
    fun togglePlayPause() {
        val target = engine ?: return
        if (target.isPlaying) {
            target.pause()
        } else {
            if (_state.value.ended) target.seekTo(0L)
            target.play()
        }
        sampleNow()
    }

    /** 倍速轮转：0.5 → 1 → 1.5 → 2 → 0.5。内核不支持倍速时（自研引擎）直接不动。 */
    fun cycleSpeed() {
        if (!_state.value.canChangeSpeed) return
        val next = VideoPlayerMath.nextSpeed(_state.value.speed)
        engine?.setSpeed(next)
        _state.update { it.reduce(VideoPlayerEvent.SpeedChanged(next)) }
    }

    /** 缩放档位轮转（适应屏幕 → 裁切填充 → 拉伸铺满 → 原始尺寸）。 */
    fun cycleResizeMode() {
        val next = VideoPlayerMath.nextResizeMode(_state.value.resizeMode)
        engine?.setResizeMode(next)
        _state.update { it.reduce(VideoPlayerEvent.ResizeModeChanged(next)) }
    }

    /**
     * 重新测一次 LibVLC 能不能跑（**2026-10-03 用户建议**：启动时就测，不能跑就不让切）。
     *
     * 探针跑在**独立进程**里，所以测的时候不会把 App 弄崩；这里轮询几次把结论反映到界面
     * （成功/失败都会很快有值，最长等 [VLC_RETEST_TIMEOUT_MS]）。
     */
    fun retestVlc() = runVlcProbe(switchWhenUsable = false)

    /**
     * 重测一次**自研引擎**（提示对话框里的「重新测试」）。
     *
     * 与 LibVLC 那套完全同源：探针在独立进程 `:engineprobe` 里跑（FFmpeg 解码器初始化 + AAudio 开流），
     * 主进程只轮询结论，所以**测的时候不会把 App 弄崩**。
     */
    fun retestEngine() = runEngineProbe(switchWhenUsable = false)

    /** 关掉「自研引擎播不了、已自动换回 Media3」那条提示。 */
    fun clearEngineFallbackNotice() {
        _state.update { it.reduce(VideoPlayerEvent.EngineFallbackNoticeCleared) }
    }

    /** 先测自研引擎、通过就切过去（与 [probeThenSwitch] 同一套体验）。 */
    fun probeEngineThenSwitch() = runEngineProbe(switchWhenUsable = true)

    private fun runEngineProbe(switchWhenUsable: Boolean) {
        if (_state.value.engineProbeRunning) return
        _state.update {
            it.reduce(VideoPlayerEvent.EngineProbeChanged(running = true, usable = null, message = null))
        }
        viewModelScope.launch {
            environment.retestEngine()
            val deadline = System.currentTimeMillis() + ENGINE_RETEST_TIMEOUT_MS
            var usable: Boolean? = environment.engineUsable
            while (usable == null && System.currentTimeMillis() < deadline) {
                delay(VLC_RETEST_POLL_MS)
                usable = environment.engineUsable
            }
            val message = when (usable) {
                true -> "测试通过：本机可以运行自研引擎"
                false -> environment.engineProbeReason ?: "测试失败：自研引擎在本机起不来（已阻止切换）"
                null -> "这次没得到结论（探针进程可能被系统回收了），可以稍后再试"
            }
            _state.update {
                it.reduce(VideoPlayerEvent.EngineProbeChanged(running = false, usable = usable, message = message))
            }
            if (usable == true && switchWhenUsable) switchEngine()
        }
    }

    /**
     * **先测试再切换**（2026-10-03 用户反馈「我没找到测试内核的地方」）。
     *
     * 用户点内核要切 LibVLC 时，弹窗里给的主按钮就是它：探针跑通 → 立刻切过去；
     * 探针被带走 → **拒绝切换**并把原因写在弹窗上（用户原话：「不能运行此内核，就别让切，并给出提示」）。
     */
    fun probeThenSwitch() = runVlcProbe(switchWhenUsable = true)

    /**
     * 跑一次 LibVLC 探针（独立进程，绝不会把主进程带走），把过程与结论写进界面状态。
     *
     * @param switchWhenUsable 测试通过时是否顺手切过去。
     */
    private fun runVlcProbe(switchWhenUsable: Boolean) {
        if (_state.value.vlcProbeRunning) return
        _state.update {
            it.reduce(VideoPlayerEvent.VlcProbeChanged(running = true, usable = null, message = null))
        }
        viewModelScope.launch {
            environment.retestVlc()
            val deadline = System.currentTimeMillis() + VLC_RETEST_TIMEOUT_MS
            var usable: Boolean? = environment.vlcUsable
            while (usable == null && System.currentTimeMillis() < deadline) {
                delay(VLC_RETEST_POLL_MS)
                usable = environment.vlcUsable
            }
            val message = when (usable) {
                true -> "测试通过：本机可以运行 LibVLC 内核"
                false -> "测试失败：LibVLC 内核在本机起不来（已阻止切换）"
                null -> "这次没得到结论（探针进程可能被系统回收了），可以稍后再试"
            }
            _state.update {
                it.reduce(VideoPlayerEvent.VlcProbeChanged(running = false, usable = usable, message = message))
            }
            if (usable == true && switchWhenUsable) switchEngine()
        }
    }

    // ------------------------------------------------------------------ 极简模式与横滑调进度（2026-10-03 用户要求）

    /** 切极简模式（记住选择）。 */
    /**
     * **竖直手势**（2026-10-03 用户要求）：左区调亮度、右区调音量。
     *
     * 界面负责换算（[PlayerGestureMath]），这里只做三件事：夹值 → 应用 → 拖动结束时记住。
     */
    fun beginVerticalGesture(zone: PlayerGestureZone) {
        _state.update { it.copy(verticalZone = zone, verticalValue = if (zone == PlayerGestureZone.VOLUME) it.volume else it.brightness) }
    }

    /** 拖动过程中实时更新（亮度直接作用于窗口，音量直接作用于内核）。 */
    fun updateVerticalGesture(value: Float) {
        val zone = _state.value.verticalZone ?: return
        when (zone) {
            PlayerGestureZone.VOLUME -> {
                val v = PlayerEngine.sanitizeVolume(value)
                _state.update { it.copy(volume = v, verticalValue = v) }
                // 用户手势：App 音量联动系统媒体音量（只有这条路径能写系统音量）
                engine?.applyGainAndSystemVolume(v)
            }

            PlayerGestureZone.BRIGHTNESS -> {
                val b = value.coerceIn(0.01f, 1f)
                _state.update { it.copy(brightness = b, verticalValue = b) }
            }

            PlayerGestureZone.SEEK -> Unit
        }
    }

    /** 松手：收 HUD，并把这次的值记住（下次播放沿用）。 */
    fun commitVerticalGesture() {
        val snapshot = _state.value
        val zone = snapshot.verticalZone ?: return
        _state.update { it.copy(verticalZone = null) }
        viewModelScope.launch {
            runCatching {
                when (zone) {
                    PlayerGestureZone.VOLUME -> environment.preferences.setPlayerVolume(snapshot.volume)
                    PlayerGestureZone.BRIGHTNESS -> environment.preferences.setScreenBrightness(snapshot.brightness)
                    PlayerGestureZone.SEEK -> Unit
                }
            }
        }
    }

    /**
     * 把记住的音量恢复成内核的**播放增益**（**建/换内核成功之后**调一次，否则新内核又回到 100%）。
     *
     * **只恢复 App 内增益**（[PlayerEngine.applyGainOnly]）：进播放页/换内核绝不写系统媒体音量、
     * 也绝不解静音。2026-11-29 真机缺陷就是这条路径借用了手势入口——一进播放页就把系统音量
     * 拉到记忆值对应的档位（实测 150/150）。系统音量只由用户手势（[updateVerticalGesture] →
     * [PlayerEngine.applyGainAndSystemVolume]）改。
     *
     * 调用点只有两处：[open] 与 [performSwitch] 里 `engine = created` 之后——不能挂在 init/attachHosts 上，
     * 那条路径上 [engine] 还是 null，等于空转（2026-11-25 修）。
     */
    private fun applyVolumeToEngine() {
        val v = _state.value.volume
        runCatching { engine?.applyGainOnly(v) }
    }

    /**
     * 点一下循环按钮：不循环 → 文件夹循环 → 单曲循环 → 随机播放 → 不循环（**2026-10-03 用户要求**）。
     */
    fun cycleLoopMode() {
        val next = _state.value.loopMode.next()
        _state.update { it.copy(loopMode = next) }
        viewModelScope.launch { runCatching { environment.preferences.setLoopMode(next) } }
    }

    /**
     * 播完之后按当前循环方式续播（用户原话：「没有此文件夹循环、单曲循环、随机播放」）。
     *
     * 判定是纯函数 [VideoLoopDecision]，这里只负责把它落到"播哪一个"。
     */
    private fun autoAdvanceOnEnded() {
        val snapshot = _state.value
        if (!snapshot.ended) return
        if (advancedEpisodes.contains(snapshot.path)) return
        val decision = VideoLoopDecision.onEnded(
            mode = snapshot.loopMode,
            currentIndex = snapshot.siblingIndex,
            size = snapshot.siblingPaths.size,
            randomPick = Random.nextInt(),
        ) ?: return
        advancedEpisodes += snapshot.path
        when (decision) {
            VideoLoopDecision.REPLAY -> replayCurrent()
            else -> openEpisode(decision)
        }
    }

    /** 单曲循环：回到开头接着播。 */
    private fun replayCurrent() {
        val target = engine ?: return
        runCatching {
            target.seekTo(0L)
            target.play()
            _state.update { it.copy(ended = false) }
        }
    }

    fun toggleSimpleMode() {
        val on = !_state.value.simpleMode
        _state.update { it.reduce(VideoPlayerEvent.SimpleModeChanged(on)) }
        viewModelScope.launch { runCatching { environment.preferences.setSimpleMode(on) } }
    }

    /**
     * 横滑调进度：按下（记起点）。
     *
     * **不弹控制层**——用户明确要求「不弹出控制也能左右滑动调整进度条」，所以这条路径只更新 HUD，
     * 不碰 [VideoPlayerUiState.dragging] 那个给进度条用的状态。
     */
    fun beginSeekGesture() {
        val current = _state.value
        if (current.durationMs <= 0L) return
        // 新一次手势从头判定：Gate 的「同桶不重发」是**跨手势要重置**的，
        // 否则在同一个位置第二次按下就永远拿不到帧（:app 那边只是内存命中，重问一次几乎零成本）
        seekGate.beginGesture()
        seekFrames.clear()
        seekWaitJob?.cancel()
        _seekPreview.value = SeekPreviewUi(
            positionMs = current.positionMs,
            bucket = SeekPreviewPlan.bucketOf(current.positionMs),
            image = null,
            loading = true,
        )
        _state.update { it.reduce(VideoPlayerEvent.GestureSeekStarted(current.positionMs)) }
    }

    /**
     * 横滑调进度：位移（[dxFraction] = 横向位移 ÷ 画面宽度，右为正）。
     *
     * 目标位置由 [SeekGestureMath] 换算（纯函数，单测覆盖）。松手时才真的 seek。
     */
    fun seekGestureBy(dxFraction: Float) {
        val current = _state.value
        if (current.gestureSeekMs == null) return
        val target = SeekGestureMath.targetMs(current.gestureStartMs, dxFraction, current.durationMs)
        _state.update { it.reduce(VideoPlayerEvent.GestureSeekMoved(target)) }
        // 先落状态再问 Gate：发出去的 position 与 HUD 上的字同源（都来自 state.gestureSeekMs），
        // 不会出现「字已经跳到 17 桶、请求还按 15 桶发」的错位。
        // 图那一侧另算：在飞期间回来的旧桶帧由 isStillWanted 挡在流外，不上屏
        askPreview(_state.value.gestureSeekMs ?: target)
    }

    /** 横滑调进度：松手（提交给内核）。想作废就调 [cancelSeekGesture]。 */
    fun commitSeekGesture() {
        val target = _state.value.gestureSeekMs ?: return
        // 手指抬了：不再补最后一帧（HUD 已经收掉）。**在飞的那次不取消**——抽帧幂等，
        // 回来还能给下一次手势用（与 0.1.42 的历史实现一致，也免得白烧一次解码）
        seekWaitJob?.cancel()
        seekGate.endGesture()
        // **2026-11-28**：落点先写进状态（SeekedTo 同时武装 seek 落点守卫）——HUD 收掉当刻进度条
        // 就要停在用户划到的位置；紧接着的 sampleNow 与 500 ms 的 ticker 采到的还可能全是内核旧值
        // （LibVLC 的 setTime 异步），守卫会按住它们，否则就是用户报的「快进 20 秒后进度条回滚」。
        _state.update {
            it.reduce(VideoPlayerEvent.GestureSeekEnded).reduce(VideoPlayerEvent.SeekedTo(target))
        }
        engine?.seekTo(target)
        msSinceSave = 0L
        sampleNow()
        prefetchSeek(target)
    }

    /** 横滑调进度：作废（回原处，不动内核）。 */
    fun cancelSeekGesture() {
        if (_state.value.gestureSeekMs == null) return
        seekWaitJob?.cancel()
        seekGate.endGesture()
        _state.update { it.reduce(VideoPlayerEvent.GestureSeekEnded) }
    }

    // ------------------------------------------------------------------ 拖拽预览帧（2026-11-28 用户要求）

    /**
     * 手指到了 [positionMs]，问一次 Gate 该不该抽帧。
     *
     * isLocal **一律 false**：邻桶预热已经由 :app 的 previewFrame 内部做完（它拿得到真实 File，
     * 判得准"是不是本地"）；这里再判一次只会把同一份预热重复触发一遍，还把时机错开。
     * durationMs 交给 Gate 去夹（拖到末尾/开头时它会夹在 0..时长，并据此挡住片尾的越界预热）。
     */
    private fun askPreview(positionMs: Long) {
        handlePreview(
            decision = seekGate.onTarget(
                positionMs = positionMs,
                nowMs = nowMs(),
                isLocal = false,
                durationMs = _state.value.durationMs,
            ),
            askedPositionMs = positionMs,
        )
    }

    private fun handlePreview(decision: SeekPreviewDecision, askedPositionMs: Long) {
        when (decision) {
            // 这一桶不用再问：如果是"已经取过的桶"（手指拖回来），直接拿小缓存里的帧，不要再转圈
            SeekPreviewDecision.None -> showCachedPreview(askedPositionMs)
            is SeekPreviewDecision.Wait -> schedulePreviewRetry(decision)
            is SeekPreviewDecision.Fetch -> dispatchPreviewFetch(decision)
            // 当前**恒不可达**（isLocal 一律 false，Gate 只在本地文件成功后才给 Prefetch）。
            // 保留这个分支只为与 Gate 的决策类型穷尽，不代表这里有条生效的预热路径：
            // 预热已经由 :app 的 previewFrame 内部按 SeekPreviewPlan.neighbourBuckets 做完，
            // 这边再发一遍只会命中同一份 LRU，白跑一趟调度。
            is SeekPreviewDecision.Prefetch -> Unit
        }
    }

    /**
     * 去抖还差一点：等 [SeekPreviewDecision.Wait.dueInMs] 之后拿**同一个位置**再问一次。
     *
     * 不 delay 的话，手指停住时不会再有拖动事件进来，这一帧就永远发不出去（HUD 一直「生成中」）；
     * 而重问前必须核两个条件——手势还在、位置没变：否则就是用户已经滑到别处了，
     * 旧的重问会把 Gate 的 pending 拉回老位置，表现为 HUD 闪一下旧桶的图再跳回来。
     *
     * 这里**只取消上一次的等待**，绝不碰 [seekFetchJob]：在飞的那次抽帧要留着（回来还能用）。
     */
    private fun schedulePreviewRetry(wait: SeekPreviewDecision.Wait) {
        seekWaitJob?.cancel()
        seekWaitJob = viewModelScope.launch {
            delay(wait.dueInMs)
            val current = _state.value.gestureSeekMs
            if (current == null || current != wait.positionMs) return@launch
            askPreview(wait.positionMs)
        }
    }

    /**
     * 真去抽帧（单飞）。
     *
     * 一次抽完 Gate 可能立刻给出下一桶（在飞期间攒下的最新目标，见 Gate 的「最新优先」），
     * 所以这里用**同一个协程循环**接着跑，而不是再 launch 一个：换 Job 的话，
     * 松手/换集时取消的会是新 Job，刚起步的那次就漏网了（等于单飞失效）。
     */
    private fun dispatchPreviewFetch(fetch: SeekPreviewDecision.Fetch) {
        seekFetchJob?.cancel()
        seekFetchJob = viewModelScope.launch {
            var next: SeekPreviewDecision = fetch
            while (true) {
                next = when (val current = next) {
                    is SeekPreviewDecision.Fetch -> runPreviewFetch(current)
                    is SeekPreviewDecision.Wait -> {
                        schedulePreviewRetry(current)
                        return@launch
                    }
                    SeekPreviewDecision.None, is SeekPreviewDecision.Prefetch -> return@launch
                }
            }
        }
    }

    /**
     * 抽一帧并回报结果。**成功、失败、超时都必须回报**：不回报的话 Gate 的"在飞"永远不释放，
     * 之后每次拖动都被单飞挡 6 秒，HUD 就卡在「生成中」。
     */
    private suspend fun runPreviewFetch(fetch: SeekPreviewDecision.Fetch): SeekPreviewDecision {
        // 小缓存命中：不发请求，但照样当"成功"回报 Gate（它已经把这一桶标成在飞）
        seekFrames[fetch.bucket]?.let { cached ->
            showPreview(fetch, cached)
            return seekGate.onResult(fetch.bucket, success = true, nowMs = nowMs())
        }
        val path = _state.value.path
        val startedAt = nowMs()
        val bytes = if (path.isEmpty()) {
            null
        } else {
            // 真机排查用：这条链路"有没有真的发请求"只能从 logcat 看出来（HUD 上只有一张图）。
            // 只在真发请求/真回来时打一行，等待（去抖）阶段不打，免得拖一次刷几十行
            AppLog.d(TAG, "SeekPreview 请求 bucket=" + fetch.bucket + " pos=" + fetch.positionMs)
            try {
                // 兜底超时：远端 socket 卡住时不能让它一直占着单飞（SeekPreviewPlan 里有取 6 秒的理由）
                withTimeoutOrNull(SeekPreviewPlan.IN_FLIGHT_TIMEOUT_MS) {
                    environment.previewFrame(path, fetch.positionMs)
                }
            } catch (e: CancellationException) {
                // 取消照旧往外抛：播放页都退了，再写状态纯属添乱
                throw e
            } catch (t: Throwable) {
                AppLog.w(TAG, "取预览帧失败：" + redactPath(path) + " @" + fetch.positionMs, t)
                null
            }
        }
        // 失败与超时合并成同一行（调用方只关心"这一桶有没有拿到"），路径不做进日志：
        // bucket 已经能定位到 5 秒区间，打全路径会把内网目录结构抄进 logcat
        val elapsedMs = nowMs() - startedAt
        if (bytes == null || bytes.isEmpty()) {
            AppLog.d(TAG, "SeekPreview 失败 bucket=" + fetch.bucket + " 用时=" + elapsedMs + "ms")
        } else {
            AppLog.d(TAG, "SeekPreview 完成 bucket=" + fetch.bucket + " bytes=" + bytes.size + " 用时=" + elapsedMs + "ms")
        }
        val image = bytes?.takeIf { it.isNotEmpty() }
        if (image != null) {
            // 帧先无条件进缓存：手指已经滑走也不亏，拖回来还能命中
            seekFrames[fetch.bucket] = image
            showPreview(fetch, image)
        } else if (isStillWanted(fetch.bucket)) {
            // 失败不占位（同一桶还能再试，Gate 负责放行）：HUD 退回「生成中…」，
            // 绝不留着上一桶的帧——那等于给用户看错时间点的画面
            _seekPreview.value = SeekPreviewUi(
                positionMs = fetch.positionMs,
                bucket = fetch.bucket,
                image = null,
                loading = false,
            )
        }
        return seekGate.onResult(fetch.bucket, success = image != null, nowMs = nowMs())
    }

    /**
     * 这一帧还配得上 HUD 吗：手势还在、而且手指**仍停在同一个时间桶**。
     *
     * 第二条件是必需的（真机拖快时必然出现）：第 15 桶在飞、用户已经滑到第 17 桶，
     * 15 的结果这时才回来——不挡的话会把 15 的图先画在写着 17 的 HUD 上，几百毫秒后才被 17 覆盖，
     * 正是 [seekGestureBy] 里要避免的「A 桶的帧配 B 桶的时间」。
     * 帧照样进缓存，只是不显示（下一次拖回来能立刻用）。
     */
    private fun isStillWanted(bucket: Long): Boolean {
        val gestureSeekMs = _state.value.gestureSeekMs ?: return false
        return SeekPreviewPlan.bucketOf(gestureSeekMs) == bucket
    }

    /**
     * 把一帧写进流（只写"当前该显示的那一帧"）。
     *
     * 松手之后回来的帧**不写**（HUD 已经收掉，写了只会让下一次手势的初始状态带着旧图）；
     * 手指已经滑到别的桶也不写。帧本身已经进了小缓存，下次重问能命中。
     */
    private fun showPreview(fetch: SeekPreviewDecision.Fetch, image: ByteArray) {
        if (!isStillWanted(fetch.bucket)) return
        _seekPreview.value = SeekPreviewUi(
            positionMs = fetch.positionMs,
            bucket = fetch.bucket,
            image = image,
            loading = false,
        )
    }

    /** 小缓存里有这一桶就直接显示（手指拖回已取过的位置，不该再转一次圈）。 */
    private fun showCachedPreview(positionMs: Long) {
        val durationMs = _state.value.durationMs
        val clamped = if (durationMs > 0L) {
            positionMs.coerceIn(0L, durationMs)
        } else {
            positionMs.coerceAtLeast(0L)
        }
        val bucket = SeekPreviewPlan.bucketOf(clamped)
        val image = seekFrames[bucket] ?: return
        if (_seekPreview.value.bucket == bucket && _seekPreview.value.image === image) return
        _seekPreview.value = SeekPreviewUi(
            positionMs = clamped,
            bucket = bucket,
            image = image,
            loading = false,
        )
    }

    /**
     * 换片 / 重新加载 / 退出播放页：把预览这条链路整个清空。
     *
     * 不清的话，上一个视频的帧会挂在新视频的 HUD 上（桶号一样、画面完全不同），
     * 用户第一眼看到的是"另一部片子的截图"。
     */
    private fun resetSeekPreview() {
        seekWaitJob?.cancel()
        seekFetchJob?.cancel()
        seekWaitJob = null
        seekFetchJob = null
        seekGate = SeekPreviewGate()
        seekFrames.clear()
        _seekPreview.value = SeekPreviewUi()
    }

    /** 内核互切（R9）：Media3 ⇄ LibVLC，位置/倍速/解码档位/字幕全部保持。 */
    fun switchEngine() {
        // **只剩一个内核时切换根本没有意义**（2026-10-15 用户拍板只保留原有引擎）：
        // 界面已经不显示「内核」按钮，这里再兜一道——否则会白重建一次播放器（画面闪一下、位置重来）。
        if (!EngineSelection.canSwitchEngine()) return
        launchSwitch(
            target = _state.value.otherEngine,
            reason = SwitchReason.USER_REQUEST,
        )
    }

    /** 解码档位轮转（R10）：自动（硬解优先）→ 强制软解 → 强制硬解 → 自动；选择会持久化。 */
    fun cycleDecoderMode() {
        if (!_state.value.canChangeDecoder) return
        setDecoderMode(VideoPlayerMath.nextDecoderMode(_state.value.decoderMode))
    }

    /**
     * 切到指定解码档位（R10）：先持久化，再决定是换内核还是原地重建解码器。
     *
     * 原地重建也要给「短暂黑屏」提示——档位是渲染器构建期参数，引擎内部会重建。
     */
    fun setDecoderMode(mode: DecoderMode) {
        if (_state.value.switching) return
        // 当前内核如实声明"不支持解码档位"（自研引擎只有软解一条路）⇒ 别假装切了
        if (!_state.value.canChangeDecoder) return
        viewModelScope.launch {
            withContext(io) { runCatching { environment.preferences.setDecoderMode(mode) } }
            val current = engine
            val action = VideoEngineSwitch.decoderAction(
                current = current?.kind ?: _state.value.engineKind,
                mode = mode,
                canUseVlc = proxyAvailable,
            )
            when (action) {
                is DecoderAction.SwitchTo -> launchSwitch(
                    target = action.kind,
                    reason = SwitchReason.DECODER_MODE_CHANGE,
                    decoderMode = mode,
                )

                DecoderAction.RebuildInPlace -> {
                    if (current == null) {
                        // 还没有内核（建内核失败/已释放）：先把档位反映到界面，起播时按它建内核
                        _state.update { it.reduce(VideoPlayerEvent.DecoderModeChanged(mode)) }
                        return@launch
                    }
                    val plan = VideoEngineSwitch.planFor(
                        engine = current,
                        target = current.kind,
                        reason = SwitchReason.DECODER_MODE_CHANGE,
                        decoderMode = mode,
                    )
                    _state.update { it.reduce(VideoPlayerEvent.SwitchPlanned(plan)) }
                    current.setDecoderMode(mode)
                    _state.update {
                        it.reduce(
                            VideoPlayerEvent.SwitchCompleted(
                                kind = current.kind,
                                decoderMode = mode,
                                positionMs = current.positionMs(),
                                playing = current.isPlaying,
                            ),
                        )
                    }
                    holdBlackoutHint()
                }
            }
        }
    }

    /**
     * 出错后的一键降级（2026-11-12：LibVLC 出错 → 退回 Media3 兜底）。
     *
     * 判定与 PlayerEngineSwitcher.fallbackFromFailure() 相同（Media3 已是兜底，不再有下一级），
     * 位置用 UI 最后观测到的值兜底，避免出错的内核把进度报成 0。
     */
    fun fallbackFromFailure() {
        val target = VideoEngineSwitch.fallbackTarget(_state.value.engineKind, proxyAvailable) ?: return
        launchSwitch(target = target, reason = SwitchReason.ERROR_FALLBACK)
    }

    /** 下一集（已在最后一集时不动）。 */
    fun next() {
        val current = _state.value
        openEpisode(VideoPlayerMath.nextIndex(current.siblingIndex, current.siblingPaths.size) ?: return)
    }

    /** 上一集（已在第一集时不动）。 */
    fun previous() {
        openEpisode(VideoPlayerMath.previousIndex(_state.value.siblingIndex) ?: return)
    }

    /** 拖拽中：只更新本地状态，不打扰内核（松手才 seek，R4）。 */
    fun onSeekChange(ratio: Float) {
        _state.update { it.reduce(VideoPlayerEvent.SeekChanged(ratio)) }
    }

    /** 松手：把拖到的位置提交给内核（并按 TS 索引预取落点，R4）。 */
    fun onSeekFinished() {
        _state.update { it.reduce(VideoPlayerEvent.SeekFinished) }
        val position = _state.value.positionMs
        engine?.seekTo(position)
        msSinceSave = 0L
        sampleNow()
        prefetchSeek(position)
    }

    /**
     * 按 TS 索引预取拖拽落点（**R4**，best-effort）。
     *
     * 索引把时间换算成关键帧字节偏移，预取那一段到分段缓存；拿不到索引就什么都不做。
     * 说清楚边界：这**不是**替代 Media3 的 seek 实现，只是让落点附近的数据提前就位。
     */
    private fun prefetchSeek(positionMs: Long) {
        val path = _state.value.path
        if (path.isEmpty()) return
        // 把时长一起带上：:app 在没有 TS 索引时用"位置/时长 × 大小"估算落点（2026-10-03 补）
        val durationMs = _state.value.durationMs
        viewModelScope.launch {
            try {
                withContext(io) { environment.prefetchSeek(path, positionMs, durationMs) }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                // 2026-11-18 日志脱敏：远端完整路径只留末段目录 + 文件名前 6 字符（认得出文件，认不出机器与目录）
                AppLog.w(TAG, "预取拖拽落点失败：" + redactPath(path) + " @$positionMs", t)
            }
        }
    }

    /**
     * 时间戳重建（**R3 / R11**）：把当前这条 TS 重写一份时间戳正常的副本再播。
     *
     * 为什么要有这条出口：无 PCR / 时间戳错乱的 TS 会让播放器跳帧、拖不动甚至起不来，
     * 而 FFmpeg 的 `-fflags +genpts -c copy` 能把它救回来（plan 4.3 第 2 条）。
     *
     * 行为：跑的时候界面显示进度（ffmpeg 报不出总时长就是不确定进度）；成功后**自动换成
     * 修复后的版本续播**（宿主已把视频后端切到修复根目录），失败给一句中文说明。
     */
    fun repairTimestamps() {
        val current = _state.value
        if (current.timestampRepairRunning) return
        if (!VideoPlayerMath.isTimestampRepairable(current.path)) return
        val path = current.path
        repairJob?.cancel()
        _state.update { it.reduce(VideoPlayerEvent.TimestampRepairStarted) }
        repairJob = viewModelScope.launch {
            val outcome = try {
                withContext(io) {
                    environment.repairTimestamps(path) { percent ->
                        _state.update { state -> state.reduce(VideoPlayerEvent.TimestampRepairProgress(percent)) }
                    }
                }
            } catch (e: CancellationException) {
                _state.update { it.reduce(VideoPlayerEvent.TimestampRepairFinished) }
                throw e
            } catch (t: Throwable) {
                AppLog.w(TAG, "时间戳重建失败：" + redactPath(path), t)
                TimestampRepairOutcome.Failed("时间戳重建失败：" + (t.message ?: t.javaClass.simpleName))
            }
            when (outcome) {
                is TimestampRepairOutcome.Repaired -> {
                    _state.update { it.reduce(VideoPlayerEvent.TimestampRepairFinished) }
                    _state.update { it.reduce(VideoPlayerEvent.TimestampRepairNoticeRaised(REPAIR_DONE_MESSAGE)) }
                    // 宿主已经把视频后端切到修复根目录，这里按新路径重来一遍
                    reload(outcome.path)
                }

                is TimestampRepairOutcome.Failed -> _state.update {
                    it.reduce(VideoPlayerEvent.TimestampRepairNoticeRaised(outcome.message))
                }
            }
        }
    }

    /** 关掉时间戳重建提示。 */
    fun dismissTimestampRepairNotice() {
        _state.update { it.reduce(VideoPlayerEvent.TimestampRepairNoticeCleared) }
    }

    override fun onCleared() {
        environment.setPlayerVisible(false)
        val ref = source
        val position = _state.value.positionMs
        val duration = _state.value.durationMs
        // R13/R18/R19：退出播放页要把宿主那一侧也收干净（不自动进 PIP、不发会话、放开让路）
        hostJob?.cancel()
        environment.pip.setActionSink(null)
        environment.playback.setSessionActionSink(null)
        environment.pip.setAutoEnterEnabled(false)
        environment.pip.updateActions(false)
        environment.playback.setActive(false)
        unbindSession()
        loadJob?.cancel()
        engineJob?.cancel()
        tickJob?.cancel()
        switchJob?.cancel()
        blackoutJob?.cancel()
        resumeJob?.cancel()
        repairJob?.cancel()
        tsIndexJob?.cancel()
        resetSeekPreview()
        // 离开播放页就把视频后端切回正常根目录（否则浏览页会看到修复缓存目录）
        environment.exitRepairRoot()
        releaseEngine()
        if (ref == null || position <= 0L) return
        // 播完后退出时记成总时长：下次进入按「已看完」从头开始（与 EngineSwitchPlanner 的位置口径一致）
        val finalPosition = if (duration > 0L && position >= duration) duration else position
        exitScope.launch {
            runCatching { environment.progress.save(progressOf(ref, finalPosition)) }
        }
    }

    // ------------------------------------------------------------------ 加载与起播

    /**
     * 进入页面/重试：**先起播，再补同目录队列**。
     *
     * 2026-11-15 真机反馈：局域网播放一直转圈。根因之一是 [load] 旧顺序把
     * [VideoPlayerEnvironment.siblings]（远端列目录）放在建内核之前；LAN/WebDAV
     * 目录慢或卡住时，播放页会一直停在 LOADING，根本轮不到 LibVLC。
     * 队列只影响上一集/下一集，不该阻塞起播：先给单文件队列，起播后再补。
     */
    private fun load(path: String) {
        loadJob?.cancel()
        // 换片：上一个视频的预览帧绝不能挂在新视频的 HUD 上（桶号相同、画面完全不同）
        resetSeekPreview()
        _state.update { it.reduce(VideoPlayerEvent.LoadStarted(path)) }
        loadJob = viewModelScope.launch {
            // 代理是本地同步对象，不占 IO：公网预取可能把 IO 线程全占住时，这里再 hop 一次
            // 会让 load 停在建内核之前（2026-11-15 真机公网 0:00 的根因之一）。
            proxyAvailable = runCatching { environment.proxyBaseUrl }.getOrNull() != null
            val backendId = environment.backend.value?.id
            if (backendId == null) {
                fail(VideoErrorKind.ACCESS_DENIED, NO_ROOT_MESSAGE)
                return@launch
            }
            val preferences = environment.preferences
            // 偏好里可能存着已下线的内核（LibVLC / 自研引擎）：交给契约层解析成实际要用的那个
            val kind = EngineSelection.resolvePreference(preferences.engine.value)
            val mode = preferences.decoderMode.value
            // 单文件队列先顶上：上一集/下一集稍后补，绝不为了列目录卡住起播
            _state.update { it.reduce(VideoPlayerEvent.SiblingsLoaded(listOf(path), 0)) }
            open(path, backendId, kind, mode)
            // 起播后再补同目录队列；失败只记日志，不影响已起来的播放
            val entries = try {
                withContext(io) { environment.siblings(path) }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                AppLog.w(TAG, "列出同目录文件失败（不影响播放）：" + redactPath(path), t)
                return@launch
            }
            if (source?.path != path) return@launch
            val paths = entries.map { it.path }
            if (paths.isEmpty()) return@launch
            val index = VideoPlayerMath.indexOfPath(paths, path)
            val queue = if (index >= 0) paths else listOf(path)
            _state.update { it.reduce(VideoPlayerEvent.SiblingsLoaded(queue, index.coerceAtLeast(0))) }
        }
    }

    /** 重新来一遍（换内核失败后重试也走它）。 */
    private fun reload(path: String) {
        loadJob?.cancel()
        tickJob?.cancel()
        engineJob?.cancel()
        releaseEngine()
        load(path)
    }

    /** 建内核 → 挂视图 → 装载媒体 → 准备 → 起播 → 读断点（R18）。 */
    private suspend fun open(path: String, backendId: String, kind: EngineKind, mode: DecoderMode) {
        // 每打开一个新文件，允许再自动回退一次；指标也重新计一次
        autoFallbackDone = false
        metricsReported = false
        val ref = MediaSourceRef(backendId = backendId, path = path, title = VideoPlayerMath.fileNameOf(path))
        source = ref
        val created = try {
            environment.createEngine(kind)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            AppLog.w(TAG, "创建播放内核失败：" + kind.label, t)
            fail(VideoPlayerErrors.classify(t), t.message)
            return
        }
        engine = created
        observe(created)
        val view = created.videoView()
        _videoOutput.value = view
        // 音量跟着"记住的值"走（换内核/重进播放页都不能回到 100%）：必须在内核创建成功之后写，
        // 之前挂在 attachHosts() 里（那时 engine 还是 null）只是空转（2026-11-25）。
        applyVolumeToEngine()
        // **打开即预取**（2026-10-03 用户反馈：新视频第一次打开要等很久）：
        // 不等第一帧来催数据，确定要播就开始在后台拉开头几段
        environment.prefetchHead(path)
        // 内核装载与起播整体兜底（2026-10-03 真机"一播放就闪退"）：
        // 内核/解码器在真机上抛出的异常（MediaCodec 初始化失败、容器不支持…）不该让 App 直接消失，
        // 统一降级成播放页的错误卡片 + 中文原因。
        try {
            // 2026-11-18 日志脱敏：面包屑会落盘 → 抄进崩溃报告，路径同样只留末段
            Breadcrumbs.mark("开始播放：" + redactPath(path) + "（内核 " + kind.label + "）")
        created.setDecoderMode(mode)
            created.setMedia(ref)
            created.prepare()
            created.play()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            AppLog.w(TAG, "装载媒体失败：" + redactPath(path), t)
            runCatching { created.release() }
            _state.update { it.reduce(VideoPlayerEvent.Failed(VideoErrorKind.UNKNOWN, t.message, canFallback = environment.proxyBaseUrl != null)) }
            return
        }
        _state.update { it.reduce(VideoPlayerEvent.EngineAttached(created.kind, mode)) }
        // R18：会话（通知栏/锁屏）跟着当前这条视频走；会话起不来不该影响播放本身
        bindSession(created, ref, view)
        msSinceSave = 0L
        wasPlaying = true
        endedSaved = false
        startTicker()
        applyResume(ref, created)
        // R3/R4：TS 索引在后台准备（判定有没有 PCR + 供拖拽预取）；失败不影响播放
        prepareTsIndex(path)
    }

    /**
     * 准备 TS 索引（**R3 / R4**）。
     *
     * 后台跑、限量扫；只有"文件里没有 PCR"才提示用户（拖拽一定会不准，并指出「修复时间戳」这条出口）。
     * 索引本身留给 [seekTo] 做落点预取。
     */
    private fun prepareTsIndex(path: String) {
        // 只有 TS 家族才值得建索引（判据与「修复时间戳」入口同一套）
        if (!VideoPlayerMath.isTimestampRepairable(path)) return
        tsIndexJob?.cancel()
        tsIndexJob = viewModelScope.launch {
            val info = try {
                withContext(io) { environment.prepareTsIndex(path) }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                AppLog.w(TAG, "准备 TS 索引失败：" + redactPath(path), t)
                null
            } ?: return@launch
            if (!info.hasPcr) {
                _state.update { it.reduce(VideoPlayerEvent.TsIndexNoticeRaised(NO_PCR_MESSAGE)) }
            }
        }
    }

    /** 关掉 TS 索引提示。 */
    fun dismissTsIndexNotice() {
        _state.update { it.reduce(VideoPlayerEvent.TsIndexNoticeCleared) }
    }

    /** 读断点并 seek（R18「进入时读一次，有则 seek 并提示」）。 */
    private suspend fun applyResume(ref: MediaSourceRef, target: PlayerEngine) {
        val record = try {
            withContext(io) { environment.progress.load(ref.backendId, ref.path) }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            AppLog.w(TAG, "读取断点失败：" + redactPath(ref.path), t)
            return
        }
        val position = record?.positionMs ?: return
        if (position <= 0L) return
        // **不能在 play() 后立刻 seek**：LibVLC 在首个 Vout 之前 setTime，会停在断点位置
        // 不出画面（2026-11-15 真机：37:04 黑屏、无 decoder）。等第一帧/时间真正开始走再 seek。
        val started = withTimeoutOrNull(5_000L) {
            while (!target.isPlaying) {
                if (target.state.value is EngineState.Error) return@withTimeoutOrNull false
                delay(100L)
            }
            true
        } ?: false
        if (!started) return
        // 给首个 Vout 一点时间：LibVLC 在 Vout 前 setTime 会停在断点不出画面
        delay(1_200L)
        target.seekTo(position)
        _state.update { it.reduce(VideoPlayerEvent.ResumeAvailable(position)) }
        resumeJob?.cancel()
        resumeJob = viewModelScope.launch {
            delay(RESUME_HINT_MS)
            _state.update { it.reduce(VideoPlayerEvent.ResumeHintCleared) }
        }
    }

    /**
     * 直接跳到队列里的第 [index] 个文件（**2026-10-03 用户要求**："播放时直接跳转同文件夹的其他文件"）。
     *
     * 界面上的"播放列表"面板点某一行时调它；越界或正在切内核时安全地什么都不做。
     */
    fun openEpisodeAt(index: Int) {
        if (index == _state.value.siblingIndex) return
        openEpisode(index)
    }

    /** 切到队列里的另一集：复用同一个内核，只换媒体（不重建解码器）。 */
    private fun openEpisode(index: Int) {
        // 切换内核的过程中不换集：此时旧内核已释放、新内核还没建好，插进来会多造一个内核
        if (_state.value.switching) return
        val current = _state.value
        val path = current.siblingPaths.getOrNull(index) ?: return
        // 手动/自动换集都到这里：把新目标从"已触发"里清掉，它播完还能继续往下续
        advancedEpisodes.remove(path)
        val backendId = source?.backendId ?: environment.backend.value?.id ?: return
        loadJob?.cancel()
        resetSeekPreview()
        loadJob = viewModelScope.launch {
            saveProgress(current.positionMs)
            _state.update { it.reduce(VideoPlayerEvent.EpisodeOpened(current.siblingPaths, index)) }
            val running = engine
            if (running == null) {
                // 内核已经不在了（切换失败/已释放）：按偏好重新建一个
                val preferences = environment.preferences
                open(
                    path,
                    backendId,
                    EngineSelection.resolvePreference(preferences.engine.value),
                    preferences.decoderMode.value,
                )
                return@launch
            }
            val ref = MediaSourceRef(backendId = backendId, path = path, title = VideoPlayerMath.fileNameOf(path))
            source = ref
            running.setMedia(ref)
            running.prepare()
            running.play()
            _state.update { it.reduce(VideoPlayerEvent.EngineAttached(running.kind, running.decoderMode)) }
            // R18：换集后通知栏/锁屏要跟着换（标题与断点 key 都变了）
            bindSession(running, ref, _videoOutput.value)
            msSinceSave = 0L
            wasPlaying = true
            endedSaved = false
            startTicker()
            applyResume(ref, running)        }
    }

    // ------------------------------------------------------------------ 内核切换（R9/R10/降级）

    /**
     * 切换内核（R9/R10/plan 4.6 降级）：位置、倍速、解码档位、画面模式、字幕、播放状态全保持。
     *
     * @param decoderMode 目标解码档位；null = 沿用旧内核当前档位（手动换内核）。
     */
    private fun launchSwitch(target: EngineKind, reason: SwitchReason, decoderMode: DecoderMode? = null) {
        if (switchJob?.isActive == true) return
        switchJob = viewModelScope.launch { performSwitch(target, reason, decoderMode) }
    }

    private suspend fun performSwitch(target: EngineKind, reason: SwitchReason, decoderMode: DecoderMode?) {
        val current = engine
        if (current == null) {
            // 还没有内核（例如建内核失败后直接点降级）：按目标内核从头打开
            val ref = source ?: return
            open(ref.path, ref.backendId, target, decoderMode ?: _state.value.decoderMode)
            return
        }
        val failed = current.state.value is EngineState.Error
        val planned = VideoEngineSwitch.planFor(
            engine = current,
            target = target,
            reason = reason,
            decoderMode = decoderMode,
            // 出错的内核可能把位置报成 0：用 UI 最后观测到的位置/播放状态兜底（「位置不丢」）
            positionFloorMs = if (failed) _state.value.positionMs else 0L,
            playWhenReady = if (failed) _state.value.playing else current.isPlaying,
        )
        // 目标内核如实声明"不支持倍速"（自研引擎）⇒ 把倍速收回 1.0×，
        // 而不是把 1.5× 带过去、界面上显示 1.5× 实际按 1.0× 播（那是骗人）
        val speedReset = !EngineCatalog.capabilitiesOf(target).speed && planned.restore.speed != 1f
        val plan = if (speedReset) planned.copy(restore = planned.restore.copy(speed = 1f)) else planned
        _state.update { it.reduce(VideoPlayerEvent.SwitchPlanned(plan)) }
        saveProgress(plan.stopAtMs)
        runCatching { current.pause() }
        releaseEngine()
        // 面包屑：切内核是"点了就闪退"的高危路径（LibVLC 走 .so），这几行能在原生崩溃后留下现场
        Breadcrumbs.mark("切换内核：→ " + target.label + "（已释放旧内核）")
        val created = try {
            environment.createEngine(target)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            AppLog.w(TAG, "切换内核失败：" + target.label, t)
            _state.update {
                it.reduce(
                    VideoPlayerEvent.SwitchFailed(
                        detail = t.message,
                        canFallback = VideoEngineSwitch.fallbackTarget(target, proxyAvailable) != null,
                    ),
                )
            }
            return
        }
        // 新内核"接管现场"这一段整体兜底（**2026-10-03 真机：点右上角「内核」切到 LibVLC 会闪退**）。
        // 之前只包了 createEngine，而 applyRestore（setDecoderMode → setResizeMode → setMedia → prepare →
        // seekTo → setSpeed → 字幕 → play）与会话绑定都在 try 之外：LibVLC 建实例、回环代理、
        // SurfaceView 挂载任何一步抛异常，都会顺着 viewModelScope 冒到默认处理器 → 整机闪退。
        try {
            Breadcrumbs.mark("切换内核：新内核已创建 " + target.label)
            engine = created
            observe(created)
            val view = created.videoView()
            _videoOutput.value = view
            // 新内核的音量同样是默认 100%：换内核后立刻把记住的音量写回去（2026-11-25）
            applyVolumeToEngine()
            Breadcrumbs.mark("切换内核：开始恢复现场（装载媒体）")
            VideoEngineSwitch.applyRestore(created, plan.restore)
            Breadcrumbs.mark("切换内核：现场恢复完成")
            // R18：换了内核，会话跟着换成新内核（通知栏控制要打到新内核上，PIP 比例也从它的画面取）。
            // 会话失败不会影响换内核本身（兜底在 bindSession 里，2026-10-15 真机事故后加的）。
            source?.let { ref -> bindSession(created, ref, view) }
            if (reason == SwitchReason.USER_REQUEST) {
                withContext(io) { runCatching { environment.preferences.setEngine(target) } }
            }
            _state.update {
                it.reduce(
                    VideoPlayerEvent.SwitchCompleted(
                        kind = created.kind,
                        decoderMode = plan.restore.decoderMode,
                        positionMs = plan.restore.positionMs,
                        playing = plan.restore.playWhenReady,
                    ),
                )
            }
            if (speedReset) {
                // 界面上的倍速也要跟着回到 1.0×（否则芯片仍显示 1.5×）
                _state.update { it.reduce(VideoPlayerEvent.SpeedChanged(1f)) }
            }
            msSinceSave = 0L
            wasPlaying = plan.restore.playWhenReady
            endedSaved = false
            startTicker()
            Breadcrumbs.mark("切换内核：完成 " + target.label)
        } catch (e: CancellationException) {
            runCatching { created.release() }
            throw e
        } catch (t: Throwable) {
            AppLog.w(TAG, "切换内核后初始化失败：" + target.label, t)
            Breadcrumbs.mark("切换内核失败：" + target.label + " → " + redactForLog(t.message ?: t.javaClass.simpleName))
            runCatching { created.release() }
            engine = null
            _videoOutput.value = null
            _state.update {
                it.reduce(
                    VideoPlayerEvent.SwitchFailed(
                        detail = t.message,
                        canFallback = VideoEngineSwitch.fallbackTarget(target, proxyAvailable) != null,
                    ),
                )
            }
        }
    }

    /**
     * 上报一次播放指标（起播耗时等），**一个文件只报一次**。
     *
     * 时序：native 在"第一帧送屏"时把起播耗时记下来，我们等采样到第一帧之后再取，
     * 所以取到 null（还没出第一帧）就下一轮再试。
     */
    private fun reportMetricsOnce() {
        if (metricsReported) return
        val line = engine?.metricsLine() ?: return
        metricsReported = true
        runCatching { environment.reportPlaybackMetrics(_state.value.engineKind.label + "：" + line) }
    }

    // ------------------------------------------------------------------ 内核状态与进度

    /** 订阅内核状态机：出错就暴露「一键切 LibVLC」动作（plan 4.6）。 */
    private fun observe(target: PlayerEngine) {
        engineJob?.cancel()
        engineJob = viewModelScope.launch {
            target.state.collect { engineState ->
                if (engineState is EngineState.Error) {
                    // 2026-11-18 日志脱敏：内核（LibVLC/Media3）的报错文案常把整条地址抄进 message，日志这份要过一遍；
                    // 界面那份（下面 Failed 事件）保持原文——用户得看见自己填的地址
                    AppLog.w(TAG, "内核报错：" + redactForLog(engineState.message))
                    val fallback = VideoEngineSwitch.fallbackTarget(target.kind, proxyAvailable) != null
                    _state.update {
                        it.reduce(VideoPlayerEvent.Failed(VideoErrorKind.PLAYBACK, engineState.message, fallback))
                    }
                    // 自研引擎播不了这个文件（格式/编码不认、数据读不动…）⇒ **自动换回 Media3 接着播**，
                    // 用户不用动手，但要知道为什么换了内核（口径：不硬切、不静默）。
                    if (target.kind == EngineKind.NATIVE && !autoFallbackDone) {
                        autoFallbackDone = true
                        val dst = VideoEngineSwitch.fallbackTarget(EngineKind.NATIVE, proxyAvailable)
                        if (dst != null) {
                            _state.update {
                                it.reduce(
                                    VideoPlayerEvent.EngineFallbackNoticeRaised(
                                        "自研引擎播不了这个文件（" + engineState.message + "），已自动换回 " + dst.label + " 继续",
                                    ),
                                )
                            }
                            Breadcrumbs.mark("自研引擎播不了 → 自动回退 " + dst.label)
                            launchSwitch(target = dst, reason = SwitchReason.ERROR_FALLBACK)
                        }
                    }
                }
            }
        }
    }

    /** 定时采样内核进度：Media3 与 LibVLC 都没有统一的进度回调，轮询是两个内核都成立的做法。 */
    private fun startTicker() {
        tickJob?.cancel()
        tickJob = viewModelScope.launch {
            while (isActive) {
                delay(tickMs)
                val tick = sampleNow() ?: continue
                saveOnTick(tick)
                reportMetricsOnce()
                // P1.6/P1.7：播放中把位置报给宿主做「滑窗预取 + 下一集预热」
                // （要不要真发请求由宿主的纯函数判据决定；这里只负责把事实报上去）
                if (tick.playing && !tick.ended) {
                    source?.let { ref -> environment.prefetchAhead(ref.path, tick.positionMs, tick.durationMs) }
                }
            }
        }
    }

    /** 立刻采一次样（播放/暂停/seek 后给即时反馈）。 */
    private fun sampleNow(): VideoPlayerEvent.Tick? {
        val target = engine ?: return null
        val engineState = target.state.value
        val tick = VideoPlayerEvent.Tick(
            positionMs = target.positionMs(),
            durationMs = target.durationMs(),
            playing = target.isPlaying,
            buffering = engineState is EngineState.Preparing,
            ended = engineState is EngineState.Ended,
        )
        _state.update { it.reduce(tick) }
        // 播完 → 按循环方式续播（单曲重播 / 文件夹下一个 / 随机一个）
        if (tick.ended) autoAdvanceOnEnded()
        return tick
    }

    /** 断点写入策略（R18）：播放中每 5 秒一次；暂停补写一次；播完把位置记成总时长。 */
    private suspend fun saveOnTick(tick: VideoPlayerEvent.Tick) {
        msSinceSave += tickMs
        when {
            tick.ended -> {
                if (!endedSaved) {
                    endedSaved = true
                    if (tick.durationMs > 0L) {
                        msSinceSave = 0L
                        saveProgress(tick.durationMs)
                    }
                }
            }

            tick.playing -> if (msSinceSave >= PROGRESS_SAVE_INTERVAL_MS) {
                msSinceSave = 0L
                saveProgress(tick.positionMs)
            }

            wasPlaying -> {
                msSinceSave = 0L
                saveProgress(tick.positionMs)
            }
        }
        wasPlaying = tick.playing
    }

    /** 写一次断点；失败只记日志，绝不影响播放（与媒体服务同一约定）。 */
    private suspend fun saveProgress(positionMs: Long) {
        val ref = source ?: return
        if (positionMs <= 0L) return
        runCatching { withContext(io) { environment.progress.save(progressOf(ref, positionMs)) } }
            .onFailure { AppLog.w(TAG, "写入断点失败：" + redactPath(ref.path), it) }
    }

    /** 同内核内重建解码器后，把「短暂黑屏」提示留一小会儿再收掉（R10）。 */
    private fun holdBlackoutHint() {
        blackoutJob?.cancel()
        blackoutJob = viewModelScope.launch {
            delay(BLACKOUT_HINT_MS)
            _state.update { it.reduce(VideoPlayerEvent.SwitchHintCleared) }
        }
    }

    private fun fail(kind: VideoErrorKind, detail: String?) {
        val fallback = VideoEngineSwitch.fallbackTarget(_state.value.engineKind, proxyAvailable) != null
        _state.update { it.reduce(VideoPlayerEvent.Failed(kind, detail, fallback)) }
    }

    private fun releaseEngine() {
        val current = engine
        engine = null
        _videoOutput.value = null
        // R18：内核没了就没有可会话的对象——通知栏收掉、让路闸门放开（不留悬念）
        unbindSession()
        environment.playback.setActive(false)
        if (current == null) return
        runCatching { current.release() }.onFailure { AppLog.w(TAG, "释放内核失败", it) }
    }

    private fun progressOf(ref: MediaSourceRef, positionMs: Long): PlaybackProgress = PlaybackProgress(
        backendId = ref.backendId,
        path = ref.path,
        positionMs = positionMs,
        updatedAt = System.currentTimeMillis(),
    )

    private companion object {

        /** LibVLC 重测：最长等结论多久（独立进程探针通常 1 秒内出结果）。 */
        /** 自研引擎重测的超时（自检要开一次 AAudio 流，给宽些）。 */
    const val ENGINE_RETEST_TIMEOUT_MS = 10_000L

    const val VLC_RETEST_TIMEOUT_MS = 8_000L

        /** LibVLC 重测的轮询间隔。 */
        const val VLC_RETEST_POLL_MS = 400L

        /** 进度采样间隔：500 ms 足够跟手，也不会把主线程吵醒得太频繁。 */
        const val TICK_MS = 500L

        /** 字幕刷新间隔（R14）：比进度采样细一档，字幕进出场才不会明显滞后。 */
        const val SUBTITLE_TICK_MS = 100L

        /** 播放中写断点的间隔（R18 要求每 5 秒一次）。 */
        const val PROGRESS_SAVE_INTERVAL_MS = 5_000L

        /** 本次手势里最多留几帧预览（再多交给 :app 的 32 条 LRU）。 */
        const val SEEK_FRAME_CACHE_MAX = 8

        /** 续播提示停留时长。 */
        const val RESUME_HINT_MS = 4_000L

        /** 「切换解码模式会短暂黑屏」提示停留时长。 */
        const val BLACKOUT_HINT_MS = 2_000L

        /** 尚未选择根目录时的中文说明（R12）。 */
        const val NO_ROOT_MESSAGE = "尚未选择媒体根目录"

        /** 字幕文件读出来了却没有可用条目时的中文提示（R14：不静默丢弃）。 */
        /** 时间戳重建成功后的中文说明（R3/R11）。 */
        const val REPAIR_DONE_MESSAGE = "时间戳已重建，正在播放修复后的版本"

        /** 无 PCR 的 TS 提示（R3：如实说明拖拽会不准，并指出出口）。 */
        const val NO_PCR_MESSAGE = "这个文件没有时间戳信息（PCR），拖拽定位会不准；可以用「修复时间戳」重写一份再播"
    }
}
