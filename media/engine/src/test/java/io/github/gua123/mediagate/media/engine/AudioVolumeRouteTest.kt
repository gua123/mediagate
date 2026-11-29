package io.github.gua123.mediagate.media.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * App 音量语义（2026-11-28，需求 A）的纯函数护栏：**App 100% = 系统媒体音量最大**，
 * 0~100% 由系统媒体音量承载（播放器增益恒 1.0），超过 100% 才是纯增益。
 *
 * 为什么盯这一层：内核里的 AudioManager / player.volume 都是 Android 运行时，JVM 单测碰不到；
 * 换算与防抖都收在 [AudioVolumePlanner]，这里把口径钉死，日后改内核实现时不会悄悄把语义改回
 * 「App 200% 而手机音量只有 20%」。
 */
class AudioVolumeRouteTest {

    /** 本机实测（Xiaomi 澎湃 OS）：STREAM_MUSIC 上限 150 档。 */
    private val max = 150

    @Test
    fun 满音量等于系统最大且播放器不再放大() {
        val route = AudioVolumePlanner.plan(1f, max)
        assertEquals("App 100% 必须落在系统音量最大档", max, route.systemIndex)
        assertEquals("App 100% 时播放器增益必须回到 1.0（不能两边一起放大）", 1f, route.playerGain, 1e-6f)
    }

    @Test
    fun 半音量走系统音量的一半且播放器不再放大() {
        val route = AudioVolumePlanner.plan(0.5f, max)
        assertEquals(75, route.systemIndex)
        assertEquals(1f, route.playerGain, 1e-6f)
    }

    @Test
    fun 静音对应系统音量零档() {
        val route = AudioVolumePlanner.plan(0f, max)
        assertEquals(0, route.systemIndex)
        assertEquals(1f, route.playerGain, 1e-6f)
    }

    @Test
    fun 百分之一百五十是纯增益且系统音量已到顶() {
        val route = AudioVolumePlanner.plan(1.5f, max)
        assertEquals(max, route.systemIndex)
        assertEquals(1.5f, route.playerGain, 1e-6f)
    }

    @Test
    fun 百分之二百是纯增益且系统音量已到顶() {
        val route = AudioVolumePlanner.plan(2f, max)
        assertEquals(max, route.systemIndex)
        assertEquals(2f, route.playerGain, 1e-6f)
    }

    @Test
    fun 非法与越界输入按旧口径夹取() {
        // NaN 当 1.0（与 PlayerEngine.sanitizeVolume 同口径）
        val nan = AudioVolumePlanner.plan(Float.NaN, max)
        assertEquals(max, nan.systemIndex)
        assertEquals(1f, nan.playerGain, 1e-6f)

        // 负数夹到 0
        val negative = AudioVolumePlanner.plan(-1f, max)
        assertEquals(0, negative.systemIndex)
        assertEquals(1f, negative.playerGain, 1e-6f)

        // 超过 200% 夹到 2.0
        val over = AudioVolumePlanner.plan(3f, max)
        assertEquals(max, over.systemIndex)
        assertEquals(2f, over.playerGain, 1e-6f)
    }

    @Test
    fun 系统音量上限拿不到时退化回旧语义() {
        // 拿不到上限（0 / 负数）→ 不写系统音量（哨兵值），增益 = App 倍率，刻度仍然能调响度
        val zero = AudioVolumePlanner.plan(1.5f, 0)
        assertEquals(AudioVolumeRoute.NO_SYSTEM_WRITE, zero.systemIndex)
        assertEquals(1.5f, zero.playerGain, 1e-6f)

        val negative = AudioVolumePlanner.plan(0.5f, -3)
        assertEquals(AudioVolumeRoute.NO_SYSTEM_WRITE, negative.systemIndex)
        assertEquals(0.5f, negative.playerGain, 1e-6f)

        val clamped = AudioVolumePlanner.plan(3f, 0)
        assertEquals(-1, clamped.systemIndex)
        assertEquals(2f, clamped.playerGain, 1e-6f)
    }

