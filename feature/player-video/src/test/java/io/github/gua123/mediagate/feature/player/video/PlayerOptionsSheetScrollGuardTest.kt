package io.github.gua123.mediagate.feature.player.video

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 源码级护栏（**2026-11-27 真机 21:14，横屏 2608x1200，0.1.114**：播放页「更多 → 播放设置」弹层只显示到
 * 「解码模式」一行，下面的「画面缩放 / App 音量 / 极简模式」全被裁掉）。
 *
 * 根因：PlayerOptionsSheet 里 ModalBottomSheet 内部的 Column 没有滚动，横屏可用高度不够就溢出裁切。
 * 这类问题只能靠真机横屏复现，JVM 单测抓不到，所以用"扫源码"的方式把约定钉住：
 * **那个 Column 的 modifier 链里必须有 verticalScroll(rememberScrollState())，且不许用 heightIn/maxHeight 硬限高糊过去。**
 *
 * 注意：检查函数**自己也要被测试**（第一例拿修之前的真实坏片段验证它会判不合规），否则就是个装饰品。
 */
class PlayerOptionsSheetScrollGuardTest {

    /**
     * 定位 [from] 之后「ModalBottomSheet 里的第一个 Column」的 modifier 链文本（从 modifier = Modifier 到
     * verticalArrangement 之间）。定位不到返回 null——绝不能静默放过。
     */
    private fun sheetColumnModifier(src: String, from: Int = 0): String? {
        val sheet = src.indexOf("ModalBottomSheet(", from)
        if (sheet < 0) return null
        val column = src.indexOf("Column(", sheet)
        if (column < 0) return null
        val modStart = src.indexOf("modifier = Modifier", column)
        if (modStart < 0) return null
        val modEnd = src.indexOf("verticalArrangement", modStart)
        if (modEnd < 0) return null
        return src.substring(modStart, modEnd)
    }

    /** 只认 PlayerOptionsSheet 这个函数里的弹层 Column（文件里还有另一个 ModalBottomSheet，不许串味）。 */
    private fun optionsSheetColumnModifier(src: String): String? {
        val fn = src.indexOf("private fun PlayerOptionsSheet(")
        if (fn < 0) return null
        return sheetColumnModifier(src, fn)
    }

    private fun scrollable(chain: String?): Boolean = chain != null && chain.contains("verticalScroll(")

    /** 硬截断（限高）的写法：用限高"绕过"滚动，横屏照样裁内容。 */
    private fun hardClamps(chain: String): List<String> =
        listOf("heightIn(", "maxHeight(", "height(").filter { chain.contains(it) }

    private fun screenSource(): String {
        val candidates = listOf(
            File("src/main/java/io/github/gua123/mediagate/feature/player/video/VideoPlayerScreen.kt"),
            File("feature/player-video/src/main/java/io/github/gua123/mediagate/feature/player/video/VideoPlayerScreen.kt"),
            File("../feature/player-video/src/main/java/io/github/gua123/mediagate/feature/player/video/VideoPlayerScreen.kt"),
        )
        val file = candidates.firstOrNull { it.exists() }
        assertTrue("找不到播放页源码，护栏失效（路径变了要同步改）", file != null)
        return file!!.readText()
    }

    @Test
    fun 检查函数本身要认得出历史坏代码() {
        // 2026-11-27 真机横屏事故里那段真实代码：Column 只有 fillMaxWidth/padding，没有滚动
        val before = """
            ModalBottomSheet(onDismissRequest = onDismiss) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp)
                        .padding(bottom = 28.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
        """.trimIndent()
        assertFalse(
            "修之前的坏代码必须判为不合规，否则护栏就是装饰品",
            scrollable(sheetColumnModifier(before)),
        )

        // 修好之后：fillMaxWidth 之后、padding 之前插一行 verticalScroll(rememberScrollState())
        val after = """
            ModalBottomSheet(onDismissRequest = onDismiss) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp)
                        .padding(bottom = 28.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
        """.trimIndent()
        assertTrue(
            "修好之后的代码必须判为合规",
            scrollable(sheetColumnModifier(after)),
        )
    }

    @Test
    fun 播放设置弹层的_Column_必须可滚动() {
        val chain = optionsSheetColumnModifier(screenSource())
        assertTrue(
            "护栏失效：路径或函数名变了要同步改（定位不到 PlayerOptionsSheet 的 ModalBottomSheet → Column）",
            chain != null,
        )
        assertTrue(
            "播放设置弹层的 Column 必须带 verticalScroll(rememberScrollState())，" +
                "否则横屏可用高度不够时下面的条目（画面缩放/App 音量/极简模式）会被裁掉：$chain",
            scrollable(chain),
        )
    }

    @Test
    fun 播放设置弹层不许用硬限高绕过滚动() {
        val chain = optionsSheetColumnModifier(screenSource())
        assertTrue(
            "护栏失效：路径或函数名变了要同步改（定位不到 PlayerOptionsSheet 的 ModalBottomSheet → Column）",
            chain != null,
        )
        val clamps = hardClamps(chain!!)
        assertTrue(
            "不许用 heightIn/maxHeight 硬限高绕过滚动（横屏照样裁内容）：$clamps",
            clamps.isEmpty(),
        )
    }
}
