package io.github.gua123.mediagate.media.engine

import android.view.View
import kotlinx.coroutines.flow.StateFlow

/**
 * 统一播放内核抽象（plan 4.6 `PlayerEngine` 草案 + R9/R10）。
 *
 * 草案里的 13 个动作原样实现：setMedia / prepare / play / pause / seekTo / setSpeed /
 * setResizeMode / setDecoderMode / positionMs / durationMs / subtitles / videoView / release，
 * 外加任务要求的 [kind] 与 [state]。
 *
 * **比草案多出来的 5 个只读访问器**（[isPlaying] / [speed] / [decoderMode] / [resizeMode] /
 * [currentMedia]）：R9 要求「换内核后位置、倍速、字幕保持」，切换器必须在释放旧内核**之前**
 * 把当前状态读出来，否则只能靠上层记账（一旦内核内部改了状态就对不上）。它们都只读、无语义副作用。
 *
 * 线程约定：所有方法都在主线程调用（Media3 / LibVLC 都要求），实现内部不得做阻塞 IO；
 * 数据层的挂起 API 由数据源/代理在各自的后台线程桥接。
 *
 * 生命周期：[release] 之后本实例不可再用；[state] 会回到 [EngineState.Idle]。
 */
interface PlayerEngine {

    /** 内核种类（R9：同一视频在两者间切换）。 */
    val kind: EngineKind

    /** 状态机（UI 只依赖它，不依赖内核私有事件）。 */
    val state: StateFlow<EngineState>

    /** 当前是否在播（切换内核时要恢复播放状态）。 */
    val isPlaying: Boolean

    /** 当前倍速（切换内核时要恢复）。 */
    val speed: Float

    /** 当前解码模式（R10；切换内核时要恢复）。 */
    val decoderMode: DecoderMode

    /** 当前画面缩放模式（切换内核时要恢复）。 */
    val resizeMode: ResizeMode

    /** 当前播放源；未装载时为 null。 */
    val currentMedia: MediaSourceRef?

    /**
     * 本内核的能力（见 [EngineCapabilities]）。
     *
     * 默认全支持 —— 旧内核不需要声明；新内核（自研引擎）覆盖成**如实的子集**，
     * 让上层能在切换前给用户一句中文说明，而不是切过去发现"点了没反应"。
     */
    val capabilities: EngineCapabilities get() = EngineCapabilities.ALL

    /** 装载媒体（不自动起播，按 plan 草案语义：setMedia → prepare → play）。 */
    fun setMedia(src: MediaSourceRef)

    /** 准备（打开解码器/缓冲）。 */
    fun prepare()

    /** 播放。 */
    fun play()

    /** 暂停。 */
    fun pause()

    /** 定位到 [positionMs]（R4 拖拽 seek）。 */
    fun seekTo(positionMs: Long)

    /** 设置倍速（与 plan 草案一致，非法值由实现夹取）。 */
    fun setSpeed(x: Float)

    /** 设置画面缩放模式。 */
    fun setResizeMode(mode: ResizeMode)

    /** 设置解码模式（R10；可触发内核内部重建，见各实现注释）。 */
    fun setDecoderMode(mode: DecoderMode)

    /**
     * 视频输出挂载点（Compose 里用 AndroidView 挂上去）。
     *
     * Media3 返回内部懒建的 PlayerView；LibVLC 返回外部传入的 SurfaceView/TextureView。
     * 返回 null 表示当前没有可用画面（例如 VLC 还没 attach 视图）。
     */
    fun videoView(): View?

