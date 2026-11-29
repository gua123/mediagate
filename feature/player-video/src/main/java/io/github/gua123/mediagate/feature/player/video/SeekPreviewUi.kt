package io.github.gua123.mediagate.feature.player.video

/**
 * 拖拽进度时的预览帧状态（**2026-11-28 用户要求**：「播放页横向拖动进度时，
 * 在拖动位置附近显示该时间点的缩略图」）。
 *
 * 为什么单开一条流、不塞进 [VideoPlayerUiState]：图是 `ByteArray`，它的 equals 是**引用相等**，
 * 一旦进了归约层，VideoPlayerUiStateTest 那套「事件 → 新状态」的纯数据断言就全废了
 * （同一个帧存两次也判不相等）。与 [VideoPlayerViewModel.videoOutput] 同理：
 * 不是纯数据的东西另走一条流，状态归约保持可单测。
 *
 * @param positionMs 这一帧对应的位置（毫秒）；还没有任何帧时是 0。
 * @param bucket 这一帧占用的时间桶（[SeekPreviewPlan.BUCKET_MS]）；-1 = 还没有。
 * @param image :app 抽好的图片字节（约 240 px 宽，界面自己解码）；null = 还没取到 / 取不到。
 * @param loading 正在等这一桶的结果（手势开始、失败收尾时会变）；**界面不读它**——HUD 没有转圈，
 *   未就绪时一律显示占位文案，这个字段只给 ViewModel 与测试做过程断言。
 *
 * 「有没有图」不在这一层判：image 非空只代表**拿到了字节**，能不能画出来要等
 * BitmapFactory.decodeByteArray 的结果（坏帧 / 不认识的编码都会解不出）。
 * HUD 因此按**解码结果**决定显示图还是「生成中…」（见 [SeekPreviewHud.placeholder]），
 * 这个类不提供 "hasImage" 这类便捷属性——它会把「有字节」当成「能显示」，与真机渲染对不上。
 */
data class SeekPreviewUi(
    val positionMs: Long = 0L,
    val bucket: Long = -1L,
    val image: ByteArray? = null,
    val loading: Boolean = false,
)

/**
 * HUD 里的预览占位文案（**纯函数**）。
 *
 * 为什么单独抽出来：Compose 的渲染在纯 JVM 里测不了（没有 Android 绘制管线），
 * 但「没图时必须给一句话、不许留白」是这条需求里最容易被改坏的可见行为
 * （用户原话：「取不到时显示『生成中』而不是空白」）。判据做成纯函数，渲染那层就只剩摆放；
 * 真机上的观感（尺寸、圆角、切换时的闪烁）仍然只能靠真机验收。
 */
object SeekPreviewHud {

    /** 占位文案：还没图时固定这一句，有图时不占位。 */
    const val PLACEHOLDER: String = "生成中…"

    /** @param hasImage 当前有没有可解码的图。@return 要显示的占位文案；有图时 null。 */
    fun placeholder(hasImage: Boolean): String? = if (hasImage) null else PLACEHOLDER
}
