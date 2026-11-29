package io.github.gua123.mediagate.media.engine

import android.content.Context
import android.graphics.Color
import android.media.audiofx.LoudnessEnhancer
import android.net.Uri
import android.view.View
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import io.github.gua123.mediagate.core.common.AppLog

/**
 * Media3（ExoPlayer 1.11.1）内核——默认档，plan 4.6 引擎对照表第一行（R9/R10/R4/HLS）。
 *
 * **数据源走注入的 [DataSource.Factory]**：生产环境由 App 层传
 * `Media3PlaybackDataSourceFactory`（media:playback 的 `BackendDataSourceFactory`，本地/远端同一套，
 * 支持 Range 拖拽 seek）。这样做的原因是模块依赖方向：`:media:playback` 已经依赖 `:media:engine`，
 * engine 不能再反向依赖 playback（会形成循环），所以数据源以构造参数注入而不是在此 new 出来。
 *
 * 硬解 / 软解（R10）落地方式与**限制**：
 * - [DecoderMode.AUTO_HW]：`MediaCodecSelector.DEFAULT`（Media3 自身硬解优先）+ 允许解码器回退；
 * - [DecoderMode.FORCE_SW]：只保留 `MediaCodecInfo.softwareOnly` 的解码器（c2.android.* / OMX.google.*）。
 *   Android 平台**没有**「关闭硬解」的公开开关，设备若一个软件解码器都没有（本项目未内置
 *   media3 FFmpeg 解码扩展 FFmpegDecoder），就只能退回默认顺序——此时会把情况写进
 *   [decoderReport] 的 note 并打日志（R10「做不到就记录并回报」）。真要软解请切 [VlcEngine]；
 * - [DecoderMode.FORCE_HW]：Android 同样没有「只许硬解」的开关，能做的是
 *   `setEnableDecoderFallback(false)`（不许换用别的解码器）+ 默认选择器（优先硬解）。
 *
 * 解码模式是**渲染器构建期参数**，改档位必须重建 ExoPlayer：本类会保留位置/倍速/播放状态并自动恢复
 * （切档位瞬间有一次短暂黑屏，R10 验收时注意）。
 *
 * 线程：所有公开方法都在主线程调用（Media3 约定）；数据层的阻塞读发生在 Media3 自己的加载线程里。
 *
 * @param context 任意 Context（内部取 applicationContext）。
 * @param dataSourceFactory 数据源工厂（生产传 BackendDataSourceFactory）。
 */
