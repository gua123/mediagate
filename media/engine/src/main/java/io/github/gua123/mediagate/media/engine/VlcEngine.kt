package io.github.gua123.mediagate.media.engine

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import kotlinx.coroutines.flow.StateFlow
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.interfaces.IVLCVout
import io.github.gua123.mediagate.core.common.AppLog
import io.github.gua123.mediagate.core.common.ErrorText
import io.github.gua123.mediagate.core.common.redactPath
import io.github.gua123.mediagate.core.common.redactProxyUrl
import io.github.gua123.mediagate.media.proxy.LoopbackHttpProxy
import io.github.gua123.mediagate.media.proxy.MediaUriCodec
import java.util.Locale
import kotlin.math.roundToInt

/**
 * LibVLC（libvlc-all 3.7.7）视频内核——2026-11-12 用户要求「将视频播放引擎更改为 libvlc，并设置为硬解模式」。
 * Media3 只在 LibVLC 初始化探针失败时作为内部兜底（见 :app 的 createEngine）。
 *
 * 三个关键点：
 * 1. **媒体源走本机回环 HTTP 代理**（[LoopbackHttpProxy]）：`BaseUrl + MediaUri 编码` →
 *    `http://127.0.0.1:<port>/m/<backendId>/<path>`，字节仍由同一个 StorageBackend 经
 *    `openRead` 供给，于是 LibVLC 不需要认识 WebDAV/SFTP/FTP，也没有第二套取数逻辑；
 *    代理支持 Range，VLC 的拖拽 seek 因此可用（R4）。
 * 2. **硬解/软解**：真正生效的是 `Media.setHWDecoderEnabled(enabled, force)`（Android 上会落成
 *    `:codec=mediacodec_ndk,all`，关硬解则是 `:codec=all`）；`--avcodec-hw` 只是桌面 hw decoder
 *    的模块选择，不控制 Android MediaCodec（见 docs/LibVLC-Android-集成与参数.md §5）。
 *    改档位时重建 LibVLC 实例（选项是实例级的），位置/倍速/播放状态由本类恢复。
 * 3. **缓存**：按连接网络（LAN / WAN）取 [VlcCacheConfig]，见 [VlcCachePolicy]——局域网 1500 ms、
 *    公网 4000 ms；这是 LibVLC 的时间型预缓冲，不是磁盘缓存。
 * 4. **视频输出**：默认用 [VlcVideoSurface]（TextureView 容器，App 自己算 FIT/CROP/STRETCH/ORIGINAL）；
 *    官方 [VLCVideoLayout] 仍兼容。按官方 sample 补了 `IVLCVout.setWindowSize` 与
 *    `attachViews(OnNewVideoLayoutListener)`（visibleW/H + SAR），否则部分机型/硬解 vout
 *    可能拿不到窗口尺寸而停在 buffering。低层 [SurfaceView] 只兼容，**不要拿裸 SurfaceView
 *    当全屏容器**——实测会按视频原始像素画在左上角。
 *
 * 线程：所有公开方法都在主线程调用（LibVLC 约定），[MediaPlayer] 的事件回调也在主线程。
 *
 * @param context 任意 Context（内部取 applicationContext）。
 * @param proxy 回环代理（由 App 层创建并共享给「分享播放地址」）。
 * @param initialDecoderMode 初始解码档位（默认 [DecoderMode.AUTO_HW]；用户要求硬解，本类把“自动/强制硬解”都按硬解走）。
 * @param cache LibVLC 缓存档位（按连接网络类型算，见 [VlcCachePolicy]）。
 * @param videoView 初始视频输出视图（可后置用 [attachVideoOutput] 挂）。
 */
