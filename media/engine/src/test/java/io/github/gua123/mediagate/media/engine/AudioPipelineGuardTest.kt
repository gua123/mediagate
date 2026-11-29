package io.github.gua123.mediagate.media.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 源码级护栏：**音量与音频焦点不能只写在构造函数里**（2026-11-25 修三个已确认缺陷）。
 *
 * 三个缺陷都是"JVM 单测抓不到、真机才看得见"的那一类：
 * 1. [VlcEngine.rebuildPipeline] 重建 MediaPlayer 后没重写音量 ⇒ 切一次解码档位/换内核，音量跳回 100%；
 *    另外 LibVLC 在音频输出（aout）建立**之前**收到的 setVolume 可能被丢掉 ⇒ 真正开播（Playing 事件）
 *    时还要再写一次。
 * 2. [ExoPlayerEngine] 建 ExoPlayer 时既没设 AudioAttributes/焦点，也没开 `handleAudioBecomingNoisy`
 *    ⇒ 来电不停、拔耳机继续外放。
 * 3. **起播要收敛到一个入口**（2026-11-25 复核补漏）：蓝牙预热原先只写在 [VlcEngine.play] 主路径上，
 *    可真实链路里 Compose 的 AndroidView 是稍后才 attach 的 ⇒ play() 先落进 pendingPlay 分支 return，
 *    真正起播发生在 pendingPlayRunnable / attachLayoutIfReady / retryVideoOutputIfNeeded /
 *    attachSurfaceIfReady 里那些裸 `player.play()` 上，预热一次都跑不到。收敛成 startPlayback() 之后，
 *    护栏还要盯住"没人能再绕过它"。
 *
 * 检查函数**自己也要被测试**（第一例用假源码验证它能取到函数体），否则就是个装饰品——
 * 与 feature/player-video 的 GestureInputKeyGuardTest 同一套路。
 *
 * 4. **App 音量语义（2026-11-28 需求 A）**：App 100% 必须等于系统媒体音量最大，
 *    所以两个内核的**手势入口** `applyGainAndSystemVolume` 里必须写系统媒体音量，且**只有它**能写
 *    （防止与系统反写回环）。
 * 5. **恢复路径不许碰系统音量（2026-11-29 真机缺陷）**：进播放页/换内核恢复记忆值只走
 *    `applyGainOnly`（只写播放器增益）。那条路上一旦出现 `systemVolume.apply` / `setStreamVolume`，
 *    就是"一进播放页把系统音量拉到 150/150、还解静音"的复现。
 */
class AudioPipelineGuardTest {

    private fun source(name: String): String {
        val candidates = listOf(
            File("src/main/java/io/github/gua123/mediagate/media/engine/$name"),
            File("media/engine/src/main/java/io/github/gua123/mediagate/media/engine/$name"),
            File("../media/engine/src/main/java/io/github/gua123/mediagate/media/engine/$name"),
        )
        val file = candidates.firstOrNull { it.exists() }
        assertTrue("找不到 $name 源码，护栏失效（目录结构变了要同步改路径）", file != null)
        return file!!.readText()
    }

    /**
     * 读 :app 的应用清单（权限声明在那边）。
     *
     * 引擎模块没有自己的源码清单（只有构建产物里的合并结果），所以候选路径要往上跳：
     * JVM 单测的工作目录是 media/engine，`../../app/...` 才落到仓库根的 app。
     */
    private fun manifestSource(): String {
        val candidates = listOf(
            File("../../app/src/main/AndroidManifest.xml"),
            File("../app/src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml"),
        )
        val file = candidates.firstOrNull { it.exists() }
        assertTrue("找不到 app/src/main/AndroidManifest.xml，护栏失效（目录结构变了要同步改路径）", file != null)
        return file!!.readText()
    }

