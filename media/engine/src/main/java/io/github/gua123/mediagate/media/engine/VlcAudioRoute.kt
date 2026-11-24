package io.github.gua123.mediagate.media.engine

import android.media.AudioDeviceInfo

/**
 * 蓝牙（含 BLE）音频输出路由的判定与文案（2026-11-25）。
 *
 * 为什么单独拆一层：VlcEngine 里有三处要用同一套判据——
 * 1. **起播预热**：路由是蓝牙时，早于耳机链路就绪建 aout 容易没声，要先等一会儿再 play；
 * 2. **设备回调**：只有路由变成蓝牙才值得重建音频输出（外放↔有线不需要）；
 * 3. **诊断行**：「路由 蓝牙A2DP」比「路由 8」有用。
 *
 * 三处各写一份 `when (type)` 迟早会漂移，所以收在这里。全是纯函数，
 * `AudioDeviceInfo.TYPE_*` 是编译期常量，JVM 单测里不会碰到 android 桩方法（见 VlcAudioRouteTest）。
 */
object VlcAudioRoute {

    /**
     * 显式钉住 Android 的 AudioTrack 音频输出模块。
     *
     * 依据（javap 核对 libvlc-all-3.7.7 的 LibVLC 构造器）：库会先扫描调用方传进来的选项，
     * 只有当**没人**传 `--aout=` 时才自己按 `HWDecoderUtil.getAudioOutputFromDevice()` 猜
     * （只有 Amazon 机型猜 opensles，其余都猜 android_audiotrack）。我们显式传值 ⇒ 库不会覆盖。
     */
    const val AOUT_ANDROID_AUDIOTRACK = "android_audiotrack"

    /**
     * 蓝牙起播预热时长。
     *
     * 依据：VLC 上游 MR !9669（4.x）为蓝牙加了「起播前等 aout 就绪」的逻辑，Classic 300 ms / LE 100 ms；
     * 3.7.7 没有这份逻辑。数值直接沿用上游，不自己拍脑袋定。
     */
    const val WARMUP_CLASSIC_MS = 300L

    /** BLE（LE Audio）链路建立比 Classic 快，上游用 100 ms。 */
    const val WARMUP_LE_MS = 100L

    /** 是否蓝牙输出（Classic + LE + 助听器）。 */
    fun isBluetooth(type: Int): Boolean = when (type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
        AudioDeviceInfo.TYPE_BLE_HEARING_AID,
        AudioDeviceInfo.TYPE_HEARING_AID,
        -> true

        else -> false
    }

    /** 是否 BLE 路由（决定预热时长）。 */
    fun isBluetoothLe(type: Int): Boolean = when (type) {
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
        AudioDeviceInfo.TYPE_BLE_HEARING_AID,
        -> true

        else -> false
    }

    /** 该路由类型起播前要等多久（非蓝牙 = 不等）。 */
    fun warmupDelayMs(type: Int): Long = when {
        !isBluetooth(type) -> 0L
        isBluetoothLe(type) -> WARMUP_LE_MS
        else -> WARMUP_CLASSIC_MS
    }

    /** 路由类型 → 诊断文案（中文，直接进 metricsLine / 日志）。 */
    fun label(type: Int?): String = when (type) {
        null -> "未知"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "外放"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "听筒"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "有线耳麦"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "有线耳机"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB耳机"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "蓝牙A2DP"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "蓝牙SCO"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "蓝牙LE耳机"
        AudioDeviceInfo.TYPE_BLE_SPEAKER -> "蓝牙LE音箱"
        AudioDeviceInfo.TYPE_BLE_HEARING_AID -> "蓝牙LE助听器"
        AudioDeviceInfo.TYPE_HEARING_AID -> "助听器"
        else -> "类型" + type
    }
}