    @Test
    fun 档位按四舍五入且不越过上下限() {
        // max=10 便于构造 .5 的边界：0.25×10 = 2.5 → 3（roundToInt 半档向上）
        assertEquals(3, AudioVolumePlanner.plan(0.25f, 10).systemIndex)
        assertEquals(2, AudioVolumePlanner.plan(0.24f, 10).systemIndex)
        // 很小的倍率落在 0 档，但不能为负
        assertEquals(0, AudioVolumePlanner.plan(0.01f, 10).systemIndex)
        assertEquals(10, AudioVolumePlanner.plan(1f, 10).systemIndex)
    }

    /**
     * 恢复路径的增益口径（**2026-11-29 返工拍板**）：增益**就是 App 倍率本身**。
     *
     * 恢复路径不写系统音量，所以响度必须由它自己承载：0% 恢复即静音、50% 恢复就是一半振幅；
     * >100% 的换算交给内核侧既有刻度（LibVLC 立方 / Media3 毫贝）。
     */
    @Test
    fun 恢复路径的增益就是App倍率() {
        assertEquals("0% 恢复即静音", 0f, AudioVolumePlanner.gainOnly(0f), 1e-6f)
        assertEquals(0.25f, AudioVolumePlanner.gainOnly(0.25f), 1e-6f)
        assertEquals("50% 恢复就是一半振幅", 0.5f, AudioVolumePlanner.gainOnly(0.5f), 1e-6f)
        assertEquals(1f, AudioVolumePlanner.gainOnly(1f), 1e-6f)
        assertEquals("150% 的纯增益", 1.5f, AudioVolumePlanner.gainOnly(1.5f), 1e-6f)
        assertEquals(2f, AudioVolumePlanner.gainOnly(2f), 1e-6f)
    }

    /**
     * 扫点：增益必须**随 App 倍率变化**，不能是常量 1.0。
     *
     * 旧实现（`plan(...).playerGain`）在 v≤1 时恒 1.0 —— App 记 0% 进播放页不静音、记 50% 不衰减，
     * App 内音量在恢复路径上形同失效。这里把那条缺陷钉死：每个点都等于 v，且 0.5 处明确不是 1.0。
     */
    @Test
    fun 恢复增益必须随App倍率变化不能是常量() {
        for (v in listOf(0f, 0.1f, 0.25f, 0.5f, 0.75f, 1f)) {
            assertEquals("gainOnly($v) 必须等于 $v 本身", v, AudioVolumePlanner.gainOnly(v), 1e-6f)
        }
        assertNotEquals(
            "50% 处绝不能是 1.0（旧口径的缺陷点）",
            1f,
            AudioVolumePlanner.gainOnly(0.5f),
            1e-6f,
        )
    }

    @Test
    fun 恢复增益的非法与越界输入按sanitize口径夹取() {
        assertEquals("NaN 当 100%", 1f, AudioVolumePlanner.gainOnly(Float.NaN), 1e-6f)
        assertEquals("超过 200% 夹到 2.0", 2f, AudioVolumePlanner.gainOnly(3f), 1e-6f)
        assertEquals("负数夹到 0（恢复即静音）", 0f, AudioVolumePlanner.gainOnly(-1f), 1e-6f)
    }

    /**
     * 互证：恢复路径在 VLC 侧的幅度还原 —— gainOnly(2) = 2.0，而下发百分比是 126（1.26³ ≈ 2）。
     * 也就是「App 200% 的记忆值恢复后仍然响 2 倍」，与手势路径同响度。
     */
    @Test
    fun 恢复增益在LibVLC侧还原成同样的两倍幅度() {
        val gain = AudioVolumePlanner.gainOnly(2f)
        assertEquals(2f, gain, 1e-6f)
        val percent = AudioVolumePlanner.vlcVolumePercent(gain)
        assertEquals("LibVLC 立方刻度：200% → 126", 126, percent)
        assertEquals("按立方回推的幅度必须回到 2 倍", 2.0, Math.pow(percent / 100.0, 3.0), 0.04)
    }