class VlcEngine(
    context: Context,
    private val proxy: LoopbackHttpProxy,
    initialDecoderMode: DecoderMode = DecoderMode.AUTO_HW,
    private val cache: VlcCacheConfig = VlcCachePolicy.forNetwork(null),
    videoView: View? = null,
) : PlayerEngine {

    private val appContext: Context = context.applicationContext

    /**
     * 内核状态的唯一写入口（见 [EngineStateHolder]）：事件走 [moveTo]，换源/释放走 [resetTo]。
     *
     * 本类里**不再直接碰 MutableStateFlow**——上一轮把事件回调改走 latch 之后，setMedia /
     * prepare / play / release 还各留着一处裸写，prepare() 尤其危险（能冲掉 Ended）。把 flow
     * 收进 holder 之后，"绕过 latch"在类型层面就写不出来了（2026-11-20 审计收口）。
     */
    private val stateHolder = EngineStateHolder()

    override val state: StateFlow<EngineState> = stateHolder.state

    override val kind: EngineKind = EngineKind.VLC

    private var mode: DecoderMode = initialDecoderMode

    override val decoderMode: DecoderMode get() = mode

    private var resize: ResizeMode = ResizeMode.FIT

    override val resizeMode: ResizeMode get() = resize

    private var playbackSpeed: Float = EngineSwitchPlanner.DEFAULT_SPEED

    override val speed: Float get() = playbackSpeed

    /** 音量倍率（0..200%，App 侧刻度）；落法见 [playerGain] 与 [SystemMediaVolume]。 */
    private var playbackVolume: Float = 1f

    override val volume: Float get() = playbackVolume

    /**
     * 播放器自身增益（1.0 = 原样）。口径按路径分两种（2026-11-29 修注释）：
     * - **手势路径**（[applyGainAndSystemVolume]）：≤100% 恒为 1.0（响度交给系统媒体音量），
     *   只有 100%~200% 才会 >1（纯增益）；
     * - **恢复路径**（[applyGainOnly]）：增益 = App 倍率本身，可以 <1（0% 即静音、50% 即一半振幅）。
     *
     * 焦点 duck 只乘在这一层上。
     *
     * 与 [playbackVolume] 分开存的原因：[applyVolumeToPlayer] 会被重建管线、Playing 事件、焦点变化
     * 这些**非用户手势**的路径复用，它们只能读这个字段，绝不能顺手再写系统音量。
     */
    private var playerGain: Float = 1f

    /**
     * 系统媒体音量（2026-11-28 需求 A）：**只有用户手势入口 [applyGainAndSystemVolume] 写它**。
     * 恢复路径（[applyGainOnly]）/ rebuildPipeline / Playing / 焦点变化一律只动 [playerGain]，
     * 避免与系统互相反写（防回环）。
     */
    private val systemVolume = SystemMediaVolume(appContext)

    // ---- 音频焦点（Media3 会自己管；LibVLC 不会，换内核后不能把这行为弄丢） ----

    private val audioManager: AudioManager? =
        appContext.getSystemService(AudioManager::class.java)

    private val focusRequest: AudioFocusRequest? = runCatching {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build(),
            )
            .setOnAudioFocusChangeListener { change -> onAudioFocusChange(change) }
            .build()
    }.getOrNull()

    private var hasAudioFocus = false

    /** 因来电/其它应用临时抢焦点而暂停：焦点回来时自动续播。 */
    private var resumeOnFocusGain = false

    /** 被系统要求压低音量（duck）。 */
    private var duckedByFocus = false

    // ---- 音频输出路由（2026-11-25：蓝牙耳机下视频没声音） ----
    //
    // 现场：音频内核（Media3 ExoPlayer）有声音，视频内核（LibVLC）画面正常但没声，接的是蓝牙耳机。
    // LibVLC 只在起播时建一次 AudioTrack，之后**不监听路由变化**，也不做蓝牙预热（上游 4.x 的 MR !9669
    // 才补了这件事）。这里补三样：显式 aout（见 buildLibVlc）、起播预热、设备变化时重建一次音频输出。

    /** 主线程 Handler：AudioManager 的设备回调与延迟起播都投到这里（本类所有状态都在主线程）。 */
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 判定"当前路由"用的媒体属性：与音频焦点那份同口径（USAGE_MEDIA + CONTENT_TYPE_MOVIE）。 */
    private val mediaAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
        .build()

    /** 设备回调是否已注册（play 时注册、release 时注销，避免重复注册/泄漏）。 */
    private var audioDeviceCallbackRegistered = false

    /** 上一次因路由变化重建音频输出的时刻（[SystemClock.elapsedRealtime] 毫秒）：防抖用。 */
    private var lastRouteRestartAtMs = 0L

    /** 延迟起播是否在等（蓝牙预热）；pause/release 必须能把它撤掉，否则会"暂停了自己又响起来"。 */
    private var delayedPlayPending = false

    /**
     * 这一遍媒体是否已经真正起过播（[loadMedia] 重置）。
     *
     * 蓝牙预热只对"这一次起播"有意义：暂停→继续时 aout 还活着，再等 300 ms 只是白白拖慢续播。
     */
    private var playbackStarted = false

    /**
     * 输出设备变化回调：**只在正在播放、且路由是蓝牙时**重建音频输出。
     *
     * 为什么暂停时不动：重建要把媒体重新装载一遍（位置靠 `:start-time` 续上），
     * 暂停状态下做这件事纯属打扰——用户按下播放时 [play] 自己会重新走一遍预热与建流。
     */
    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            onAudioRouteMaybeChanged("新增设备")
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            onAudioRouteMaybeChanged("移除设备")
        }
    }

    private var media: MediaSourceRef? = null
    /**
     * 是否已 release（2026-11-18 真机崩溃后加）。
     *
     * LibVLC 的 MediaPlayer 被 release 后 native 对象就没了，但 Kotlin 侧字段还留着旧引用；
     * 此时任何 isPlaying / setTime / time / length 都会抛
     * IllegalStateException: can not get VLCObject instance（native use-after-release），
     * 主线程直接被杀，表现为闪退回桌面。所以所有对外入口都要先看这个标志。
     */
    @Volatile
    private var released = false


    override val currentMedia: MediaSourceRef? get() = media

    override val isPlaying: Boolean get() = !released && player.isPlaying

    /** 默认视频输出：官方 VLCVideoLayout（首帧/Vout 最稳，2026-11-15 真机验证）。 */
    private val defaultVideoLayout: VLCVideoLayout = VLCVideoLayout(appContext)

    /** 视频输出视图（VLCVideoLayout / VlcVideoSurface / SurfaceView / TextureView）。 */
    private var attachedView: View? = videoView ?: defaultVideoLayout

    /** 视频输出是否已经真正挂到窗口/播放器（Compose 里 AndroidView 稍后才 attach）。 */
    private var videoOutputAttached = false

    /** 视频输出无响应时的重挂次数（TextureView 在旋转/首帧时偶发 Opaque Vout 失败）。 */
    private var outputRetryCount = 0

    private val outputRetryRunnable = Runnable { retryVideoOutputIfNeeded() }

    /** 视频视图还没 attach 时收到的 play()：等 attach 完再起播，否则 VLC 会停在黑屏 0:00。 */
    private var pendingPlay = false

    /** TextureView 还没 available 时轮询等它（50 ms 一次），可用后自动起播。 */
    private val pendingPlayRunnable = object : Runnable {
        override fun run() {
            if (!pendingPlay) return
            val surface = attachedView as? VlcVideoSurface ?: return
            if (videoOutputAttached && surface.textureView.isAvailable) {
                // 先把 pendingPlay 落下来再进统一入口：入口内部可能要重排蓝牙预热，
                // 标志还挂着就会被 50 ms 轮询再起播一次（2026-11-25）
                pendingPlay = false
                AppLog.i(TAG, "视频输出已就绪，开始起播（之前收到过 play）")
                startPlayback()
            } else {
                surface.postDelayed(this, 50)
            }
        }
    }

    /**
     * 蓝牙预热结束后真正起播（2026-11-25）。
     *
     * 为什么不在 play() 里直接 player.play()：VLC 3.x 在蓝牙上开 aout 时 AudioTrack 已经按
     * "当时的路由"建好，耳机链路（A2DP/LE）还没切过来就建流，常见结果是全程无声；
     * 上游 4.x 的做法就是等一小会儿（MR !9669），这里照抄到 3.7.7。
     */
    private val delayedPlayRunnable = Runnable {
        delayedPlayPending = false
        if (released) return@Runnable
        // 预热到点后必须**先钉住** playbackStarted 再进统一入口：否则入口会判定"这一遍还没起播"，
        // 路由仍是蓝牙时就再排一次预热——自己把自己排成死循环（2026-11-25）
        playbackStarted = true
        AppLog.i(TAG, "蓝牙预热结束，开始起播")
        startPlayback()
    }

    /** 容器尺寸变化时把窗口尺寸告诉 VLC（官方 sample 的 updateVideoSurfaces 同款做法）。 */
    private val surfaceLayoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        updateVideoWindowSize()
    }

    /** VlcVideoSurface 挂到窗口后才把 TextureView 交给 VLC（否则 SurfaceTexture 监听可能错过）。 */
    private val surfaceAttachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            if (v is VlcVideoSurface) attachSurfaceIfReady(v)
        }

        override fun onViewDetachedFromWindow(v: View) {
            videoOutputAttached = false
        }
    }

    /** 官方 onNewVideoLayout：拿 visibleWidth/Height + SAR，比自己从 currentVideoTrack 推更准。 */
    private val newVideoLayoutListener = object : IVLCVout.OnNewVideoLayoutListener {
        override fun onNewVideoLayout(
            vlcVout: IVLCVout,
            width: Int,
            height: Int,
            visibleWidth: Int,
            visibleHeight: Int,
            sarNum: Int,
            sarDen: Int,
        ) {
            val surface = attachedView as? VlcVideoSurface ?: return
            val visibleW = if (visibleWidth > 0) visibleWidth else width
            val visibleH = if (visibleHeight > 0) visibleHeight else height
            if (visibleW <= 0 || visibleH <= 0) return
            // 显示宽高按 SAR 修正（官方 sample 的 ar 计算同源）
            val displayW = if (sarNum > 0 && sarDen > 0) {
                (visibleW.toLong() * sarNum / sarDen).toInt().coerceAtLeast(1)
            } else {
                visibleW
            }
            surface.setVideoSize(displayW, visibleH)
            updateVideoWindowSize()
        }
    }

    /** VLCVideoLayout 从 Compose 树里 attach 上来时再挂给 VLC（此时内部 SurfaceView 才有窗口）。 */
    private val attachStateListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            if (v is VLCVideoLayout) attachLayoutIfReady(v)
        }

        override fun onViewDetachedFromWindow(v: View) {
            videoOutputAttached = false
        }
    }

    /** LibVLC 实例；解码档位是实例级选项，切档位要重建（见 [setDecoderMode]）。 */
    private var libVlc: LibVLC = buildLibVlc(mode)

    private val listener = MediaPlayer.EventListener { event -> onVlcEvent(event) }

    private var player: MediaPlayer = buildPlayer()

    init {
        attachedView?.let { attachVideoOutput(it) }
    }

    // ------------------------------------------------------------------ 视频输出

    /**
     * 挂载/卸载视频输出（SurfaceView 或 TextureView）。
     *
     * @param view null = 解绑当前视图。
     */
    fun attachVideoOutput(view: View?) {
        (attachedView as? VLCVideoLayout)?.let { layout ->
            layout.removeOnAttachStateChangeListener(attachStateListener)
            layout.removeOnLayoutChangeListener(surfaceLayoutListener)
        }
        (attachedView as? VlcVideoSurface)?.let { surface ->
            surface.removeOnLayoutChangeListener(surfaceLayoutListener)
            surface.removeOnAttachStateChangeListener(surfaceAttachListener)
        }
        val vout = player.vlcVout
        videoOutputAttached = false
        when (view) {
            null -> {
                if (vout.areViewsAttached()) player.detachViews()
                attachedView = null
                return
            }

            // 自算缩放容器：VLC 只负责把画面画进 TextureView，缩放由外层 View 做
            is VlcVideoSurface -> {
                attachedView = view
                view.setResizeMode(resize)
                view.addOnLayoutChangeListener(surfaceLayoutListener)
                // 必须等 View attach 到窗口后再交给 VLC；否则 SurfaceTexture 回调可能错过，
                // play() 后没有任何 VLC 事件（2026-11-15 真机）。
                if (view.isAttachedToWindow) attachSurfaceIfReady(view)
                else view.addOnAttachStateChangeListener(surfaceAttachListener)
                return
            }

            // 兼容旧路径：官方 VLCVideoLayout（内部会按视频尺寸/缩放档位设置 SurfaceView）
            // **不能在这里立刻 attach**：Compose 的 AndroidView 还没把 layout 挂到窗口，
            // 内部 SurfaceView 没有有效 surface，VLC 会停在 0:00 黑屏；等 onViewAttachedToWindow。
            is VLCVideoLayout -> {
                attachedView = view
                view.addOnLayoutChangeListener(surfaceLayoutListener)
                if (view.isAttachedToWindow) attachLayoutIfReady(view)
                else view.addOnAttachStateChangeListener(attachStateListener)
                return
            }

            is SurfaceView -> {
                vout.setVideoView(view)
                if (!vout.areViewsAttached()) vout.attachViews()
                videoOutputAttached = true
            }

            is TextureView -> {
                vout.setVideoView(view)
                if (!vout.areViewsAttached()) vout.attachViews()
                videoOutputAttached = true
            }

            else -> {
                AppLog.w(TAG, "LibVLC 视频输出只支持 VLCVideoLayout / SurfaceView / TextureView：" + view.javaClass.name)
                return
            }
        }
        attachedView = view
    }

    /** VLCVideoLayout 已 attach 到窗口：把它挂给 MediaPlayer（内部 SurfaceView 这时才有 surface）。 */
    private fun attachLayoutIfReady(view: VLCVideoLayout) {
        if (attachedView !== view) return
        // 官方 sample 的顺序：先把容器尺寸交给 VLC，再 attach；否则 SurfaceView 可能按
        // 视频原始像素 1280x720 贴在左上角（2026-11-15 真机截图）。
        updateVideoWindowSize()
        if (!player.vlcVout.areViewsAttached()) {
            try {
                player.attachViews(view, null, false, false)
            } catch (t: Throwable) {
                AppLog.e(TAG, "LibVLC 视频输出挂载失败", t)
                moveTo(EngineState.Error("LibVLC 视频输出挂载失败：" + ErrorText.of(t, "未知原因"), t))
                pendingPlay = false
                return
            }
        }
        videoOutputAttached = player.vlcVout.areViewsAttached()
        updateVideoWindowSize()
        applyVideoScale()
        if (pendingPlay) {
            pendingPlay = false
            AppLog.i(TAG, "视频视图已挂载，开始起播（之前收到过 play）")
            startPlayback()
        }
    }

    /** 首帧阶段 4 秒还没有 Vout/Playing：重挂一次视频输出（不换 Media3）。 */
    private fun scheduleOutputRetry() {
        val view = attachedView ?: return
        view.removeCallbacks(outputRetryRunnable)
        view.postDelayed(outputRetryRunnable, 3_000L)
    }

    private fun retryVideoOutputIfNeeded() {
        val view = attachedView ?: return
        if (player.isPlaying || outputRetryCount >= 3) return
        outputRetryCount++
        AppLog.w(TAG, "视频输出 3 秒无响应，重挂载一次（" + outputRetryCount + "/3）")
        runCatching { player.detachViews() }
        videoOutputAttached = false
        when (view) {
            is VLCVideoLayout -> {
                attachLayoutIfReady(view)
                // 统一入口内部自带 scheduleOutputRetry()，这里不再重复排
                if (videoOutputAttached) startPlayback()
            }
            is VlcVideoSurface -> {
                if (view.isAttachedToWindow) attachSurfaceIfReady(view)
                else view.addOnAttachStateChangeListener(surfaceAttachListener)
                if (videoOutputAttached && view.textureView.isAvailable) startPlayback()
            }
        }
    }

    /** VlcVideoSurface 已挂到窗口：把 TextureView 交给 VLC，并补发等待中的 play。 */
    private fun attachSurfaceIfReady(view: VlcVideoSurface) {
        if (attachedView !== view) return
        val vout = player.vlcVout
        if (!vout.areViewsAttached()) {
            vout.setVideoView(view.textureView)
            // 官方 sample：attachViews(listener) 才能收到 onNewVideoLayout（visibleW/H + SAR）
            vout.attachViews(newVideoLayoutListener)
        }
        videoOutputAttached = vout.areViewsAttached()
        applyVideoScale()
        updateVideoWindowSize()
        if (pendingPlay && view.textureView.isAvailable) {
            pendingPlay = false
            AppLog.i(TAG, "视频输出已挂载，开始起播")
            startPlayback()
        }
    }

    /** 把当前容器尺寸告诉 VLC（官方 sample 在 updateVideoSurfaces 里先 setWindowSize）。 */
    private fun updateVideoWindowSize() {
        val view = attachedView ?: return
        val width = view.width
        val height = view.height
        if (width <= 0 || height <= 0) return
        runCatching { player.vlcVout.setWindowSize(width, height) }
    }

    /** 把当前缩放档位重新套给 VLC（Vout/attach 后再套一次，避免拿到 0 尺寸时算错）。 */
    private fun applyVideoScale() {
        runCatching { player.setVideoScale(resize.toVlcScaleType()) }
    }

    /** 从 MediaPlayer 的当前视频轨道取原始宽高，交给自算缩放容器。 */
    private fun updateVideoSize() {
        val surface = attachedView as? VlcVideoSurface ?: return
        val track = runCatching { player.currentVideoTrack }.getOrNull() ?: return
        if (track.width > 0 && track.height > 0) {
            // 手机竖拍视频常带 90° 旋转 metadata（orientation 5/6），显示宽高要交换
            val rotated = track.orientation == 5 || track.orientation == 6
            val width = if (rotated) track.height else track.width
            val height = if (rotated) track.width else track.height
            surface.setVideoSize(width, height)
        }
    }

    override fun videoView(): View? = attachedView

    // ------------------------------------------------------------------ 引擎动作

    override fun setMedia(src: MediaSourceRef) = loadMedia(src, startMs = 0L)

    /**
     * 装载媒体（[setMedia] 与「重建音频输出」共用）。
     *
     * [startMs] > 0 时用 `:start-time` 让 demux 直接从该位置开始：重建音频输出必须保住位置，
     * 而 libvlc 3.0 的 `libvlc_media_player_set_time` 在没有 input 线程时直接返回 -1
     * （`lib/media_player.c`），重载之后 play 之前恰好没有 input ⇒ setTime 会丢；
     * 等 play 之后再 seek 又会先闪一帧 0:00。`:start-time` 是 demux 级选项，没有这个时间窗。
     */
    private fun loadMedia(src: MediaSourceRef, startMs: Long) {
        media = src
        // 新一遍播放：aout 会随着新输入重建，预热重新计（见 [playbackStarted]）
        playbackStarted = false
        // 伪 URI → 回环地址：VLC 只会吃 URL，数据层复用全靠这一步（plan 4.6）
        val url = proxy.playUrlSafe(src.backendId, src.path)
        // 2026-11-18 日志脱敏：「/m/ 之后的 token」按 base64url 解开就是 sftp://user@内网IP:端口/完整路径，
        // 原样落日志等于把内网地址与目录结构一起送出去（截图 / 崩溃报告 / 分享日志都会带走它）。
        // 只留 scheme、端口、载荷长度，再附一个**打码后**的文件名：排障要的是「哪个文件」，不是「哪台机器的哪个目录」。
        AppLog.d(TAG, "LibVLC 播放地址：" + redactProxyUrl(url) + " · 文件 " + redactPath(src.path))
        val vlcMedia = createMedia(url, startMs)
        try {
            player.media = vlcMedia
        } catch (t: IllegalStateException) {
            // 极端情况下（MediaPlayer 已释放）不要崩在播放页，上报成引擎错误由上层提示
            moveTo(EngineState.Error("LibVLC 装载媒体失败：" + ErrorText.of(t, "未知原因"), t))
            vlcMedia.release()
            return
        }
        // MediaPlayer 已经持有 Media 的引用，这里释放本地引用（libvlc-android 的既定用法）
        vlcMedia.release()
        AppLog.i(TAG, "setMedia 完成，准备 play")
        // 换源＝新的一次播放：视频输出重试预算跟着重置（否则上一个文件用完 3 次后新源不再自愈）
        outputRetryCount = 0
        // 换源是**允许离开 Ended** 的两条明确路径之一（见 [EngineStateLatch.reset]）：换片了就不该再是"播完了"，
        // 所以这里走显式重置；普通事件一律没有这个待遇
        resetTo(EngineState.Preparing)
    }

    /** 造一个带解码与缓存选项的 VLC 媒体（[startMs] > 0 时顺带带上 `:start-time`，见 [loadMedia]）。 */
    private fun createMedia(url: String, startMs: Long = 0L): Media {
        val safe = cache.sanitized()
        return Media(libVlc, Uri.parse(url)).apply {
            // 网络缓存按连接类型取（LAN 1500 / WAN 4000，见 VlcCachePolicy）；经回环代理时以它为准
            addOption(":network-caching=" + safe.networkCachingMs)
            addOption(":file-caching=" + safe.fileCachingMs)
            // 秒（浮点）而不是毫秒：VLC 的 start-time 单位是秒
            if (startMs > 0L) addOption(":start-time=" + String.format(Locale.US, "%.3f", startMs / 1000.0))
            // Android 硬解的真正开关：false = :codec=all（软解），true = :codec=mediacodec_ndk,all。
            // 2026-11-12 用户要求「设置为硬解模式」⇒ 自动 / 强制硬解两档都按 force 走（Android 上
            // force 只影响极老的机型黑名单，正常机型等价于硬解优先）。
            val hardware = mode != DecoderMode.FORCE_SW
            setHWDecoderEnabled(hardware, hardware)
        }
    }

    override fun prepare() {
        // LibVLC 没有独立的 prepare：play() 时才真正打开媒体；这里只推进状态，真实进度由事件回调更新。
        //
        // **必须是事件（moveTo），不能是重置**：prepare() 会被"换集 / 换内核恢复"在 setMedia 之后调，
        // 那时状态本来就是 Preparing，走事件等于空操作；万一有人在 Ended 之后单独调它（例如将来加
        // 一个"准备播放"的入口），终态也必须留住——一旦这里把 Ended 冲成 Preparing，[play] 就会
        // 以为"还没播完"，跳过 [restartAfterEnded]，而 LibVLC 的输入线程早已结束，点播放变成静默无反应。
        if (media != null) moveTo(EngineState.Preparing)
    }

    /**
     * **唯一的起播入口**（2026-11-25 复核补漏）：本类里真正 `player.play()` 的地方只有这里。
     *
     * 为什么需要它：蓝牙预热原先只写在 [play] 主路径上，但真实链路里 Compose 的 AndroidView
     * 是**稍后才 attach** 的——[play] 会先落进 pendingPlay 分支 return，真正起播发生在
     * [pendingPlayRunnable] / [attachLayoutIfReady] / [retryVideoOutputIfNeeded] /
     * [attachSurfaceIfReady] 这几处。那些地方原先是裸 `player.play()`，预热一次都跑不到，
     * 等于修复没生效。收敛到一个入口之后，**任何**路径起播都先过预热。
     *
     * 语义：
     * - [scheduleBluetoothWarmupIfNeeded] 排好了延迟起播 ⇒ 立即返回；到点由 [delayedPlayRunnable]
     *   再进来（那时 [playbackStarted] 已为 true，不会再排，见下条）。
     * - 否则把 [playbackStarted] 钉住再真正起播，顺带排一次输出重试（[scheduleOutputRetry]）。
     *
     * 递归防线：[delayedPlayRunnable] 与 [reapplyAudioOutput] 都会在调用本方法**之前**把
     * [playbackStarted] 置 true，所以这里不会再排预热；普通调用点的 [playbackStarted] 为 false，
     * 只可能排一次（[scheduleBluetoothWarmupIfNeeded] 自己也会先 removeCallbacks 去重）。
     */
    private fun startPlayback() {
        if (released) return
        // 蓝牙耳机：先等链路（Classic 300 ms / LE 100 ms）再建 aout，否则 3.7.7 常见"有画面没声音"。
        // 只对"这一遍的第一次起播"生效：暂停后继续时 aout 还在，不该再等（见 [playbackStarted]）。
        if (!playbackStarted && scheduleBluetoothWarmupIfNeeded()) return
        playbackStarted = true
        AppLog.i(TAG, "调用 player.play()")
        runCatching { player.play() }
        scheduleOutputRetry()
    }

    override fun play() {
        if (released) return
        // **播完之后再播放**（单曲循环 / 播完手动点播放）：LibVLC 的输入线程在播完时就结束了，
        // 此时 player.play() 只是给一个已死的输入线程发 PLAYING_S，什么都不会发生
        //（VLC 3.0 `lib/media_player.c`：p_thread 非空就只 input_Control(INPUT_SET_STATE)）。
        // 必须重新装载媒体，让 LibVLC 再起一个新的输入线程。
        if (state.value is EngineState.Ended) restartAfterEnded()
        if (!requestAudioFocus()) {
            moveTo(EngineState.Error("音频焦点被其它应用占用，暂时不能播放（可稍后再试）"))
            return
        }
        // 真心要播了才监听输出设备：注册在 release 里撤销（2026-11-25）
        registerAudioDeviceCallback()
        // Compose 还没把视频视图挂上：先记下，等 attach / TextureView available 后再真正起播。
        // 否则 VLC 可能停在 0:00 黑屏（真机截图：标题/控制都在、进度 0:00、时长 --:--）。
        val surface = attachedView as? VlcVideoSurface
        if (surface != null && (!videoOutputAttached || !surface.textureView.isAvailable)) {
            pendingPlay = true
            // 事件而非重置：等待输出就绪只是"还没起来"，不构成"这一遍重新开始"
            moveTo(EngineState.Preparing)
            AppLog.i(TAG, "视频输出尚未就绪，等待 attach/available 后起播")
            surface.postDelayed(pendingPlayRunnable, 50)
            return
        }
        if (attachedView is VLCVideoLayout && !videoOutputAttached) {
            pendingPlay = true
            moveTo(EngineState.Preparing)
            AppLog.i(TAG, "视频视图尚未挂载，等待 attach 后起播")
            return
        }
        // 真起播统一走 [startPlayback]：蓝牙预热与输出重试都在里面。走这里而不是直接 play()，
        // 是为了让"surface 稍后 attach"的那几条路径共用同一份预热逻辑（2026-11-25）。
        startPlayback()
    }

    /**
     * 播完之后的"从头再来"：重新装载同一个媒体。
     *
     * `libvlc_media_player_set_media` 会先 release 掉旧输入线程（stop + close），
     * 再由 `play()` 新建一个输入 —— 这是 LibVLC 里唯一可靠的"播完再播"路径，
     * 单曲循环与"播完点播放"都靠它（2026-11-20）。
     */
    private fun restartAfterEnded() {
        val src = media ?: return
        AppLog.i(TAG, "播完后重新起播：重新装载媒体（LibVLC 的输入线程在播完时已结束）")
        setMedia(src)
    }

    override fun pause() {
        if (released) return
        pendingPlay = false
        // 蓝牙预热还没到点就被暂停：必须撤掉，否则 300 ms 后自己响起来（2026-11-25）
        cancelBluetoothWarmup()
        attachedView?.removeCallbacks(outputRetryRunnable)
        (attachedView as? VlcVideoSurface)?.removeCallbacks(pendingPlayRunnable)
        if (player.isPlaying) player.pause()
        abandonAudioFocus()
    }

    override fun seekTo(positionMs: Long) {
        if (released) return
        // 播完之后输入线程已经结束，setTime 落不到任何东西上；真正让画面回来的是
        // [play] 里的"重新装载媒体"（2026-11-20）。这里直接不动，避免对已结束的输入做无用调用。
        if (state.value is EngineState.Ended) return
        // 第二个参数 true = fast seek（关键帧对齐，VLC 自己选最近可解码点）
        player.setTime(positionMs.coerceAtLeast(0L), true)
    }

    override fun setSpeed(x: Float) {
        playbackSpeed = EngineSwitchPlanner.sanitizeSpeed(x)
        player.rate = playbackSpeed
    }

    /**
     * **用户手势路径**：写 App 内增益，并按 App 音量联动系统媒体音量
     * （2026-11-28 需求 A 口径：**App 100% = 系统媒体音量最大**，超过 100% 才是纯增益）。
     *
     * LibVLC 的 `player.volume` **不是线性增益**：audiotrack 模块对 >100% 的部分按立方放大
     * （v³，200% = 8 倍 = +18 dB，见 [AudioVolumePlanner.vlcVolumePercent] 里的二进制证据），
     * 所以下发时必须先换刻度（200% → 126），否则 VLC 比 Media3 响 12 dB 且必削波。于是：
     * - 0~100%：[systemVolume] 写系统媒体音量，`player.volume` 恒为 100（播放器不再额外放大）；
     * - 100%~200%：系统媒体音量钉在最大，`player.volume` = 100·∛v（100~126 的纯增益）。
     *
     * 系统音量**只在这一个入口写**（防抖 + 防回环在 [SystemMediaVolume] 里）：
     * 恢复记忆值走 [applyGainOnly]，重建管线、Playing 补写、来电 duck 只走 [applyVolumeToPlayer]。
     */
    override fun applyGainAndSystemVolume(volume: Float) {
        playbackVolume = PlayerEngine.sanitizeVolume(volume)
        val route = systemVolume.planFor(playbackVolume)
        // true = 系统音量已在该档位（或本来就一样）；false = 写不进去/不该写
        val routed = systemVolume.apply(route)
        // 系统音量就位 ⇒ 播放器只承载「超过 100% 的纯增益」；
        // 落不下去（没权限/免打扰/拿不到上限）⇒ 退回旧语义 = v，保证 App 里的刻度仍然能调响度。
        // 判断收在 AudioVolumePlanner.playerGain 里（纯函数、可单测），与 Media3 内核共用同一份口径
        playerGain = AudioVolumePlanner.playerGain(route, routed, playbackVolume)
        applyVolumeToPlayer()
    }

    /**
     * **恢复路径**（建核 / 换核 / 恢复记忆值）：只写播放器自身增益 = **App 倍率本身**
     * （[AudioVolumePlanner.gainOnly]；>100% 的立方刻度换算仍在 [applyVolumeToPlayer] 里）。
     *
     * **完全不碰 [systemVolume]**：不 apply、也不读上限——进播放页不该替用户改系统媒体音量，
     * 更不该解静音（2026-11-29 真机缺陷：恢复记忆值把系统音量拉到 150/150）。
     */
    override fun applyGainOnly(volume: Float) {
        playbackVolume = PlayerEngine.sanitizeVolume(volume)
        playerGain = AudioVolumePlanner.gainOnly(playbackVolume)
        applyVolumeToPlayer()
    }

    /**
     * 把播放器自身增益 [playerGain]（必要时乘上 duck 系数）写到 LibVLC。
     *
     * **不碰系统音量**：这条路径会被 applyGainOnly / rebuildPipeline / Playing / 焦点变化复用，
     * 那些都不是用户手势——写系统音量只允许发生在 [applyGainAndSystemVolume] 里（2026-11-28 需求 A）。
     */
    private fun applyVolumeToPlayer() {
        val effective = if (duckedByFocus) playerGain * 0.2f else playerGain
        try {
            // 换刻度收在纯函数里（LibVLC 立方 / ≤100% 线性，见 AudioVolumePlanner.vlcVolumePercent）：
            // 直接把 effective×100 写进去，200% 会变成 v³=8 倍（+18 dB）——与 Media3 的 +6 dB 差 12 dB。
            player.volume = AudioVolumePlanner.vlcVolumePercent(effective)
        } catch (t: RuntimeException) {
            AppLog.w(TAG, "设置 LibVLC 音量失败", t)
        }
    }

    /** 申请音频焦点；系统不给就不播（与 Media3 的行为一致）。 */
    private fun requestAudioFocus(): Boolean {
        if (hasAudioFocus) return true
        val request = focusRequest ?: return true
        val result = audioManager?.requestAudioFocus(request) ?: AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        hasAudioFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        return hasAudioFocus
    }

    private fun abandonAudioFocus() {
        if (!hasAudioFocus) return
        hasAudioFocus = false
        focusRequest?.let { runCatching { audioManager?.abandonAudioFocusRequest(it) } }
    }

    /** 焦点变化：来电/其它播放器抢走时暂停，回来后自动续播；duck 时压低到 20%。 */
    private fun onAudioFocusChange(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                duckedByFocus = false
                applyVolumeToPlayer()
                if (resumeOnFocusGain) {
                    resumeOnFocusGain = false
                    // 同一入口：续播时 playbackStarted 已是 true，天然不会再多等那 300 ms
                    startPlayback()
                }
            }

            AudioManager.AUDIOFOCUS_LOSS -> {
                resumeOnFocusGain = false
                hasAudioFocus = false
                if (player.isPlaying) player.pause()
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (player.isPlaying) {
                    resumeOnFocusGain = true
                    player.pause()
                }
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // 判据看播放器增益：手势路径 ≤100% 恒 1.0、恢复路径 = App 倍率（可 <1），
                // 两种口径下都不能拿 playbackVolume 代替（2026-11-29 修注释）
                if (playerGain > 0.2f) {
                    duckedByFocus = true
                    applyVolumeToPlayer()
                }
            }
        }
    }

    // ------------------------------------------------------------------ 音频输出路由（蓝牙）

    private fun registerAudioDeviceCallback() {
        val manager = audioManager ?: return
        if (audioDeviceCallbackRegistered) return
        audioDeviceCallbackRegistered = runCatching {
            manager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
            true
        }.getOrElse { t ->
            AppLog.w(TAG, "注册音频设备回调失败（蓝牙热切换将不生效）", t)
            false
        }
    }

    private fun unregisterAudioDeviceCallback() {
        if (!audioDeviceCallbackRegistered) return
        audioDeviceCallbackRegistered = false
        runCatching { audioManager?.unregisterAudioDeviceCallback(audioDeviceCallback) }
    }

    /**
     * 当前**实际出声**的输出设备。
     *
     * 用 `getAudioDevicesForAttributes`（API 33，本工程 minSdk 33）：它按"这条音频属性会从哪出声"回答，
     * 比 `getDevices(GET_DEVICES_OUTPUTS)`（列出所有挂着的设备，分不清哪个在用）准确。
     * 取不到就当未知——只在"确实判定为蓝牙"时才重建，宁可不做，也不要在外放上瞎重建。
     */
    private fun routedOutputDevice(): AudioDeviceInfo? = runCatching {
        audioManager?.getAudioDevicesForAttributes(mediaAttributes)?.firstOrNull()
    }.getOrNull()

    private fun onAudioRouteMaybeChanged(reason: String) {
        if (released) return
        val type = routedOutputDevice()?.type
        AppLog.i(TAG, "音频输出设备变化（" + reason + "）：路由 " + VlcAudioRoute.label(type))
        // 暂停/未播不动：重建要重载一遍媒体，暂停时做这件事只是打扰（2026-11-25 口径）
        if (!player.isPlaying) return
        if (type == null || !VlcAudioRoute.isBluetooth(type)) return
        reapplyAudioOutput(reason)
    }

    /**
     * 路由换成蓝牙后重建音频输出。
     *
     * 两步都要：
     * 1. `setAudioOutput("android_audiotrack")`——把"下一次建 aout 用哪个模块"钉住
     *    （javap 核对过 3.7.7 确有 `public synchronized boolean setAudioOutput(String)`）；
     * 2. **重新装载同一媒体**——已经建好的 aout 不会因为 setAudioOutput 而替换，只有新输入才会按
     *    当前路由重建 AudioTrack。这就是 [restartAfterEnded] 那条"重装媒体"的路径，位置靠 `:start-time` 续上。
     *
     * 退化：setAudioOutput 返回 false 或抛异常都照走第 2 步——重载本身就能让 LibVLC 在新路由上
     * 重建 AudioTrack（模块仍是显式传的 android_audiotrack）。
     */
    private fun reapplyAudioOutput(reason: String) {
        val src = media ?: return
        val now = SystemClock.elapsedRealtime()
        // 防抖：一次插拔常常连着来好几条回调，重建是"重载媒体"，不能连着做几遍
        if (now - lastRouteRestartAtMs < ROUTE_RESTART_MIN_INTERVAL_MS) return
        lastRouteRestartAtMs = now
        val position = positionMs()
        val switched = runCatching {
            player.setAudioOutput(VlcAudioRoute.AOUT_ANDROID_AUDIOTRACK)
        }.getOrElse { t ->
            AppLog.w(TAG, "setAudioOutput 失败，改走重载媒体退化路径", t)
            false
        }
        AppLog.i(
            TAG,
            "蓝牙路由重建音频输出（" + reason + "）：setAudioOutput=" + switched + "，位置 " + position + " ms",
        )
        loadMedia(src, startMs = position)
        // 重建音轨是"重载后立刻播"：先钉住 playbackStarted（否则统一入口会再等一轮蓝牙预热，
        // 续播白白拖 300 ms），再走统一入口
        playbackStarted = true
        startPlayback()
    }

    /**
     * 蓝牙起播预热：当前路由是蓝牙就晚一点 play，返回 true 表示"已经排好了延迟起播"。
     *
     * 时长来自 [VlcAudioRoute.warmupDelayMs]（Classic 300 ms / LE 100 ms，与 VLC 上游 MR !9669 同口径）。
     */
    private fun scheduleBluetoothWarmupIfNeeded(): Boolean {
        val type = routedOutputDevice()?.type ?: return false
        val delay = VlcAudioRoute.warmupDelayMs(type)
        if (delay <= 0L) return false
        val host = attachedView ?: defaultVideoLayout
        host.removeCallbacks(delayedPlayRunnable)
        delayedPlayPending = true
        AppLog.i(TAG, "蓝牙输出（" + VlcAudioRoute.label(type) + "）起播预热 " + delay + " ms")
        host.postDelayed(delayedPlayRunnable, delay)
        return true
    }

    /** 撤掉还没到点的蓝牙预热（pause / release 调；不撤就是"暂停了自己又响起来"）。 */
    private fun cancelBluetoothWarmup() {
        if (!delayedPlayPending) return
        delayedPlayPending = false
        attachedView?.removeCallbacks(delayedPlayRunnable)
        defaultVideoLayout.removeCallbacks(delayedPlayRunnable)
    }

    override fun setResizeMode(mode: ResizeMode) {
        resize = mode
        (attachedView as? VlcVideoSurface)?.setResizeMode(mode)
        // 旧 VLCVideoLayout 路径仍交给 VLC；自算缩放路径不依赖它
        runCatching { player.setVideoScale(mode.toVlcScaleType()) }
    }

    override fun setDecoderMode(mode: DecoderMode) {
        if (mode == this.mode) return
        this.mode = mode
        AppLog.i(TAG, "LibVLC 解码模式切换为「" + mode.label + "」：avcodec-hw 是实例级选项，重建 LibVLC 管线")
        rebuildPipeline()
    }

    /**
     * 诊断卡一行：解码档位、网络缓存，外加 **aout 模块 / 当前路由 / 播放器音量**（2026-11-25）。
     *
     * 后三项是「视频没声音」的排障三件套：模块选错、路由没跟到蓝牙耳机、音量被拖到 0，
     * 三者互不相干，都得能一眼看出来。音量同时报两个数（2026-11-28 需求 A 之后两者不再相等）：
     * `player.volume`（0..200 的**播放器增益**，100 = 原样）与 App 侧刻度（用户看到的 %）——
     * 前者报 100 而 App 报 100% 是正常现象（响度由系统媒体音量承载），报 0 才是真把增益压到零了。
     * 注：LibVLC 3.7.7 没有公开的「当前 aout」getter（javap 核对过），这里报的是我们显式传下去的模块名。
     */
    override fun metricsLine(): String {
        val playerVolume = runCatching { player.volume }.getOrDefault(-1)
        return "LibVLC · " + mode.label +
            " · 网络缓存 " + cache.sanitized().networkCachingMs + " ms" +
            " · 输出 " + VlcAudioRoute.AOUT_ANDROID_AUDIOTRACK +
            " · 路由 " + VlcAudioRoute.label(routedOutputDevice()?.type) +
            " · 音量 " + playerVolume + "%（增益）· App " + (playbackVolume * 100f).roundToInt() + "%"
    }

    override fun positionMs(): Long = player.time.coerceAtLeast(0L)

    override fun durationMs(): Long = player.length.coerceAtLeast(0L)

    override fun recoverVideoOutput() {
        val view = attachedView ?: return
        val wasPlaying = player.isPlaying
        AppLog.i(TAG, "后台回前台：重新挂载视频输出（wasPlaying=" + wasPlaying + "）")
        runCatching { player.detachViews() }
        videoOutputAttached = false
        pendingPlay = wasPlaying
        when (view) {
            is VLCVideoLayout -> attachLayoutIfReady(view)
            is VlcVideoSurface -> attachSurfaceIfReady(view)
        }
    }

    override fun release() {
        if (released) return
        released = true
        pendingPlay = false
        cancelBluetoothWarmup()
        // 设备回调必须在这里注销：注册的是 engine 自己的匿名对象，不注销就是一条泄漏的 AudioManager 引用
        unregisterAudioDeviceCallback()
        attachedView?.removeCallbacks(outputRetryRunnable)
        (attachedView as? VlcVideoSurface)?.let { surface ->
            surface.removeCallbacks(pendingPlayRunnable)
            surface.removeCallbacks(outputRetryRunnable)
            surface.removeOnLayoutChangeListener(surfaceLayoutListener)
            surface.removeOnAttachStateChangeListener(surfaceAttachListener)
        }
        videoOutputAttached = false
        (attachedView as? VLCVideoLayout)?.let { layout ->
            layout.removeOnAttachStateChangeListener(attachStateListener)
            layout.removeOnLayoutChangeListener(surfaceLayoutListener)
        }
        try {
            player.setEventListener(null)
            player.detachViews()
            player.release()
        } catch (t: RuntimeException) {
            AppLog.w(TAG, "释放 MediaPlayer 时出错", t)
        }
        try {
            libVlc.release()
        } catch (t: RuntimeException) {
            AppLog.w(TAG, "释放 LibVLC 时出错", t)
        }
        abandonAudioFocus()
        media = null
        attachedView = null
        // 释放是离开 Ended 的另一条明确路径：没有媒体了，回 Idle 才是实话（见 [EngineStateLatch.reset]）
        resetTo(EngineState.Idle)
    }

    // ------------------------------------------------------------------ 内部实现

    private fun buildLibVlc(mode: DecoderMode): LibVLC {
        val safe = cache.sanitized()
        return LibVLC(
            appContext,
            arrayListOf(
                // 显式钉住 aout（2026-11-25）：不传的话 LibVLC 会按 HWDecoderUtil 的 SoC 表自己猜。
                // javap 核对 3.7.7：LibVLC(Context, List) 先扫一遍调用方选项，**只有没人传 "--aout="**
                // 才补一条——表里只有 Amazon 机型猜 opensles，其余一律 android_audiotrack。
                // 所以这里传值 ⇒ 库不会覆盖；同时把"小米会不会被猜成 opensles"这个变量彻底消掉
                // （opensles 在蓝牙路由上更容易碰到开流失败，且它没有 AudioTrack 那套路由跟随能力）。
                "--aout=" + VlcAudioRoute.AOUT_ANDROID_AUDIOTRACK,
                "--no-video-title-show",
                "--no-snapshot-preview",
                "--network-caching=" + safe.networkCachingMs,
                "--file-caching=" + safe.fileCachingMs,
            ),
        )
    }

    private fun buildPlayer(): MediaPlayer = MediaPlayer(libVlc).apply {
        setEventListener(listener)
    }

    /**
     * 重建 LibVLC 管线（改解码档位）：保留位置/倍速/播放状态/媒体与视图挂载。
     *
     * 代价：一次完整的解码器重启（短暂黑屏 + 重新缓冲），属用户主动改档位的低频操作。
     */
    private fun rebuildPipeline() {
        val position = positionMs()
        val wasPlaying = player.isPlaying
        val currentSpeed = playbackSpeed
        val currentMedia = media
        try {
            player.setEventListener(null)
            player.detachViews()
            player.release()
        } catch (t: RuntimeException) {
            AppLog.w(TAG, "重建前释放 MediaPlayer 出错", t)
        }
        libVlc.release()
        libVlc = buildLibVlc(mode)
        player = buildPlayer()
        attachedView?.let { attachVideoOutput(it) }
        if (currentMedia != null) {
            setMedia(currentMedia)
            player.rate = currentSpeed
            if (position > 0L) seekTo(position)
            if (wasPlaying) play()
        } else {
            // 重建管线时没有媒体：既没有"在播"也没有"播完"，只能是 Idle（显式重置）
            resetTo(EngineState.Idle)
        }
        // 新 MediaPlayer 的音量是默认的 100%：重建后必须把当前音量再写回去，否则切一次解码档位
        // 音量就跳回满格（2026-11-25）。这里写的是"新实例的目标音量"，真正生效还要等 aout 建立，
        // 所以 [onVlcEvent] 的 Playing 分支会再补一次。
        applyVolumeToPlayer()
    }

    private fun onVlcEvent(event: MediaPlayer.Event) {
        when (event.type) {
            MediaPlayer.Event.Opening -> moveTo(EngineState.Preparing)

            // Vout 出现后视频尺寸/画面窗口才稳定：自算缩放容器拿到轨道尺寸，重排一次
            MediaPlayer.Event.Vout -> {
                (attachedView as? VlcVideoSurface)?.removeCallbacks(outputRetryRunnable)
                updateVideoSize()
                updateVideoWindowSize()
                applyVideoScale()
            }

            MediaPlayer.Event.ESAdded,
            MediaPlayer.Event.ESSelected,
            -> updateVideoSize()

            // 100 = 缓冲完成。VLC 在 Playing 之后还可能补发一次 Buffering(100)，
            // 如果一律当 Preparing，界面会一直停在“正在缓冲…”（真机截图复现）。
            MediaPlayer.Event.Buffering -> moveTo(
                if (event.buffering >= 100f) EngineState.Ready else EngineState.Preparing,
            )
            MediaPlayer.Event.Playing -> {
                (attachedView as? VlcVideoSurface)?.removeCallbacks(outputRetryRunnable)
                // 音量要等音频输出（aout）真的起来再写一次（2026-11-25）：在此之前下发的音量
                // 可能被 LibVLC 丢弃——表现就是切内核/切解码档位/重进播放页后音量留在 100%。
                applyVolumeToPlayer()
                moveTo(EngineState.Ready)
            }

            // **Stopped 不能盖掉 Ended**（2026-11-20）：LibVLC 播完时同一个输入线程会先发
            // EndReached、紧接着发 Stopped（INPUT_EVENT_DEAD），见 [moveTo] 的说明。
            MediaPlayer.Event.Paused,
            MediaPlayer.Event.Stopped,
            MediaPlayer.Event.SeekableChanged,
            MediaPlayer.Event.LengthChanged,
            -> moveTo(EngineState.Ready)

            MediaPlayer.Event.EndReached -> {
                abandonAudioFocus()
                // 这条日志是"播完钩子真的到了"的现场证据（真机排障要它）
                AppLog.i(TAG, "LibVLC 播完（EndReached）：位置 " + positionMs() + " / 时长 " + durationMs())
                moveTo(EngineState.Ended)
            }
            MediaPlayer.Event.EncounteredError -> moveTo(
                EngineState.Error(
                    "LibVLC 无法播放该媒体（" + (media?.displayName ?: "未知媒体") + "），可尝试改解码模式或换回 Media3 内核",
                ),
            )

            else -> Unit
        }
    }

    /**
     * **内核事件**的唯一入口：播完是终态，普通事件不许把它冲掉。
     *
     * 现场链路（VLC 3.0，`src/input/input.c` 的 `Run()`）：
     * `MainLoop()` → `End()` → `input_ChangeState(END_S)` ⇒ `libvlc_MediaPlayerEndReached`
     * → （同一线程紧接着）`input_SendEventDead()` ⇒ `libvlc_MediaPlayerStopped`。
     * 以前 `Stopped` 直接写 Ready，播放页 500 ms 一轮的采样永远看不到 Ended，
     * 「开着循环，播完也不自动下一集」的根因就在这里。
     *
     * 适用：LibVLC 回调、prepare()/play() 的"输出未就绪"、各类失败上报。
     * 不适用：换源与释放——那两条是"这一遍结束了/换了一个"，走 [resetTo]。
     */
    private fun moveTo(next: EngineState) = stateHolder.event(next)

    /**
     * **显式重置**的唯一入口：只有 [setMedia]（换片 → Preparing）与 [release]（释放 → Idle）能调。
     *
     * 这是离开 [EngineState.Ended] 的合法方式；别的调用点想让状态动，请走 [moveTo]。
     * 特别地："播完再播"不要在这里重置——交给 [play] 里的 [restartAfterEnded]（重新装载同一个媒体），
     * 否则 Ended 被提前清掉，play() 会跳过重启、对着已死的输入线程发 PLAYING_S（静默无反应）。
     */
    private fun resetTo(next: EngineState) = stateHolder.reset(next)

    /** [ResizeMode] → LibVLC 的画面缩放档位。 */
    private fun ResizeMode.toVlcScaleType(): MediaPlayer.ScaleType = when (this) {
        ResizeMode.FIT -> MediaPlayer.ScaleType.SURFACE_BEST_FIT
        ResizeMode.CROP -> MediaPlayer.ScaleType.SURFACE_FIT_SCREEN
        ResizeMode.STRETCH -> MediaPlayer.ScaleType.SURFACE_FILL
        ResizeMode.ORIGINAL -> MediaPlayer.ScaleType.SURFACE_ORIGINAL
    }

    private companion object {
        const val TAG = "engine"

        /** 路由变化重建的最小间隔：一次插拔会连发多条设备回调，重建 = 重载媒体，不能连着做几遍。 */
        const val ROUTE_RESTART_MIN_INTERVAL_MS = 1_200L
    }
}