    /**
     * **音量倍率**（2026-10-03 用户要求：「右侧上下为调整音量，同时增加音量上限为 200%」）。
     *
     * 口径（2026-11-28 需求 A 修正，用户原话：「app 中将声音调整到 100% 时，手机本身音量应该
     * 也调整到 100%，app 中多出的 100% 应该是纯音量增强」）：
     * - **App 100% = 系统媒体音量最大**；0~100% 的响度全部由系统媒体音量承载，
     *   播放器自身增益恒为 1.0（不再额外放大）；
     * - 100%~200% 把系统媒体音量钉在最大，多出来的部分才是纯增益（200% = 6.02 dB；
     *   Media3 侧按**毫贝**下发，见 [AudioVolumePlanner.boostMillibels]）。
     *
     * 以上是**用户手势路径**（[applyGainAndSystemVolume]）的口径；**恢复路径**（[applyGainOnly]）
     * 不写系统音量，增益 = App 倍率本身——可以 < 1（0% 即静音、50% 即一半振幅）。
     *
     * 换算（含「拿不到系统音量上限」的退化）见 [AudioVolumePlanner]；落系统音量见 [SystemMediaVolume]。
     * 旧口径（0~100% 压在播放器自身音量上）会出现「App 200% 而手机音量只有 20%」——听起来并不响，
     * 这正是需求 A 要修的现象。
     */
    val volume: Float

    /**
     * **只写 App 内播放增益**（恢复路径专用，2026-11-29 真机缺陷修）。
     *
     * 恢复路径 = 建内核 / 换内核 / 恢复记忆值：这里只把**App 倍率本身**写成播放器增益
     * （口径见 [AudioVolumePlanner.gainOnly]：0% 即静音、50% 就是一半振幅、>100% 由内核侧换算承载；
     * LibVLC 写 `player.volume`，Media3 写 `player.volume` + LoudnessEnhancer），
     * **绝不写系统媒体音量，也绝不解静音**。
     *
     * 为什么单独开一个入口：进播放页把系统音量按记忆值拉到最大档、还顺手解除静音，
     * 是用户明确不能接受的行为（"实测把系统音量拉到 150/150"）。系统媒体音量只有一个合法的写者——
     * 用户手势路径（[applyGainAndSystemVolume]）。
     *
     * 实现内部把 [volume] 夹到 0..[MAX_VOLUME]；[volume] 属性与持久化的 App 倍率语义不变。
     */
    fun applyGainOnly(volume: Float)

    /**
     * **写 App 内播放增益，并按 App 音量联动系统媒体音量**（用户手势专用）。
     *
     * 只有用户主动拖动音量（右侧上下滑）才会走到这里：按 [AudioVolumePlanner] 的口径
     * 「App 100% = 系统媒体音量最大」，把系统媒体音量档位一起写下去（防抖 + 防回环见
     * [SystemMediaVolume]）。恢复路径一律用 [applyGainOnly]，不得借用这个入口。
     */
    fun applyGainAndSystemVolume(volume: Float)

    /**
     * 内核自己记的"这次播放"指标（一行中文，可直接显示）；null = 这个内核不提供。
     *
     * 默认 null ⇒ 旧内核不用改。诊断卡把它显示出来，用户截图就能给出
     * "起播多慢 / 卡了几次 / 音画偏多少"的第一手数据（网络加载方案 P0.4）。
     */
    fun metricsLine(): String? = null

    /** 当前播放位置（毫秒）。 */
    fun positionMs(): Long

    /** 媒体总时长（毫秒）；未知返回 0。 */
    fun durationMs(): Long

    /**
     * App 从后台回前台：视频 Surface 可能已被系统销毁，重新挂一次输出。
     * 默认空实现（Media3 的 PlayerView 自己处理）；LibVLC 需要显式 detach/attach。
     */
    fun recoverVideoOutput() = Unit

    /** 释放所有资源（幂等）。 */
    fun release()

    companion object {

        /** 音量上限倍率：200%（用户要求）。 */
        const val MAX_VOLUME: Float = 2f

        /** 音量倍率夹到合法范围（NaN/负数一律当 0）。 */
        fun sanitizeVolume(value: Float): Float = when {
            value.isNaN() -> 1f
            value <= 0f -> 0f
            value > MAX_VOLUME -> MAX_VOLUME
            else -> value
        }
    }
}
