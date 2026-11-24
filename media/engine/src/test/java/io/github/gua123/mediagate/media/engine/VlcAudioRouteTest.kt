package io.github.gua123.mediagate.media.engine

import android.media.AudioDeviceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [VlcAudioRoute] 的纯逻辑单测（2026-11-25）。
 *
 * 判据都是"路由类型 → 要不要预热 / 要不要重建"，写错的代价是"蓝牙耳机下要么没声、要么每次插拔都
 * 重载一次媒体"。`AudioDeviceInfo.TYPE_*` 是编译期常量，单测里不会碰到 android 桩方法。
 */
class VlcAudioRouteTest {

    @Test
    fun 蓝牙路由识别() {
        assertTrue(VlcAudioRoute.isBluetooth(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        assertTrue(VlcAudioRoute.isBluetooth(AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertTrue(VlcAudioRoute.isBluetooth(AudioDeviceInfo.TYPE_BLE_HEADSET))
        assertTrue(VlcAudioRoute.isBluetooth(AudioDeviceInfo.TYPE_BLE_SPEAKER))
        assertFalse(VlcAudioRoute.isBluetooth(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        assertFalse(VlcAudioRoute.isBluetooth(AudioDeviceInfo.TYPE_WIRED_HEADPHONES))
        assertFalse(VlcAudioRoute.isBluetooth(AudioDeviceInfo.TYPE_UNKNOWN))
    }

    @Test
    fun 预热时长按链路类型分开() {
        // Classic 300 ms / LE 100 ms：与 VLC 上游 MR !9669 同口径
        assertEquals(VlcAudioRoute.WARMUP_CLASSIC_MS, VlcAudioRoute.warmupDelayMs(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        assertEquals(VlcAudioRoute.WARMUP_LE_MS, VlcAudioRoute.warmupDelayMs(AudioDeviceInfo.TYPE_BLE_HEADSET))
        // 非蓝牙不预热
        assertEquals(0L, VlcAudioRoute.warmupDelayMs(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
    }

    @Test
    fun 路由文案可读() {
        assertEquals("蓝牙A2DP", VlcAudioRoute.label(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        assertEquals("蓝牙LE耳机", VlcAudioRoute.label(AudioDeviceInfo.TYPE_BLE_HEADSET))
        assertEquals("外放", VlcAudioRoute.label(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        assertEquals("未知", VlcAudioRoute.label(null))
        // 没见过的类型也要给出可辨认的文案，不能是空串
        assertEquals("类型999", VlcAudioRoute.label(999))
    }

    @Test
    fun aout模块名就是audiotrack() {
        // 必须与 LibVLC 认的模块名一字不差：写错 → 起播时 aout 建不起来 → 全程没声音
        assertEquals("android_audiotrack", VlcAudioRoute.AOUT_ANDROID_AUDIOTRACK)
    }
}