    @Test
    fun 同档位不重复写系统音量() {
        val half = AudioVolumePlanner.plan(0.5f, max)
        assertTrue("第一次必须写", AudioVolumePlanner.shouldWriteSystemIndex(null, half))
        assertFalse("同一档位（防抖）不该再写", AudioVolumePlanner.shouldWriteSystemIndex(75, half))

        val louder = AudioVolumePlanner.plan(0.6f, max)
        assertEquals(90, louder.systemIndex)
        assertTrue("档位变了就要写", AudioVolumePlanner.shouldWriteSystemIndex(75, louder))

        val degraded = AudioVolumePlanner.plan(0.6f, 0)
        assertFalse(
            "拿不到上限（哨兵值）时永远不写系统音量",
            AudioVolumePlanner.shouldWriteSystemIndex(null, degraded),
        )
    }

    /**
     * 播放器增益的最终取值（两个内核共用这一份判断）：
     * 系统音量就位 ⇒ 路由给的纯增益；写不进去 ⇒ 退回 App 倍率。
     */
    @Test
    fun 播放器增益由路由决定且系统写不进去时退化成App倍率() {
        assertEquals(
            "系统音量就位时 ≤100% 播放器恒 1.0（响度归系统音量）",
            1f,
            AudioVolumePlanner.playerGain(AudioVolumePlanner.plan(0.5f, max), true, 0.5f),
            1e-6f,
        )
        assertEquals(
            "系统音量就位时 >100% 才是纯增益",
            1.5f,
            AudioVolumePlanner.playerGain(AudioVolumePlanner.plan(1.5f, max), true, 1.5f),
            1e-6f,
        )
        assertEquals(
            "系统音量写不进去时退回旧语义 = App 倍率（否则刻度点不动）",
            0.5f,
            AudioVolumePlanner.playerGain(AudioVolumePlanner.plan(0.5f, max), false, 0.5f),
            1e-6f,
        )
        assertEquals(
            "退化路径下 >100% 仍按 App 倍率",
            2f,
            AudioVolumePlanner.playerGain(AudioVolumePlanner.plan(2f, 0), false, 2f),
            1e-6f,
        )
    }

    /**
     * Media3 软件增益的量纲（2026-11-28 审计修）：`LoudnessEnhancer.setTargetGain(int)` 收的是**毫贝**。
     *
     * 换算：`20·log10(v) dB × 100 = 2000·log10(v) mB`。旧实现漏了 ×100，200% 只有 6 mB ≈ 0.06 dB。
     */
    @Test
    fun 软件增益按毫贝换算() {
        assertEquals("100% 不增强", 0, AudioVolumePlanner.boostMillibels(1f))
        assertEquals("50% / 静音都不增强（响度归系统音量）", 0, AudioVolumePlanner.boostMillibels(0.5f))
        assertEquals("0 也是 0", 0, AudioVolumePlanner.boostMillibels(0f))
        assertEquals("NaN 当 100%，不增强", 0, AudioVolumePlanner.boostMillibels(Float.NaN))
        assertEquals("150% = 3.52 dB = 352 mB", 352, AudioVolumePlanner.boostMillibels(1.5f))
        assertEquals("200% = 6.02 dB = 602 mB", 602, AudioVolumePlanner.boostMillibels(2f))
        assertEquals("超过 200% 夹到 2.0（同样 602 mB）", 602, AudioVolumePlanner.boostMillibels(3f))
    }

