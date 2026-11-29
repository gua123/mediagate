package io.github.gua123.mediagate.media.engine

import kotlin.math.cbrt
import kotlin.math.log10
import kotlin.math.roundToInt

/**
 * App 音量倍率 → （系统媒体音量档位、播放器自身增益）的一次换算结果（2026-11-28，需求 A）。
 *
 * 口径（用户原话）：「app 中将声音调整到 100% 时，手机本身音量应该也调整到 100%，
 * app 中多出的 100% 应该是纯音量增强，现在的版本是 app 中 200% 但手机音量可以调整为 20%
 * 并不是最大的音量。」
 *
 * 也就是（**手势路径**的口径）：**App 100% = 系统媒体音量最大**；0~100% 的响度全部由系统媒体音量
 * 承载（播放器自身增益恒为 1.0，不再额外放大），超过 100% 的部分才是纯增益。恢复路径不写系统音量，
 * 增益 = App 倍率本身（可 < 1），见 [AudioVolumePlanner.gainOnly]。
 *
 * 为什么把这一步抽成纯函数：两个内核（[ExoPlayerEngine] / [VlcEngine]）里都是 Android 运行时，
 * JVM 单测碰不到；换算规则与防抖判据放在这里，才能被 [AudioVolumeRouteTest] 钉住。
 */
data class AudioVolumeRoute(
    /**
     * 要写给 `AudioManager.setStreamVolume(STREAM_MUSIC, ...)` 的档位。
     * 等于 [NO_SYSTEM_WRITE] 表示「拿不到系统上限，这次别碰系统音量」。
     */
    val systemIndex: Int,
    /**
     * 播放器自身增益（0..2）：1.0 = 原样输出。
     * Media3 侧写 `player.volume`（>1 的部分由 LoudnessEnhancer 承载，见 [ExoPlayerEngine]）；
     * LibVLC 侧要先换成它自己的刻度（立方，见 [AudioVolumePlanner.vlcVolumePercent]）再写 `player.volume`。
     */
    val playerGain: Float,
) {
    companion object {
        /** [systemIndex] 的哨兵值：不写系统音量（退化路径，见 [AudioVolumePlanner.plan]）。 */
        const val NO_SYSTEM_WRITE = -1
    }
}

/**
 * 音量路由的纯函数集合（2026-11-28，需求 A）。
 *
 * 全是纯逻辑：不碰 AudioManager、不碰播放器，JVM 单测能直接跑（见 [AudioVolumeRouteTest]）。
 */
object AudioVolumePlanner {

    /**
     * 把 App 音量倍率换算成「系统媒体音量档位 + 播放器自身增益」。
     *
     * 规则：
     * - `systemMax <= 0`（拿不到上限，例如 AudioManager 还没就绪）：**不动系统音量**
     *   （[AudioVolumeRoute.NO_SYSTEM_WRITE]），增益退回旧语义 = v，保证退化时 App 里的刻度仍能调响度；
     * - v ≤ 1：`index = round(v × systemMax)`，增益 **1.0**（响度交给系统媒体音量）；
     * - v > 1：`index = systemMax`，增益 = v（1.0~2.0 的纯增益；200% = 6.02 dB，Media3 侧按毫贝下发，
     *   见 [boostMillibels]）。
     *
     * 非法输入与 [PlayerEngine.sanitizeVolume] 同口径：NaN 当 1.0，越界夹到 0..[PlayerEngine.MAX_VOLUME]。
     *
     * >100% 的部分落到 Media3 时还要换成**毫贝**，见 [boostMillibels]（2026-11-28 修量纲）。
     */
    fun plan(appVolume: Float, systemMax: Int): AudioVolumeRoute {
        val v = PlayerEngine.sanitizeVolume(appVolume)
        if (systemMax <= 0) return AudioVolumeRoute(AudioVolumeRoute.NO_SYSTEM_WRITE, v)
        if (v > 1f) return AudioVolumeRoute(systemMax, v)
        val index = (v * systemMax).roundToInt().coerceIn(0, systemMax)
        return AudioVolumeRoute(index, 1f)
    }

    /**
     * **恢复路径的增益口径**：恢复记忆值只写 App 内播放增益，**系统媒体音量与静音状态一律不动**
     * （所以调用方 [PlayerEngine.applyGainOnly] 不得调 [SystemMediaVolume.apply]，连上限都不必读）。
     *
     * 增益**就是 App 倍率本身**（2026-11-29 返工拍板），不是统一 1.0：
     * - v ≤ 1：线性 0..1 —— **0% 恢复即静音**，50% 恢复就是一半振幅；
     * - v > 1：倍率直接交给引擎侧既有换算承载（LibVLC `100·∛v`、Media3 把 `player.volume` 夹到 1.0
     *   再用 LoudnessEnhancer 补毫贝，见 [vlcVolumePercent] / [boostMillibels]）；
     * - 非法/越界与 [PlayerEngine.sanitizeVolume] 同口径：NaN 当 1.0、负数 0、超过 200% 夹到 2.0。
     *
     * 为什么不用 [plan] 的 `playerGain`：那个口径的前提是「系统音量已经由这次操作写到位」，而恢复路径
     * 不写系统音量——照搬会让 App 里 0~100% 在恢复后全部变成 1.0（0% 不静音、50% 不衰减），
     * App 内音量在恢复路径上形同失效。反之，恢复路径也**不沿用** `systemIndex`：进播放页/换内核就替
     * 用户改系统媒体音量（乃至解静音）是 2026-11-29 的真机缺陷（系统音量被拉到 150/150）。
     */
    fun gainOnly(appVolume: Float): Float {
        // 就是 App 倍率（夹到 0..200%）；>100% 的换算留给各内核，见类注释
        return PlayerEngine.sanitizeVolume(appVolume)
    }