    /**
     * 从 [signature]（例如 `private fun rebuildPipeline()`）开始，按花括号配对取回**含最外层括号**的函数体。
     *
     * 取不到就返回 null——调用方断言"取到了"，否则护栏会因为匹配失败而静默通过。
     */
    private fun blockAfter(src: String, signature: String): String? {
        val start = src.indexOf(signature)
        if (start < 0) return null
        // 从签名**起点**找第一个 '{'：签名自带结尾括号时（例如 `Event.Playing -> {`）才取得到正确的那一层
        var i = src.indexOf('{', start)
        if (i < 0) return null
        val from = i
        var depth = 0
        while (i < src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return src.substring(from, i + 1)
                }
            }
            i++
        }
        return null
    }

    @Test
    fun 检查函数本身要取得到函数体() {
        val fake = """
            private fun rebuildPipeline() {
                if (x) { player.volume = 100 }
                resetTo(EngineState.Idle)
            }
        """.trimIndent()
        val body = blockAfter(fake, "private fun rebuildPipeline()")
        assertTrue("按花括号配对要能取到函数体", body != null)
        assertTrue("函数体必须包含内层花括号的内容：$body", body!!.contains("resetTo(EngineState.Idle)"))
        assertTrue("假源码里没有 applyVolumeToPlayer，不该误报", !body.contains("applyVolumeToPlayer"))
    }

    @Test
    fun 重建管线后要把音量写回新播放器() {
        val body = blockAfter(source("VlcEngine.kt"), "private fun rebuildPipeline()")
        assertTrue("VlcEngine 里找不到 rebuildPipeline（护栏失效）", body != null)
        assertTrue(
            "rebuildPipeline 重建 MediaPlayer 后必须调 applyVolumeToPlayer()，" +
                "否则切解码档位/换内核后音量跳回 100%：$body",
            body!!.contains("applyVolumeToPlayer"),
        )
    }

    @Test
    fun 真正开播时再写一次音量() {
        // aout 建立之前的 setVolume 可能被 LibVLC 丢掉 ⇒ Playing 事件里必须补一次
        val body = blockAfter(source("VlcEngine.kt"), "MediaPlayer.Event.Playing -> {")
        assertTrue("VlcEngine 里找不到 Playing 事件分支（护栏失效）", body != null)
        assertTrue("Playing 分支里必须调 applyVolumeToPlayer()：$body", body!!.contains("applyVolumeToPlayer"))
    }

    /**
     * 蓝牙耳机下视频没声音（2026-11-25）的三条护栏。
     *
     * 这三条都属于"JVM 单测抓不到、真机才看得见"的配置项——写漏一个，现象就是"有画面没声音"，
     * 而 logcat 又拿不到（自用 sideload）。
     */
    @Test
    fun LibVLC要显式指定aout模块() {
        val body = blockAfter(source("VlcEngine.kt"), "private fun buildLibVlc(")
        assertTrue("VlcEngine 里找不到 buildLibVlc（护栏失效）", body != null)
        assertTrue(
            "buildLibVlc 必须显式传 --aout=（不传就由库按 SoC 表猜，opensles 在蓝牙路由上更容易开流失败）：$body",
            body!!.contains("--aout="),
        )
    }

    @Test
    fun 要监听音频输出设备变化() {
        val src = source("VlcEngine.kt")
        assertTrue(
            "VlcEngine 必须在 play 时 registerAudioDeviceCallback（蓝牙耳机连上/断开要重建 aout，" +
                "否则旧 AudioTrack 还写往上一个设备 ⇒ 没声音）",
            src.contains("registerAudioDeviceCallback(audioDeviceCallback"),
        )
        assertTrue(
            "注册了就必须在 release 里注销（否则 AudioManager 一直引用已释放的引擎）",
            src.contains("unregisterAudioDeviceCallback(audioDeviceCallback)"),
        )
        assertTrue(
            "设备回调必须走 android.media.AudioDeviceCallback（不是 ACTION_AUDIO_BECOMING_NOISY 那种一次性广播）",
            src.contains(": AudioDeviceCallback()"),
        )
    }

    @Test
    fun 诊断行要带播放器音量与路由() {
        val body = blockAfter(source("VlcEngine.kt"), "override fun metricsLine(): String {")
        assertTrue("VlcEngine 里找不到 metricsLine（护栏失效）", body != null)
        assertTrue(
            "metricsLine 必须读 player.volume（音量被拖到 0 时要一眼看出来）：$body",
            body!!.contains("player.volume"),
        )
        assertTrue("metricsLine 必须写当前路由（判断蓝牙有没有跟上）：$body", body.contains("路由"))
    }

    @Test
    fun ExoPlayer要设音频属性与拔耳机暂停() {
        val src = source("ExoPlayerEngine.kt")
        assertTrue(
            "ExoPlayer 构造必须 setAudioAttributes(...)（来电/抢焦点才会停播、丢焦点才会续播）",
            src.contains("setAudioAttributes("),
        )
        assertTrue(
            "ExoPlayer 构造必须 setHandleAudioBecomingNoisy(true)（拔耳机/蓝牙断开要暂停）",
            src.contains("setHandleAudioBecomingNoisy(true)"),
        )
    }

    // ---------------------------------------------------------------- App 音量语义（2026-11-28 需求 A）

    /**
     * 用户原话（需求 A）：「app 中将声音调整到 100% 时，手机本身音量应该也调整到 100%，
     * app 中多出的 100% 应该是纯音量增强，现在的版本是 app 中 200% 但手机音量可以调整为 20%
     * 并不是最大的音量。」
     *
     * 落到代码就是：两个内核的**手势入口** `applyGainAndSystemVolume` 都必须**先写系统媒体音量**
     * （口径由 [AudioVolumePlanner] 换算），播放器增益必须**由路由算出来**
     * （[AudioVolumePlanner.playerGain]），而这份系统写入**只允许**出现在这个入口里——焦点 duck /
     * 重建管线 / Playing 补写 / 恢复记忆值（`applyGainOnly`）那些非手势路径只能动播放器增益，
     * 否则就是「App 写系统音量 → 系统回调 → 再写回 App」的回环源。
     *
     * 2026-11-28 审计补强：断言一律走 [codeOnly]（剥注释与字符串）。裸 `contains` 太容易被
     * 注释里的一句 `systemVolume.apply(...)` 骗绿，也抓不到「按钮没接线」这类真回归。
     */
    @Test
    fun 两个内核的手势入口既要写系统音量也要按路由算增益() {
        val exo = blockAfter(source("ExoPlayerEngine.kt"), "override fun applyGainAndSystemVolume(volume: Float) {")
        assertTrue("ExoPlayerEngine 里找不到 applyGainAndSystemVolume（护栏失效）", exo != null)
        val exoCode = codeOnly(exo!!)
        assertTrue(
            "ExoPlayerEngine.applyGainAndSystemVolume 必须写系统媒体音量：$exoCode",
            exoCode.contains("systemVolume.apply("),
        )
        assertTrue(
            "ExoPlayerEngine.applyGainAndSystemVolume 的播放器增益必须由 AudioVolumePlanner.playerGain(route, …) 决定" +
                "（内核里自己另写 if/else 迟早与系统音量漂移）：$exoCode",
            exoCode.contains("AudioVolumePlanner.playerGain("),
        )
        assertTrue(
            "ExoPlayerEngine.applyGainAndSystemVolume 必须把这份增益真的写给 player.volume：$exoCode",
            exoCode.contains("player.volume ="),
        )

        val vlc = blockAfter(source("VlcEngine.kt"), "override fun applyGainAndSystemVolume(volume: Float) {")
        assertTrue("VlcEngine 里找不到 applyGainAndSystemVolume（护栏失效）", vlc != null)
        val vlcCode = codeOnly(vlc!!)
        assertTrue("VlcEngine.applyGainAndSystemVolume 必须写系统媒体音量：$vlcCode", vlcCode.contains("systemVolume.apply("))
        assertTrue(
            "VlcEngine.applyGainAndSystemVolume 的增益也必须由 AudioVolumePlanner.playerGain(route, …) 决定：$vlcCode",
            vlcCode.contains("AudioVolumePlanner.playerGain("),
        )

        // 焦点变化（duck）只准动播放器增益：那是最容易顺手写系统音量的地方
        val focus = blockAfter(source("VlcEngine.kt"), "private fun onAudioFocusChange(change: Int) {")
        assertTrue("VlcEngine 里找不到 onAudioFocusChange（护栏失效）", focus != null)
        val focusCode = codeOnly(focus!!)
        assertTrue(
            "焦点变化只能动播放器增益（applyVolumeToPlayer），不得写系统音量（回环源）：$focusCode",
            !focusCode.contains("systemVolume"),
        )
    }

    /**
     * 恢复路径（建核 / 换核 / 恢复记忆值）只写播放器增益：函数体里**不得**出现任何系统音量写入。
     *
     * 2026-11-29 真机缺陷：恢复记忆值走的是手势入口，一进播放页就把系统媒体音量拉到 150/150、
     * 静音也被解掉。这条护栏盯的就是「别再把恢复路径接回系统音量」。
     */
    @Test
    fun 两个内核的恢复入口只写增益且绝不碰系统音量() {
        val exo = blockAfter(source("ExoPlayerEngine.kt"), "override fun applyGainOnly(volume: Float) {")
        assertTrue("ExoPlayerEngine 里找不到 applyGainOnly（护栏失效）", exo != null)
        val exoCode = codeOnly(exo!!)
        assertTrue(
            "ExoPlayerEngine.applyGainOnly 的增益必须由 AudioVolumePlanner.gainOnly(…) 算：$exoCode",
            exoCode.contains("AudioVolumePlanner.gainOnly("),
        )
        assertTrue("ExoPlayerEngine.applyGainOnly 必须把增益写给 player.volume：$exoCode", exoCode.contains("player.volume ="))
        assertTrue("ExoPlayerEngine.applyGainOnly 不得写系统音量：$exoCode", !exoCode.contains("systemVolume.apply"))
        assertTrue("ExoPlayerEngine.applyGainOnly 不得调 setStreamVolume：$exoCode", !exoCode.contains("setStreamVolume"))

        val vlc = blockAfter(source("VlcEngine.kt"), "override fun applyGainOnly(volume: Float) {")
        assertTrue("VlcEngine 里找不到 applyGainOnly（护栏失效）", vlc != null)
        val vlcCode = codeOnly(vlc!!)
        assertTrue(
            "VlcEngine.applyGainOnly 的增益必须由 AudioVolumePlanner.gainOnly(…) 算：$vlcCode",
            vlcCode.contains("AudioVolumePlanner.gainOnly("),
        )
        assertTrue(
            "VlcEngine.applyGainOnly 必须把增益落到播放器（applyVolumeToPlayer）：$vlcCode",
            vlcCode.contains("applyVolumeToPlayer()"),
        )
        assertTrue("VlcEngine.applyGainOnly 不得写系统音量：$vlcCode", !vlcCode.contains("systemVolume.apply"))
        assertTrue("VlcEngine.applyGainOnly 不得调 setStreamVolume：$vlcCode", !vlcCode.contains("setStreamVolume"))
    }

    /**
     * 恢复增益的口径回归（**2026-11-29 返工**）：增益**就是 App 倍率**，不许借 `plan(...).playerGain`。
     *
     * 借了 plan 的 playerGain 就等于「≤100% 恒 1.0」⇒ App 记 0% 进播放页不静音、记 50% 不衰减，
     * App 内音量在恢复路径上形同失效。这条只盯源码形状，数值由 AudioVolumeRouteTest 钉。
     */
    @Test
    fun 恢复增益不许退回plan的playerGain常量口径() {
        val body = blockAfter(source("AudioVolumeRoute.kt"), "fun gainOnly(appVolume: Float): Float {")
        assertTrue("AudioVolumeRoute 里找不到 gainOnly（护栏失效）", body != null)
        val code = codeOnly(body!!)
        assertTrue(
            "恢复增益必须直接返回 PlayerEngine.sanitizeVolume(appVolume)（App 倍率本身）：$code",
            code.contains("sanitizeVolume(appVolume)"),
        )
        assertTrue(
            "恢复增益不得借 plan(...).playerGain（那个口径 ≤100% 恒 1.0，恢复 0%/50% 会失效）：$code",
            !code.contains(".playerGain"),
        )
    }

    /**
     * 全类兜底：`systemVolume.apply(` 在每个内核里**只出现一次**，而且就在手势入口的函数体里。
     *
     * 用「次数 + 函数体」两条一起断言（不是脆弱正则）：以后谁再在恢复/重建/焦点路径里写一次系统音量，
     * 次数立刻变 2、或位置对不上，这条就红。
     */
    @Test
    fun 全类只有手势入口能写系统音量() {
        val gesture = "override fun applyGainAndSystemVolume(volume: Float) {"
        for (name in listOf("ExoPlayerEngine.kt", "VlcEngine.kt")) {
            val src = source(name)
            val body = blockAfter(src, gesture)
            assertTrue("$name 里找不到手势入口（护栏失效）", body != null)
            assertEquals(
                "$name 里 systemVolume.apply( 只能出现一次：写系统音量只有一个合法入口（手势）",
                1,
                countOf(src, "systemVolume.apply("),
            )
            assertTrue(
                "$name 的那唯一一次必须在手势入口的函数体里：${codeOnly(body!!)}",
                codeOnly(body).contains("systemVolume.apply("),
            )
        }
    }

    /**
     * LibVLC 侧写播放器音量的那条路径只能用 [VlcEngine] 的 playerGain。
     *
     * 退回 `playbackVolume` 就等于把 0~100% 又压回播放器自身增益（需求 A 白改）：
     * App 显示 100% 时播放器会额外放大，而系统音量也在最大，响度直接翻倍。
     */
    @Test
    fun VlcEngine写播放器音量只能用增益不能退回App倍率() {
        val body = blockAfter(source("VlcEngine.kt"), "private fun applyVolumeToPlayer()")
        assertTrue("VlcEngine 里找不到 applyVolumeToPlayer（护栏失效）", body != null)
        val code = codeOnly(body!!)
        assertTrue("applyVolumeToPlayer 必须用 playerGain（≤100% 时恒 1.0，响度归系统音量）：$code", code.contains("playerGain"))
        assertTrue(
            "applyVolumeToPlayer 不得退回 playbackVolume（会把 0~100% 又压回播放器）：$code",
            !code.contains("playbackVolume"),
        )
    }

    /**
     * Media3 侧的量纲（2026-11-28 审计修）：`LoudnessEnhancer.setTargetGain(int)` 收的是**毫贝**。
     *
     * 旧实现把 `20·log10(v)` 的 dB 直接传进去：v=2 时 6.02 dB 变 6 mB（≈0.06 dB），200% 等于没增强。
     * 源码护栏只能盯"有没有走纯函数"，数值本身由 AudioVolumeRouteTest 钉（352 mB / 602 mB）。
     */
    @Test
    fun ExoPlayer的软件增益必须按毫贝下发() {
        val body = blockAfter(source("ExoPlayerEngine.kt"), "private fun applyBoost(volume: Float) {")
        assertTrue("ExoPlayerEngine 里找不到 applyBoost（护栏失效）", body != null)
        val code = codeOnly(body!!)
        assertTrue(
            "applyBoost 必须走 AudioVolumePlanner.boostMillibels（mB 换算收在可单测的纯函数里）：$code",
            code.contains("AudioVolumePlanner.boostMillibels("),
        )
        assertTrue("applyBoost 里不得再做 dB 换算（原地 20·log10 就是量纲事故的温床）：$code", !code.contains("log10"))
        assertTrue("applyBoost 必须把结果写给 setTargetGain：$code", code.contains("setTargetGain("))
    }

    /**
     * 重建播放器后不重写音量/增益 ⇒「切一次解码档位，App 里的 150% 掉回 100%」
     * （2026-11-28 需求 A 的口径直接依赖这一条）。这条路径同样不许写系统音量。
     */
    @Test
    fun 重建播放器后要按当前增益重写音量且不碰系统音量() {
        val body = blockAfter(source("ExoPlayerEngine.kt"), "private fun rebuildPlayer()")
        assertTrue("ExoPlayerEngine 里找不到 rebuildPlayer（护栏失效）", body != null)
        val code = codeOnly(body!!)
        assertTrue("重建后必须把当前增益写给 player.volume：$code", code.contains("player.volume ="))
        assertTrue("重建后必须重跑 applyBoost：$code", code.contains("applyBoost("))
        assertTrue("重建前必须丢掉绑在旧 audio session 上的 LoudnessEnhancer：$code", code.contains("releaseLoudness()"))
        assertTrue(
            "重建路径不得写系统音量（只有手势入口 applyGainAndSystemVolume 能写）：$code",
            !code.contains("systemVolume"),
        )
    }

    /**
     * 防回环的另一半：内核**不读**系统音量、**不监听**音量变化。
     *
     * 只允许「App 手势 → 系统音量」这一个方向；一读一反写，用户按音量键就会和 App 打架。
     */
    @Test
    fun 内核不得读系统音量也不得监听音量变化() {
        for (name in listOf("ExoPlayerEngine.kt", "VlcEngine.kt")) {
            val code = codeOnly(source(name))
            assertTrue(
                "$name 不得调用 getStreamVolume（读了迟早有人顺手反写 App，回环就是这么来的）",
                !code.contains("getStreamVolume"),
            )
            assertTrue(
                "$name 不得监听 VOLUME_CHANGED / 音量广播（否则用户按音量键会写回 App 再写系统）",
                !code.contains("VOLUME_CHANGED"),
            )
        }
    }

    @Test
    fun 清单要声明MODIFY_AUDIO_SETTINGS() {
        assertTrue(
            "清单必须声明 MODIFY_AUDIO_SETTINGS（普通权限、安装即授予）：" +
                "缺了它 AudioManager.setStreamVolume 直接抛 SecurityException，" +
                "App 里 0~100% 就成了点不动的假刻度",
            manifestSource().contains("android.permission.MODIFY_AUDIO_SETTINGS"),
        )
    }

    // ---------------------------------------------------------------- 起播入口（蓝牙预热）

    /**
     * 去掉注释与字符串字面量后的"纯代码"：剥完之后 `player.play()` 只剩真正执行的调用，
     * 日志文案（"调用 player.play()"）与 KDoc 里的同名字样都不算。
     *
     * 实现故意保持朴素（只认行注释、块注释、普通字符串与三引号字符串），由下面的自检用例验它真能剥。
     */
    private fun codeOnly(src: String): String {
        val out = StringBuilder(src.length)
        var i = 0
        var block = false
        var str = false
        var raw = false
        while (i < src.length) {
            val c = src[i]
            val d = if (i + 1 < src.length) src[i + 1] else '\u0000'
            val e = if (i + 2 < src.length) src[i + 2] else '\u0000'
            when {
                block -> if (c == '*' && d == '/') {
                    block = false
                    i += 2
                } else {
                    i++
                }

                raw -> if (c == '"' && d == '"' && e == '"') {
                    raw = false
                    i += 3
                } else {
                    i++
                }

                str -> if (c == '\\') {
                    i += 2
                } else if (c == '"') {
                    str = false
                    i++
                } else {
                    i++
                }

                c == '/' && d == '/' -> while (i < src.length && src[i] != '\n') i++
                c == '/' && d == '*' -> {
                    block = true
                    i += 2
                }

                c == '"' && d == '"' && e == '"' -> {
                    raw = true
                    i += 3
                }

                c == '"' -> {
                    str = true
                    i++
                }

                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    /** 纯代码里 [needle] 的出现次数（注释/字符串里的同名字样不算）。 */
    private fun countOf(src: String, needle: String): Int {
        val code = codeOnly(src)
        var count = 0
        var i = code.indexOf(needle)
        while (i >= 0) {
            count++
            i = code.indexOf(needle, i + needle.length)
        }
        return count
    }

    /** 纯代码里 `player.play()` 的出现次数（注释/文案不算）。 */
    private fun playCallCount(src: String): Int =
        Regex("player\\.play\\(\\)").findAll(codeOnly(src)).count()

    /**
     * 输出就绪的那两处起播必须走统一入口。
     *
     * 这两处正是"用户正常打开视频"时的真实起播点：play() 先看到 surface 没 attach 就 return，
     * 起播实际由 50 ms 轮询或 attach 回调触发。它们若是裸 `player.play()`，
     * [VlcEngine.scheduleBluetoothWarmupIfNeeded] 永远跑不到——修复等于没上线。
     */
    @Test
    fun 输出就绪时的起播必须走统一入口() {
        val src = source("VlcEngine.kt")

        // 断言前先剥注释与字符串：函数体里出现 player.play() 的**文案**不算绕过（真调用才算）
        val pending = blockAfter(src, "private val pendingPlayRunnable = object : Runnable {")
        assertTrue("VlcEngine 里找不到 pendingPlayRunnable（护栏失效）", pending != null)
        val pendingCode = codeOnly(pending!!)
        assertTrue(
            "pendingPlayRunnable 必须调 startPlayback()，否则 surface 晚 attach 时蓝牙预热一次都不跑：$pendingCode",
            pendingCode.contains("startPlayback()"),
        )
        assertTrue(
            "pendingPlayRunnable 里不能再有裸 player.play()（绕过预热）：$pendingCode",
            !pendingCode.contains("player.play()"),
        )

        val surface = blockAfter(src, "private fun attachSurfaceIfReady(")
        assertTrue("VlcEngine 里找不到 attachSurfaceIfReady（护栏失效）", surface != null)
        val surfaceCode = codeOnly(surface!!)
        assertTrue(
            "attachSurfaceIfReady 必须调 startPlayback()：$surfaceCode",
            surfaceCode.contains("startPlayback()"),
        )
        assertTrue(
            "attachSurfaceIfReady 里不能再有裸 player.play()：$surfaceCode",
            !surfaceCode.contains("player.play()"),
        )
    }

    /**
     * 全类只有 startPlayback() 里那一次真正执行 `player.play()`。
     *
     * 这条是"以后谁再加一条输出路径"的兜底：加了裸 play 就红，逼着走统一入口。
     */
    @Test
    fun 全类只有起播入口能真正调player点play() {
        val src = source("VlcEngine.kt")
        assertEquals(
            "真正执行 player.play() 的地方只能有 startPlayback() 一处（其余一律 startPlayback()）",
            1,
            playCallCount(src),
        )
        val body = blockAfter(src, "private fun startPlayback()")
        assertTrue("VlcEngine 里找不到 startPlayback（护栏失效）", body != null)
        assertTrue(
            "startPlayback 里必须有蓝牙预热判断，否则它只是个改名：$body",
            body!!.contains("scheduleBluetoothWarmupIfNeeded"),
        )
        assertTrue("startPlayback 必须真的调 player.play()：$body", body.contains("player.play()"))
        assertTrue("startPlayback 必须排输出重试：$body", body.contains("scheduleOutputRetry()"))
        assertTrue("startPlayback 必须先挡已释放的引擎：$body", body.contains("released"))
    }

    /**
     * 上面两个检查函数自己的自检（同 [检查函数本身要取得到函数体] 的思路）：
     * 必须分得清「裸 player.play()」和「走 startPlayback()」，注释/日志里的同名字样不能误报。
     */
    @Test
    fun 起播入口检查函数本身要分得清裸play与入口() {
        val fakeBare = """
            /** 说明里提一句 player.play() 不算代码 */
            private val pendingPlayRunnable = object : Runnable {
                override fun run() {
                    // 注释里的 player.play() 也不算
                    player.play()
                }
            }
        """.trimIndent()
        val bare = blockAfter(fakeBare, "private val pendingPlayRunnable = object : Runnable {")
        assertTrue("按花括号配对要能取到匿名 Runnable 的函数体", bare != null)
        assertTrue("假源码里没有入口名，不该误报", !bare!!.contains("startPlayback()"))
        assertTrue("裸 player.play() 必须留在原文里给 contain 断言抓", bare.contains("player.play()"))
        assertEquals("注释与 KDoc 里的 player.play() 必须被剥掉，只留真正那一次", 1, playCallCount(fakeBare))

        val fakeEntry = """
            private fun attachSurfaceIfReady(view: VlcVideoSurface) {
                if (pendingPlay && view.textureView.isAvailable) {
                    pendingPlay = false
                    Log.i("x", "调用 player.play() 这句只是日志")
                    startPlayback()
                }
            }
        """.trimIndent()
        val entry = blockAfter(fakeEntry, "private fun attachSurfaceIfReady(")
        assertTrue("按花括号配对要能取到 attachSurfaceIfReady 的函数体", entry != null)
        assertTrue("走入口的版本要认得 startPlayback()", entry!!.contains("startPlayback()"))
        assertTrue("原文里确实有日志文案（不剥字符串就会误报）", entry.contains("player.play()"))
        assertTrue("剥掉字符串后不该再看到 player.play()", !codeOnly(entry).contains("player.play()"))
        assertEquals("日志文案里的 player.play() 不能被算成调用", 0, playCallCount(fakeEntry))

        // 计数器确实在数（不是永远返回同一个值）：两处真调用就要报 2
        val fakeTwo = """
            private fun startPlayback() {
                player.play()
                if (retry) player.play()
            }
        """.trimIndent()
        assertEquals("两处真调用必须数成 2，否则这条护栏是摆设", 2, playCallCount(fakeTwo))
    }
}