    /**
     * LibVLC 侧的量纲（2026-11-29 审计）：`player.volume` 的刻度是**立方**，不是线性百分比。
     *
     * 依据（libvlc-all 3.7.7 的 arm64 libvlc.so，audiotrack 模块 VolumeSet@0x1161668）：
     * `volume > 1` 时 `gain = v³`、硬件音量夹到 1.0；即 200% 是 8 倍（+18.06 dB），
     * 而 Media3 的 LoudnessEnhancer 200% 只有 602 mB（+6.02 dB）。直接写 200 会让 VLC 比 Media3
     * 响 12 dB 且满幅素材必削波，所以下发前要换成 `100·∛gain`（200% → 126）。
     */
    @Test
    fun LibVLC刻度是立方所以二百百分比只下发一百二十六() {
        assertEquals("100% 必须原样（两个刻度的唯一重合点）", 100, AudioVolumePlanner.vlcVolumePercent(1f))
        assertEquals("200% → 100·∛2 = 126（不是 200）", 126, AudioVolumePlanner.vlcVolumePercent(2f))
        assertEquals("125% → 100·∛1.25 = 108", 108, AudioVolumePlanner.vlcVolumePercent(1.25f))
        assertEquals("150% → 100·∛1.5 = 114", 114, AudioVolumePlanner.vlcVolumePercent(1.5f))
        assertEquals("≤100% 保持线性（那段走 AudioTrack 硬件音量，本身就线性）", 50, AudioVolumePlanner.vlcVolumePercent(0.5f))
        assertEquals("静音就是 0 档", 0, AudioVolumePlanner.vlcVolumePercent(0f))
        assertEquals("NaN 当 100%（与 sanitizeVolume 同口径）", 100, AudioVolumePlanner.vlcVolumePercent(Float.NaN))
        assertEquals("超过 200% 先夹到 2.0，再开立方（仍是 126）", 126, AudioVolumePlanner.vlcVolumePercent(3f))
    }

    /**
     * 反向验算：把 [AudioVolumePlanner.vlcVolumePercent] 下发的百分比按 libVLC 的实际曲线
     * （>100 立方、≤100 线性）还原成幅度倍数，必须回到目标倍数。
     *
     * 整数百分比的取整误差 ≤1.3%（约 0.1 dB），所以容差取目标值的 2%。
     */
    @Test
    fun LibVLC百分比按立方回推后与目标倍数一致() {
        for (gain in listOf(0.25f, 0.5f, 1f, 1.1f, 1.25f, 1.5f, 1.75f, 2f)) {
            val percent = AudioVolumePlanner.vlcVolumePercent(gain)
            val amplitude = if (percent <= 100) percent / 100.0 else Math.pow(percent / 100.0, 3.0)
            assertEquals(
                "gain=$gain 下发 $percent%，按 libVLC 曲线回推的幅度必须回到 $gain",
                gain.toDouble(),
                amplitude,
                gain.toDouble() * 0.02,
            )
        }
    }

    /** 刻度必须单调：手势往上滑不能反而变小声（含 1.0 这个分段点）。 */
    @Test
    fun LibVLC刻度单调不回头() {
        val percents = listOf(0f, 0.25f, 0.5f, 1f, 1.01f, 1.25f, 1.5f, 1.75f, 2f)
            .map { AudioVolumePlanner.vlcVolumePercent(it) }
        assertEquals(
            "百分比必须随增益单调不减：$percents",
            percents.sorted(),
            percents,
        )
        assertEquals("两端点", listOf(0, 126), listOf(percents.first(), percents.last()))
    }

    /**
     * 两个内核在 200% 处应当同响度：Media3 下发 602 mB（幅度 ×2），LibVLC 下发 126%（1.26³ ≈ ×2）。
     * 这条是本次量纲修正的验收判据——之前是 ×2 vs ×8（12 dB 的落差）。
     */
    @Test
    fun 两个内核在两百百分比处量纲一致() {
        val media3 = Math.pow(10.0, AudioVolumePlanner.boostMillibels(2f) / 2000.0)
        val vlc = Math.pow(AudioVolumePlanner.vlcVolumePercent(2f) / 100.0, 3.0)
        assertEquals("200% 时 Media3 与 LibVLC 的幅度倍数必须一致（±2%）", media3, vlc, media3 * 0.02)
    }
}