    /**
     * 防抖判据（纯函数，便于单测）：同样的系统档位不重复写。
     *
     * 为什么需要：右侧上下滑是一帧一次的连续手势，一次滑动会把
     * [PlayerEngine.applyGainAndSystemVolume] 调几十次；
     * 每次都 `setStreamVolume` 等于把音量键按住不放，既刷 binder，也会和系统的音量 UI 抢节奏。
     *
     * [previousIndex] 为 null 表示本实例还没写过；[AudioVolumeRoute.NO_SYSTEM_WRITE] 永远不写。
     */
    fun shouldWriteSystemIndex(previousIndex: Int?, route: AudioVolumeRoute): Boolean =
        route.systemIndex != AudioVolumeRoute.NO_SYSTEM_WRITE && route.systemIndex != previousIndex

    /**
     * 播放器自身增益的最终取值（2026-11-28）。
     *
     * [systemRouted] = 系统音量真的落到了这次算出来的档位：
     * - true ⇒ 用 [AudioVolumeRoute.playerGain]（≤100% 恒 1.0，响度全交给系统媒体音量）；
     * - false（没权限/免打扰/拿不到上限/写失败）⇒ 退回旧语义 = App 倍率，
     *   否则 App 里 0~100% 就成了点不动的假刻度。
     *
     * 抽成纯函数的原因：两个内核都要这段判断，而「内核里 if/else 各写一份」正是这次审计
     * 抓到的漂移风险（播放器增益与系统音量对不上）。
     */
    fun playerGain(route: AudioVolumeRoute, systemRouted: Boolean, appVolume: Float): Float =
        if (systemRouted) route.playerGain else PlayerEngine.sanitizeVolume(appVolume)

    /**
     * 100% 以上的部分 → [android.media.audiofx.LoudnessEnhancer] 的增益，单位是**毫贝（mB）**。
     *
     * 量纲（2026-11-28 审计修正）：`LoudnessEnhancer.setTargetGain(int)` 收的是 mB（1 dB = 100 mB），
     * 换算 = `20·log10(v) dB × 100 = 2000·log10(v) mB`。
     *
     * 旧实现漏了 ×100：v=2 时把 6.02 dB 当成 6 mB（≈0.06 dB）下发，**200% 在 Media3 路径上等于没增强**。
     * 现在：v=1.5 → 352 mB（3.52 dB）；v=2 → 602 mB（6.02 dB）。
     */
    fun boostMillibels(appVolume: Float): Int {
        val v = PlayerEngine.sanitizeVolume(appVolume)
        if (v <= 1f) return 0
        return (2000.0 * log10(v.toDouble())).roundToInt()
    }

    /**
     * 播放器增益 → LibVLC `player.volume` 的百分比（0..200）。**LibVLC 3.7.7 的刻度是立方，不是线性。**
     *
     * 证据（org.videolan.android:libvlc-all:3.7.7，arm64-v8a/libvlc.so，未 strip 符号）：
     * - `Java_org_videolan_libvlc_MediaPlayer_setVolume`@0xe240（libvlcjni.so）原样转发给
     *   `libvlc_audio_set_volume`；
     * - `libvlc_audio_set_volume`@0xe1e8dc 把 int 百分比 ×0.01f（常量 0x3c23d70a）变成 0..2.0 的
     *   **线性比值**再交给 `aout_VolumeSet`（只有 <0 报 "Volume out of range"，没有上限夹取）；
     * - audiotrack 模块 Open 把 `VolumeSet` 装进 `aout->volume_set`（`stp x8,x9,[x19,#0x60]`@0x115f88c），
     *   该函数在 0x1161668：`fmul s2,s0,s0` + `fmul s2,s2,s0` = v³；
     *   `fcsel` 把**硬件**音量夹到 1.0，v³ 作为 gain 交给 `aout_GainRequest`（或
     *   DynamicsProcessing 的 `20·log10(v³)` = 200% 时 +18.06 dB）。
     *
     * 所以同一个"倍数"在两个内核里的刻度不同：Media3 的 LoudnessEnhancer 是线性幅度（200% = 602 mB
     * = 6.02 dB），LibVLC 的百分比是立方（200% → 8 倍 = 18.06 dB）。要让两个内核响度一致，必须下发
     * `100·∛gain`：200% → 126%，1.26³ = 2.00。
     *
     * ≤100% 不能开立方：那一段 LibVLC 走 AudioTrack 硬件音量，本身就是线性的（`fcsel` 直接传 v），
     * 开立方会把 50% 变成 -2.6 dB（而不是 -6 dB）。所以这里是分段函数，且保持 100% → 100。
     *
     * 取整到整数百分比带来的幅度误差 ≤1.3%（约 0.1 dB），可接受；不要为了它去改 player.volume 的类型。
     */
    fun vlcVolumePercent(gain: Float): Int {
        val g = PlayerEngine.sanitizeVolume(gain)
        val percent = if (g <= 1f) g * 100.0 else 100.0 * cbrt(g.toDouble())
        return percent.roundToInt().coerceIn(0, 200)
    }
}