@UnstableApi
class ExoPlayerEngine(
    context: Context,
    private val dataSourceFactory: DataSource.Factory,
    /** 缓冲几秒（2026-10-20，设置页可调；默认 5 秒，见 [PlaybackBufferPolicy]）。 */
    private val bufferSeconds: () -> Int = { PlaybackBufferPolicy.DEFAULT_SECONDS },
) : PlayerEngine {

    private val appContext: Context = context.applicationContext

    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)

    override val state: StateFlow<EngineState> = _state.asStateFlow()

    override val kind: EngineKind = EngineKind.MEDIA3

    private var mode: DecoderMode = DecoderMode.AUTO_HW

    override val decoderMode: DecoderMode get() = mode

    private var resize: ResizeMode = ResizeMode.FIT

    override val resizeMode: ResizeMode get() = resize

    private var playbackSpeed: Float = EngineSwitchPlanner.DEFAULT_SPEED

    override val speed: Float get() = playbackSpeed

    /**
     * 音量倍率（0..200%）；口径见 [PlayerEngine.volume]：≤100% 由系统媒体音量承载，
     * >100% 的部分才由 [loudness] 纯增益补齐（2026-11-28 需求 A）。
     */
    private var playbackVolume: Float = 1f

    override val volume: Float get() = playbackVolume

    /**
     * 当前播放器自身增益（2026-11-28 需求 A）：由 [applyGainAndSystemVolume] / [applyGainOnly]
     * 算出来，[rebuildPlayer] 用它把音量写回新播放器。1.0 = 原样。口径按路径分两种（2026-11-29 修注释）：
     * 手势路径 ≤100% 恒 1.0（响度归系统媒体音量）、>100% 才是纯增益；
     * 恢复路径（[applyGainOnly]）= App 倍率本身，可以 <1（0% 即静音）。
     */
    private var playerGain: Float = 1f

    /**
     * 系统媒体音量（2026-11-28 需求 A）：**只有用户手势入口 [applyGainAndSystemVolume] 写它**。
     * 不注册监听、不反写 App 音量（防回环的理由见 [SystemMediaVolume] 的类注释）。
     */
    private val systemVolume = SystemMediaVolume(appContext)

    /** 软件增益（LoudnessEnhancer）：100% 以上才用得到，懒建、释放时清掉。 */
    private var loudness: LoudnessEnhancer? = null

    private var media: MediaSourceRef? = null

    override val currentMedia: MediaSourceRef? get() = media

    /** 网络统计（2026-10-20）：诊断卡里那一行「网络 42.0 MB · 1.8 s（23.3 MB/s）」。 */
    override fun metricsLine(): String? =
        (dataSourceFactory as? NetworkStatsProvider)?.networkStatsLine()

    override val isPlaying: Boolean get() = player.isPlaying

    /**
     * 最近一次解码落地报告（R10「做不到就记录并回报」）。
     *
     * [DecoderMode.FORCE_SW] 下由解码器选择回调在播放线程更新（字段是 volatile），
     * 其余档位在 [setMedia] 时给出「MediaCodec 默认顺序」的说明。
     */
    @Volatile
    var decoderReport: DecoderReport? = null
        private set

    private val listener = object : Player.Listener {

        override fun onPlaybackStateChanged(playbackState: Int) {
            _state.value = when (playbackState) {
                Player.STATE_IDLE -> if (media == null) EngineState.Idle else EngineState.Preparing
                Player.STATE_BUFFERING -> EngineState.Preparing
                Player.STATE_READY -> EngineState.Ready
                Player.STATE_ENDED -> EngineState.Ended
                else -> _state.value
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            AppLog.e(TAG, "Media3 播放失败：" + error.errorCodeName, error)
            _state.value = EngineState.Error(describeError(error), error)
        }
    }

    private var player: ExoPlayer = buildPlayer(mode)

    private var playerView: PlayerView? = null

    // ------------------------------------------------------------------ 引擎动作

    override fun setMedia(src: MediaSourceRef) {
        (dataSourceFactory as? NetworkStatsProvider)?.resetNetworkStats()
        media = src
        player.setMediaItem(buildMediaItem(src))
        // 视频源始终走注入的数据源工厂（本地/远端同一套，R4 拖拽 seek 依赖它做 Range 重开）
        player.setPlaybackParameters(PlaybackParameters(playbackSpeed))
        decoderReport = defaultDecoderReport(mode)
        _state.value = EngineState.Preparing
    }

    override fun prepare() {
        if (media == null) {
            AppLog.w(TAG, "还没有装载媒体，prepare 被忽略")
            return
        }
        player.prepare()
        _state.value = EngineState.Preparing
    }

    override fun play() {
        player.play()
        // 声轨在真正开播后才有 sessionId：把 >100% 的增益在这里补一次
        applyBoost(playbackVolume)
    }

    override fun pause() {
        player.pause()
    }

    override fun seekTo(positionMs: Long) {
        player.seekTo(clampPosition(positionMs))
    }

    override fun setSpeed(x: Float) {
        playbackSpeed = EngineSwitchPlanner.sanitizeSpeed(x)
        player.setPlaybackParameters(PlaybackParameters(playbackSpeed))
    }

    /**
     * **用户手势路径**：写 App 内增益，并按 App 音量联动系统媒体音量
     * （2026-11-28 需求 A 口径：**App 100% = 系统媒体音量最大**，超过 100% 才是纯增益）。
     *
     * - 0~100%：[systemVolume] 写系统媒体音量，`player.volume` 恒为 1.0（播放器不再额外放大）；
     * - 100%~200%：系统媒体音量钉在最大，`player.volume` 仍是 1.0，多的部分交给 [LoudnessEnhancer]。
     *
     * 为什么不用 `player.volume` 直接放大：它只支持 0..1（再大就是削波失真），
     * 超过原始音量的部分**只能靠系统音效链**——LoudnessEnhancer 正是干这个的
     * （200% = 6.02 dB = **602 mB**，注意 setTargetGain 的单位是毫贝，见 [applyBoost]）。
     * 系统音量**只在这一个入口写**（防抖 + 防回环都在 [SystemMediaVolume] 里），本内核别处不碰；
     * 恢复记忆值走 [applyGainOnly]。
     */
    override fun applyGainAndSystemVolume(volume: Float) {
        val v = PlayerEngine.sanitizeVolume(volume)
        playbackVolume = v
        val route = systemVolume.planFor(v)
        // true = 系统音量已落在这次算出来的档位（或本来就一样）；false = 写不进去/不该写
        val routed = systemVolume.apply(route)
        // 系统音量就位 ⇒ 按新口径（≤100% 恒 1.0，>100% 才是增益）；
        // 落不下去（没权限/免打扰/拿不到上限）⇒ 退回旧语义 = v，保证 App 里的刻度仍然能调响度
        // 判断收在 AudioVolumePlanner.playerGain 里（纯函数、可单测），两个内核共用同一份口径
        playerGain = AudioVolumePlanner.playerGain(route, routed, v)
        player.volume = playerGain.coerceAtMost(1f)
        applyBoost(v)
    }

    /**
     * **恢复路径**（建核 / 换核 / 恢复记忆值）：只写 App 内增益，**不碰系统媒体音量、不解静音**。
     *
     * 增益 = **App 倍率本身**（[AudioVolumePlanner.gainOnly]）：≤100% 线性作用在 `player.volume` 上
     * （0% 即静音），>100% 的 `player.volume` 夹在 1.0，超出的部分由 [applyBoost] 按毫贝补。
     * 这里**完全不碰 [systemVolume]**：进播放页替用户把系统音量拉满（2026-11-29 真机缺陷，
     * 实测 150/150）不是恢复记忆值该做的事。
     */
    override fun applyGainOnly(volume: Float) {
        val v = PlayerEngine.sanitizeVolume(volume)
        playbackVolume = v
        playerGain = AudioVolumePlanner.gainOnly(v)
        player.volume = playerGain.coerceAtMost(1f)
        applyBoost(v)
    }

    /**
     * 把 100% 以上的部分换算成**毫贝（mB）**增益；声轨还没建立时先不发（[play] 里会再补一次）。
     *
     * 量纲（2026-11-28 审计修正）：[LoudnessEnhancer.setTargetGain] 收的是 mB，不是 dB（1 dB = 100 mB）。
     * 换算式 `20·log10(v) dB × 100 = 2000·log10(v) mB` 收在 [AudioVolumePlanner.boostMillibels]。
     * 旧实现漏了 ×100：v=2 时 6.02 dB 被当成 6 mB（≈0.06 dB）下发，200% 在 Media3 路径上等于没增强。
     */
    private fun applyBoost(volume: Float) {
        val gainMb = AudioVolumePlanner.boostMillibels(volume)
        try {
            val sessionId = player.audioSessionId
            if (sessionId == C.AUDIO_SESSION_ID_UNSET || sessionId == 0) return
            val enhancer = loudness ?: LoudnessEnhancer(sessionId).also {
                it.setEnabled(true)
                loudness = it
            }
            enhancer.setTargetGain(gainMb)
        } catch (t: RuntimeException) {
            // 个别机型/音轨不支持音效链：退化成"最大 100%"，不影响播放
            AppLog.w(TAG, "音量增益不可用（仍按 100% 播放）", t)
        }
    }

    override fun setResizeMode(mode: ResizeMode) {
        resize = mode
        playerView?.setResizeMode(mode.toMedia3ResizeMode())
    }

    override fun setDecoderMode(mode: DecoderMode) {
        if (mode == this.mode) return
        this.mode = mode
        decoderReport = defaultDecoderReport(mode)
        AppLog.i(TAG, "Media3 解码模式切换为「" + mode.label + "」：渲染器是构建期参数，重建播放器")
        rebuildPlayer()
    }

    override fun videoView(): View {
        val existing = playerView ?: PlayerView(appContext).apply {
            setUseController(false)
            setShutterBackgroundColor(Color.TRANSPARENT)
            setPlayer(this@ExoPlayerEngine.player)
        }.also { playerView = it }
        existing.setResizeMode(resize.toMedia3ResizeMode())
        return existing
    }

    override fun positionMs(): Long = player.currentPosition.coerceAtLeast(0L)

    override fun durationMs(): Long {
        val duration = player.duration
        // C.TIME_UNSET = 时长未知（直播/尚未解析完），对上层统一成 0
        return if (duration == C.TIME_UNSET || duration < 0) 0L else duration
    }

    override fun release() {
        media = null
        releaseLoudness()
        player.removeListener(listener)
        player.release()
        playerView?.setPlayer(null)
        _state.value = EngineState.Idle
    }

    /** 当前 ExoPlayer 实例（诊断/测试用；不要留存引用）。 */
    fun playerInstance(): ExoPlayer = player

    // ------------------------------------------------------------------ 内部实现

    private fun buildPlayer(mode: DecoderMode): ExoPlayer {
        val renderers = DefaultRenderersFactory(appContext)
            // 强制硬解时不许回退到别的解码器；其余档位允许（保证能播是第一位）
            .setEnableDecoderFallback(mode.media3EnableDecoderFallback)
            .setMediaCodecSelector(codecSelectorFor(mode))
        val built = ExoPlayer.Builder(appContext, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            // 缓冲时间（2026-10-20）：起播前攒多少、卡顿恢复前攒多少、最多提前缓多少
            .setLoadControl(PlaybackBufferPolicy.loadControl(bufferSeconds()))
            // 音频焦点（2026-11-25）：不设的话来电/别的播放器抢焦点时这里不停播（两个声音一起响），
            // 临时丢焦点也不会自动续播。用法与 LibVLC 侧那份 AudioFocusRequest 保持同一套口径：
            // USAGE_MEDIA + CONTENT_TYPE_MOVIE，且由 ExoPlayer 自己申请/释放焦点。
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.CONTENT_TYPE_MOVIE)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            // 拔耳机 / 蓝牙断开时暂停（2026-11-25）：否则声音会直接甩到外放
            .setHandleAudioBecomingNoisy(true)
            // R18：后台播放时保持网络与 CPU（服务被切后台后不中断）
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        built.addListener(listener)
        return built
    }

    /** 解码模式 → Media3 解码器选择器。 */
    private fun codecSelectorFor(mode: DecoderMode): MediaCodecSelector {
        if (!mode.preferSoftwareDecoder) return MediaCodecSelector.DEFAULT
        // FORCE_SW：只留 softwareOnly 的解码器；一个都没有时退回默认顺序并记录（R10 如实上报）
        return object : MediaCodecSelector {
            override fun getDecoderInfos(
                mimeType: String,
                requiresSecureDecoder: Boolean,
                requiresTunnelingDecoder: Boolean,
            ): List<MediaCodecInfo> {
                val all = MediaCodecSelector.DEFAULT.getDecoderInfos(
                    mimeType, requiresSecureDecoder, requiresTunnelingDecoder,
                )
                val selection = DecoderSelection.select(
                    DecoderMode.FORCE_SW,
                    all.map { CodecCandidate(it.name, it.softwareOnly) },
                )
                val chosen = selection.ordered.mapNotNull { candidate ->
                    all.firstOrNull { it.name == candidate.name }
                }
                val note = DecoderSelection.note(DecoderMode.FORCE_SW, selection)
                decoderReport = DecoderReport(
                    requested = DecoderMode.FORCE_SW,
                    applied = chosen.firstOrNull()?.name ?: "无可用解码器",
                    softwareApplied = chosen.firstOrNull()?.softwareOnly == true,
                    note = note,
                )
                if (note != null) AppLog.w(TAG, note)
                return chosen.ifEmpty { all }
            }
        }
    }

    /** 非强制软解档位的说明（真硬解是否生效由 MediaCodec 自己决定，这里只说明选择策略）。 */
    private fun defaultDecoderReport(mode: DecoderMode): DecoderReport = DecoderReport(
        requested = mode,
        applied = if (mode == DecoderMode.FORCE_HW) {
            "MediaCodec 默认顺序（硬解优先，关闭解码器回退）"
        } else {
            "MediaCodec 默认顺序（硬解优先，可回退）"
        },
        softwareApplied = false,
        note = null,
    )

    /**
     * 释放软件增益：它绑在**某一次 audio session** 上，换播放器就作废。
     *
     * 两种场景都要丢：整机释放（[release]）与重建播放器（[rebuildPlayer]）——
     * 后者不丢的话，旧 enhancer 既不会对新 session 生效，还白占一条音效链。
     */
    private fun releaseLoudness() {
        try {
            loudness?.release()
        } catch (t: RuntimeException) {
            AppLog.w(TAG, "释放音量增益时出错", t)
        }
        loudness = null
    }

    /**
     * 重建播放器（改解码模式）：保留位置/倍速/播放状态/媒体后恢复。
     *
     * 2026-11-28 需求 A 依赖它保住音量：新 ExoPlayer 的音量与增益都是默认值，不重写就是
     * 「切一次解码档位，App 里的 150% 掉回 100%」。这里**只动播放器增益**——
     * 系统音量只允许 [applyGainAndSystemVolume] 写（防回环），重建路径碰它就是回环源。
     */
    private fun rebuildPlayer() {
        val previous = player
        val position = previous.currentPosition.coerceAtLeast(0L)
        val playWhenReady = previous.playWhenReady
        previous.removeListener(listener)
        previous.release()
        // 旧 enhancer 绑在旧播放器的 audio session 上：先丢掉，applyBoost 会给新 session 重新懒建
        releaseLoudness()
        player = buildPlayer(mode)
        playerView?.setPlayer(player)
        // 按当前增益把音量写回新播放器（本轮审计顺带修：原先重建后音量/增益都留在默认值）
        player.volume = playerGain.coerceAtMost(1f)
        applyBoost(playbackVolume)
        val current = media
        if (current == null) {
            _state.value = EngineState.Idle
            return
        }
        player.setMediaItem(buildMediaItem(current))
        player.setPlaybackParameters(PlaybackParameters(playbackSpeed))
        player.prepare()
        if (position > 0L) player.seekTo(position)
        player.playWhenReady = playWhenReady
        _state.value = EngineState.Preparing
    }

    private fun buildMediaItem(src: MediaSourceRef): MediaItem {
        val builder = MediaItem.Builder()
            .setUri(src.uri)
            .setMediaId(src.path)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(src.displayName)
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .build(),
            )
        return builder.build()
    }

    private fun clampPosition(positionMs: Long): Long {
        val duration = durationMs()
        val nonNegative = positionMs.coerceAtLeast(0L)
        return if (duration > 0L) nonNegative.coerceAtMost(duration) else nonNegative
    }

    private fun describeError(error: PlaybackException): String = when (error.errorCode) {
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        -> "本机解码器无法解码该媒体（" + error.errorCodeName + "），可在播放页切到强制软解重试"

        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> "文件不存在或已被移走（" + error.errorCodeName + "）"
        PlaybackException.ERROR_CODE_IO_NO_PERMISSION -> "没有读取权限（" + error.errorCodeName + "）"
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED -> "连不上远端（" + error.errorCodeName + "）"
        else -> "播放失败：" + error.errorCodeName
    }

    /** [ResizeMode] → Media3 的 AspectRatioFrameLayout 档位。 */
    private fun ResizeMode.toMedia3ResizeMode(): Int = when (this) {
        ResizeMode.FIT -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        ResizeMode.CROP -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        ResizeMode.STRETCH -> AspectRatioFrameLayout.RESIZE_MODE_FILL
        // Media3 没有「原始尺寸」档，退化为适应屏幕（LibVLC 侧才有 SURFACE_ORIGINAL）
        ResizeMode.ORIGINAL -> AspectRatioFrameLayout.RESIZE_MODE_FIT
    }

    private companion object {
        const val TAG = "engine"
    }
}
