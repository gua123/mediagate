package io.github.gua123.mediagate.media.engine

import android.content.Context
import android.media.AudioManager
import io.github.gua123.mediagate.core.common.AppLog

/**
 * 系统媒体音量（STREAM_MUSIC）的**唯一写入口**（2026-11-28，需求 A）。
 *
 * 为什么要有这一层：
 * 1. 口径变了：App 100% 必须等于「系统媒体音量最大」，系统那一半得由内核去写。
 *    旧版本把 0~100% 全压在播放器自身音量上，于是出现「App 显示 200% 而手机音量只有 20%」——
 *    听起来一点也不响（用户原话，需求 A 的起因）；
 * 2. **不注册任何音量监听，也不拿系统音量反写 App 值**：数据流只有一个方向
 *    （App 手势 → 系统音量）。一旦双向，用户按音量键 → 系统回调 → 写回 App → App 再写系统，
 *    就成了自己跟自己打架的**回环**，音量会跳、会抖、会抢系统音量 UI；
 * 3. **同一档位不重复写**（防抖，判据在 [AudioVolumePlanner.shouldWriteSystemIndex]）：
 *    右侧上下滑是连续手势，一次滑动会调几十次 applyGainAndSystemVolume。
 *
 * 线程：主线程调用（与两个内核的约定一致）。所有 AudioManager 调用都包了 runCatching——
 * 个别机型/免打扰策略会拒绝改音量，此时播放器增益照常生效，不该把播放搞崩。
 */
class SystemMediaVolume(context: Context) {

    private val audioManager: AudioManager? =
        runCatching { context.applicationContext.getSystemService(AudioManager::class.java) }.getOrNull()

    /** 上一次真正写成功的档位；null = 本实例还没写过。 */
    private var lastWrittenIndex: Int? = null

    /** 系统媒体音量上限（本机实测 150）；拿不到返回 0，交给 [AudioVolumePlanner] 走退化路径。 */
    fun maxIndex(): Int = runCatching {
        audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 0
    }.getOrDefault(0)

    /** 按当前 App 音量倍率算路由（读上限 + 纯函数换算）。 */
    fun planFor(appVolume: Float): AudioVolumeRoute = AudioVolumePlanner.plan(appVolume, maxIndex())

    /**
     * 把 [route] 落到系统媒体音量。
     *
     * 返回值 = 「系统音量是否已经处于 route 要求的档位」：
     * - true：真的写了 / 本来就是这个档位（防抖命中）⇒ 播放器按新口径只保留纯增益；
     * - false：[AudioVolumeRoute.NO_SYSTEM_WRITE]（拿不到上限）、没有 AudioManager、或写入抛异常
     *   ⇒ 调用方退回旧语义（增益 = App 倍率），否则 App 里 0~100% 会变成点不动的假刻度。
     *
     * 只有**用户手势**路径（[PlayerEngine.applyGainAndSystemVolume]）会调 apply；恢复路径
     * （建/换内核、恢复记忆值 → [PlayerEngine.applyGainOnly]）只写播放器增益，**绝不写系统音量、
     * 不解静音**（2026-11-29 真机缺陷：恢复记忆值把系统音量拉到 150/150）。
     * duck/焦点/重建管线同样只动播放器增益。
     */
    fun apply(route: AudioVolumeRoute): Boolean {
        if (!AudioVolumePlanner.shouldWriteSystemIndex(lastWrittenIndex, route)) {
            // systemIndex 已经是当前档位（防抖命中）或哨兵值
            return route.systemIndex == lastWrittenIndex
        }
        val manager = audioManager ?: return false
        return runCatching {
            manager.setStreamVolume(AudioManager.STREAM_MUSIC, route.systemIndex, 0)
        }.fold(
            onSuccess = {
                lastWrittenIndex = route.systemIndex
                true
            },
            onFailure = { t ->
                // 没写成功就不记 lastWrittenIndex：下一次手势还会再试
                AppLog.w(
                    TAG,
                    "写系统媒体音量失败（index=" + route.systemIndex + "，播放器增益照常生效）",
                    t,
                )
                false
            },
        )
    }

    private companion object {
        const val TAG = "engine"
    }
}
