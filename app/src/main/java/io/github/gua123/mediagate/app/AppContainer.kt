package io.github.gua123.mediagate.app

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import android.provider.Settings
import android.util.LruCache
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.room.Room
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import io.github.gua123.mediagate.R
import io.github.gua123.mediagate.core.common.AppLog
import io.github.gua123.mediagate.core.common.redactForLog
import io.github.gua123.mediagate.core.common.redactPath
import io.github.gua123.mediagate.core.common.redactUrl
import io.github.gua123.mediagate.core.model.Caps
import io.github.gua123.mediagate.core.model.MediaKind
import io.github.gua123.mediagate.core.model.MediaKindGuesser
import io.github.gua123.mediagate.core.common.ErrorText
import io.github.gua123.mediagate.core.crypto.CredentialCipher
import io.github.gua123.mediagate.core.crypto.KeystoreCredentialCipher
import io.github.gua123.mediagate.core.database.MediaGateDatabase
import io.github.gua123.mediagate.core.model.RemoteEntry
import io.github.gua123.mediagate.core.network.AddressFallbackProbe
import io.github.gua123.mediagate.core.network.AddressSelector
import io.github.gua123.mediagate.core.network.AndroidNetworkMonitor
import io.github.gua123.mediagate.core.network.NetworkContext
import io.github.gua123.mediagate.core.network.ProtocolKind
import io.github.gua123.mediagate.core.network.SelectableAddress
import io.github.gua123.mediagate.data.storage.api.PrefetchTargets
import io.github.gua123.mediagate.data.storage.api.CacheBudget
import io.github.gua123.mediagate.data.storage.api.SegmentedCacheBackend
import io.github.gua123.mediagate.data.storage.api.StorageBackend
import io.github.gua123.mediagate.data.storage.api.TimeoutStorageBackend
import io.github.gua123.mediagate.data.storage.api.RangeStream
import io.github.gua123.mediagate.data.storage.api.StorageException
import io.github.gua123.mediagate.data.storage.ftp.FtpStorageBackend
import io.github.gua123.mediagate.data.storage.local.LocalBackends
import io.github.gua123.mediagate.data.storage.sftp.HostKeyVerifier
import io.github.gua123.mediagate.data.storage.sftp.PersistentKnownHostsStore
import io.github.gua123.mediagate.data.storage.sftp.KnownHostsStore
import io.github.gua123.mediagate.data.storage.sftp.SftpHostKeyPolicy
import io.github.gua123.mediagate.data.storage.sftp.SftpStorageBackend
import io.github.gua123.mediagate.data.storage.sftp.TofuHostKeyVerifier
import io.github.gua123.mediagate.data.storage.webdav.WebDavConfig
import io.github.gua123.mediagate.data.storage.webdav.WebDavStorageBackend
import io.github.gua123.mediagate.feature.browser.BrowserEnvironment
import io.github.gua123.mediagate.feature.browser.BrowserRootState
import io.github.gua123.mediagate.feature.browser.RootModeKind
import io.github.gua123.mediagate.feature.connections.ConnectionBackends
import io.github.gua123.mediagate.feature.connections.ConnectionEndpoints
import io.github.gua123.mediagate.feature.connections.ConnectionRecord
import io.github.gua123.mediagate.feature.connections.ConnectionRepository
import io.github.gua123.mediagate.feature.connections.ConnectionsEnvironment
import io.github.gua123.mediagate.feature.player.audio.AudioPlaybackSnapshot
import io.github.gua123.mediagate.feature.player.audio.AudioPlayerEnvironment
import io.github.gua123.mediagate.feature.player.audio.AudioPlayerMath
import io.github.gua123.mediagate.feature.player.audio.AudioRepeatMode
import io.github.gua123.mediagate.feature.viewer.image.ImageTooLargeException
import io.github.gua123.mediagate.feature.viewer.image.ImageViewerEnvironment
import io.github.gua123.mediagate.feature.viewer.image.MAX_VIEWER_IMAGE_BYTES
import io.github.gua123.mediagate.feature.player.video.SeekPreviewPlan
import io.github.gua123.mediagate.feature.player.video.VideoPipActionSink
import io.github.gua123.mediagate.feature.player.video.VideoPipHost
import io.github.gua123.mediagate.feature.player.video.VideoPlaybackHost
import io.github.gua123.mediagate.feature.player.video.VideoPlayerEnvironment
import io.github.gua123.mediagate.feature.player.video.VideoPlayerMath
import io.github.gua123.mediagate.feature.player.video.ControlsAutoHide
import io.github.gua123.mediagate.feature.player.video.VideoPlayerPreferences
import io.github.gua123.mediagate.feature.settings.SettingsConnectionUi
import io.github.gua123.mediagate.feature.viewer.image.ViewerMath
import io.github.gua123.mediagate.core.common.Breadcrumbs
import kotlinx.coroutines.delay
import io.github.gua123.mediagate.feature.browser.EntrySort
import io.github.gua123.mediagate.feature.browser.EntrySorter
import io.github.gua123.mediagate.feature.player.video.TsIndexInfo
import io.github.gua123.mediagate.feature.player.video.TimestampRepairOutcome
import io.github.gua123.mediagate.feature.update.SignatureCheck
import io.github.gua123.mediagate.feature.update.UpdateEnvironment
import io.github.gua123.mediagate.feature.update.UpdateManifest
import io.github.gua123.mediagate.feature.update.UpdateSource
import io.github.gua123.mediagate.core.download.DownloadProgress
import io.github.gua123.mediagate.core.download.HttpTransport
import io.github.gua123.mediagate.core.download.HttpUrlConnectionTransport
import io.github.gua123.mediagate.media.ffmpeg.FfmpegKitRunner
import io.github.gua123.mediagate.media.ffmpeg.FfmpegProgress
import io.github.gua123.mediagate.media.ffmpeg.TimestampRepair
import io.github.gua123.mediagate.media.ffmpeg.TimestampRepairResult
import io.github.gua123.mediagate.media.engine.DecoderMode
import io.github.gua123.mediagate.media.engine.EngineKind
import io.github.gua123.mediagate.media.engine.ExoPlayerEngine
import io.github.gua123.mediagate.media.engine.PlayerEngine
import io.github.gua123.mediagate.media.engine.VlcCacheConfig
import io.github.gua123.mediagate.media.engine.VlcCachePolicy
import io.github.gua123.mediagate.media.engine.VlcEngine
import io.github.gua123.mediagate.media.engine.VlcProbeService
import io.github.gua123.mediagate.media.playback.BackendDataSourceFactory
import io.github.gua123.mediagate.media.proxy.LoopbackHttpProxy
import io.github.gua123.mediagate.media.thumbnail.EmbeddedArtworkExtractor
import io.github.gua123.mediagate.data.storage.api.asRandomAccessSource
import io.github.gua123.mediagate.media.thumbnail.FrameExtractor
import io.github.gua123.mediagate.media.thumbnail.FfmpegFrameExtractor
import io.github.gua123.mediagate.media.thumbnail.ImagePreviewPipeline
import io.github.gua123.mediagate.media.thumbnail.ImageThumbnailExtractor
import io.github.gua123.mediagate.media.thumbnail.MediaMetadataRetrieverFrameExtractor
import io.github.gua123.mediagate.media.playback.PlaybackProgressStore
import io.github.gua123.mediagate.media.thumbnail.ThumbnailCache
import io.github.gua123.mediagate.media.thumbnail.ThumbnailRepository
import io.github.gua123.mediagate.media.tsext.openRandomAccessSource
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

/**
 * 手写 DI 容器（不引 Hilt）——`:app` 的应用级单例，由 [io.github.gua123.mediagate.MediaGateApplication]
 * 在 `onCreate` 创建并持有。
 *
 * 它负责四件事（R12 / R5 / R2 / R1）：
 * 1. **根目录设置**：[RootSettings] 用 DataStore Preferences 持久化「模式 + 路径/树 URI」，
 *    并对外暴露 [rootConfig]（首页展示用）；
 * 2. **当前根目录的后端**：配置一变就创建新的 [StorageBackend]
 *    （SAF → `SafStorageBackend`；全盘 → `FileStorageBackend`），并关闭旧实例，
 *    以 [BrowserEnvironment.root] 的形式提供给 :feature:browser；
 * 3. **缩略图仓库**：懒加载 [ThumbnailRepository]（两级缓存 + MMR 主策略 + FFmpeg 兜底 +
 *    M1-F 的音频内嵌封面与图片缩略图两条分支）；
 * 4. **图片查看器**（M1-F，R1）：实现 [ImageViewerEnvironment]，复用同一个当前后端
 *    给 :feature:viewer-image 列同目录图片、按上限读取整张图片；
 * 5. **音频播放**（M1-G，R1/R18）：实现 [AudioPlayerEnvironment]，用 [AudioSessionController]
 *    连上 :media:playback 的 MediaSessionService（MediaController），给 :feature:player-audio
 *    提供「当前后端 + 队列 + 播放状态 + 命令」，并持有断点续播存储（R18）。
 *
 * 权限动作（拉起 SAF 选择器 / 跳「所有文件访问」设置页）也收在这里，页面只调方法，
 * 不各自拼 Intent。所有耗时动作都跑在 [ioScope] 或 `Dispatchers.IO` 上。
 */
class AppContainer(context: Context) :
    BrowserEnvironment,
    ImageViewerEnvironment,
    AudioPlayerEnvironment {

    private val appContext: Context = context.applicationContext

    /**
     * 应用级协程作用域：只做「订阅配置 → 换后端」这类长生命周期的小任务。
     *
     * **不能用 [Dispatchers.Default]**（2026-11-21 P1）。这个 scope 同时是
     * `SegmentedCacheBackend` 的 `readAheadScope`（见 [installRemoteRoot]）与
     * `CacheQueueController` 的 scope：预读/段下载的编排、手动缓存队列都跑在它上面。
     * Default 只有「CPU 核数」个线程（手机 8 个左右），一旦有阻塞调用漏进来（JSch / FTP / 文件落盘），
     * 线程会被整片占死，Compose 与播放状态的协程调度跟着一起抖——那一夜真机上
     * `DefaultDispatch` 就是崩溃线程名。IO 池按阻塞设计（默认 64 线程、空闲回收），
     * 而真正吃线程的存储阻塞还有 StorageDispatchers 的许可闸门兜着（见那个文件的注释）。
     */
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val settings = RootSettings(appContext)

    /** 「当前连接」（R8）的持久化：只存一个 id，连接本体在三张表里。 */
    private val connectionSettings = ConnectionSettings(appContext)

    // ------------------------------------------------------------ 连接管理（R2/R6/R7/R8）
    // 四协议都真正接进 App：本地双模式（R12）、WebDAV、SFTP、FTP —— 见 applyCurrentConnection

    /**
     * 连接/地址/选路三张表的数据库（plan 第 7 章）。
     *
     * 懒加载：冷启动不做任何数据库 IO，只有进连接页（或选中了某个连接）才建库。
     * 建库时带上 [MediaGateDatabase.MIGRATIONS]，v1 → v2 只是新增 `network_rule` 表，旧数据原样保留。
     */
    private val database: MediaGateDatabase by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        Room.databaseBuilder(appContext, MediaGateDatabase::class.java, MediaGateDatabase.NAME)
            .addMigrations(*MediaGateDatabase.MIGRATIONS)
            .build()
    }

    /** 凭据加解密（R6）：Android Keystore + AES-GCM，密码只以密文进 `secretRef`。 */
    private val credentialCipher: CredentialCipher by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        KeystoreCredentialCipher(appContext)
    }

    /** 连接仓储（R8）：三张表的读写 + 密码加解密。 */
    private val connectionRepository: ConnectionRepository by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ConnectionRepository(database, credentialCipher)
    }

    /**
     * 网络现场监听（R7，plan 4.5 的 `NetworkCallback`）。
     *
     * 懒加载 + [AndroidNetworkMonitor.start]：只有真的要看连接/选路时才注册回调，
     * 冷启动不占用系统回调名额。
     */
    private val networkMonitorLazy: Lazy<AndroidNetworkMonitor> =
        lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
            AndroidNetworkMonitor(appContext).also { it.start() }
        }

    private val networkMonitor: AndroidNetworkMonitor by networkMonitorLazy

    /**
     * 选路探测（**R7**，2026-10-25 用户要求「先内网后外网」）：
     * 首选地址 TCP 不通时自动改用下一条（局域网 → 公网，或按连接偏好反过来）。
     */
    private val addressFallbackProbe = AddressFallbackProbe()

    /** 上次 Activity 进入后台的 elapsedRealtime；用于前台恢复时判断"离开够久"。 */
    private var hostPausedAtElapsed: Long = 0L

    /** 前台恢复重建远端后端的任务（避免重复并发）。 */
    private var foregroundReconnectJob: kotlinx.coroutines.Job? = null

    /** 播放页是否还开着（播放页 init/onCleared 设置；开着时前台恢复不重建后端）。 */
    @Volatile
    private var videoPlayerVisible: Boolean = false

    /** 当前网络现场（R7：网络能力是判定顺序的第一环）。 */
    val networkContext: StateFlow<NetworkContext> get() = networkMonitor.context

    /**
     * Activity 进入后台（2026-11-15 用户反馈：后台再打开后远端连接断开，重启 App 才恢复）。
     *
     * 只记时间，不立刻拆连接——后台播放还要用。
     */
    fun onHostPaused() {
        hostPausedAtElapsed = android.os.SystemClock.elapsedRealtime()
    }

    /**
     * Activity 回到前台：离开超过 2 秒且没有音频/视频正在播时，**主动重建远端后端**。
     *
     * 为什么不只靠 NetworkCallback：VPN/系统休眠/后台冻结常常让 socket 静默死掉，
     * 但网络现场没变，NetworkCallback 不会发；旧后端之后每次 list/read 都失败。
     * 重建后浏览器会拿到新 backend 并自动重列当前目录；播放中（音频/视频会话）不动，
     * 避免把正在播的流拆掉。
     */
    fun onHostResumed() {
        val pausedAt = hostPausedAtElapsed
        hostPausedAtElapsed = 0L
        if (pausedAt == 0L) return
        if (android.os.SystemClock.elapsedRealtime() - pausedAt < FOREGROUND_RECONNECT_MIN_BG_MS) return
        val record = currentRemoteRecord ?: return
        if (videoPlayerVisible || videoSession.videoSessionSource != null || playbackActive.value) return
        foregroundReconnectJob?.cancel()
        foregroundReconnectJob = ioScope.launch {
            AppLog.i(TAG, "前台恢复：重建远端连接 " + record.name)
            Breadcrumbs.mark("前台恢复：重建远端连接 " + record.name)
            remoteSignature = null
            applyCurrentConnection(record, networkMonitor.context.value)
        }
    }

    /** 当前连接 id（R8）；null = 用首页选择的本地根目录。 */
    private val currentConnectionId: StateFlow<Long?> =
        connectionSettings.currentId.stateIn(ioScope, SharingStarted.Eagerly, null)

    /**
     * 设置页展示用的「当前连接」（R7/R8）：连接名 + 协议 + 当前网络下的首选地址与判定依据。
     *
     * 与浏览器真正用的后端同源（同一份记录、同一个 [AddressSelector]），所以设置页写的就是
     * 播放器实际会连的地址。
     */
    val settingsConnection: StateFlow<SettingsConnectionUi> =
        combine(
            currentConnectionId,
            connectionRepository.connections,
            networkMonitor.context,
        ) { id, records, network ->
            val record = records.firstOrNull { it.id == id }
            if (record == null) {
                SettingsConnectionUi()
            } else {
                val selection = AddressSelector.select(record.selectableAddresses(), network, record.prefer)
                SettingsConnectionUi(
                    name = record.name,
                    protocolText = record.protocolText,
                    primaryAddress = selection.primary?.display,
                    selectionReason = selection.explanation,
                    browsable = record.browsable,
                )
            }
        }.stateIn(ioScope, SharingStarted.Eagerly, SettingsConnectionUi())

    /**
     * 连接管理页的宿主能力（R6/R7/R8）——由 :app 实现，页面只认接口。
     *
     * 用内部类而不是让 [AppContainer] 直接实现：容器里已经有同名的私有属性
     * （database / currentConnectionId / networkContext），直接实现会让"对外能力"和"内部字段"搅在一起。
     */
    val connectionsEnvironment: ConnectionsEnvironment = ConnectionsHost()

    /**
     * **点一下就预取**（2026-10-15 用户反馈「**针对上 G 大小的视频文件进行特殊缓存优化，现在文件第一次点还是会等待时间比较久**」）。
     *
     * 时机的价值：从"手指点下"到"播放页发出第一条 Range 请求"之间还有几百毫秒（导航 + 组合 + 建内核 + 起数据源），
     * 高延迟链路上（实测公网 RTT ≈600 ms）这几百毫秒往往够把一个往返发出去。
     *
     * 抓什么由 `PrefetchTargets.openPlan`（**纯函数、有单测**）算：首段（容器头）＋尾段（moov / cues 常在末尾）
     * ＋续播落点；**≥1 GiB 的大文件多抓两段开头**（大文件的索引与首个关键帧常常不在第一段里）。
     * 几个区间**并发**发出：它们落在不同段上，段级单飞保证不与正在播的请求重复下载（"预取必须让路"仍是硬约束）。
     */
    fun warmUpForOpen(path: String, positionMs: Long = 0L, durationMs: Long = 0L) {
        val cache = remoteCache ?: return
        val segment = networkTuning.tuning.value.segmentBytes
        ioScope.launch {
            runCatching {
                val size = cache.knownSizeOf(path)
                val chunks = PrefetchTargets.openPlan(size, segment, positionMs, durationMs)
                if (chunks.isEmpty()) return@runCatching
                AppLog.i(TAG, "点按预取 " + chunks.size + " 段：" + redactPath(path))
                chunks.forEach { chunk ->
                    launch {
                        runCatching { cache.prefetch(path, chunk.offset, chunk.length) }
                            .onFailure { AppLog.w(TAG, "点按预取失败（不影响播放）：" + redactPath(path), it) }
                    }
                }
            }.onFailure { AppLog.w(TAG, "点按预取准备失败（不影响播放）：" + redactPath(path), it) }
        }
    }

    private inner class ConnectionsHost : ConnectionsEnvironment {

        override val database: MediaGateDatabase get() = this@AppContainer.database

        override val cipher: CredentialCipher get() = this@AppContainer.credentialCipher

        override val currentConnectionId: StateFlow<Long?> get() = this@AppContainer.currentConnectionId

        override suspend fun setCurrentConnection(id: Long?) {
            connectionSettings.setCurrent(id)
        }

        override val networkContext: StateFlow<NetworkContext> get() = this@AppContainer.networkContext
    }

    /**
     * 当前根目录配置（首页展示模式 + 路径；null = 未选择）。
     *
     * 选中本地连接（LOCAL）时会把连接里的目录写回 [RootSettings]（见
     * [applyLocalConnectionRoot]），所以这里始终是最新的本地根目录，首页不会显示过期信息。
     */
    val rootConfig: StateFlow<RootConfig?> =
        settings.config.stateIn(ioScope, SharingStarted.Eagerly, null)

    private val _root = MutableStateFlow<BrowserRootState?>(null)

    /** 浏览器看到的当前根目录（R12 本地双模式 + R8 远端连接）；配置或连接变化后自动换成新的后端实例。 */
    override val root: StateFlow<BrowserRootState?> = _root.asStateFlow()

    /** 本地根目录后端（R12，来自 [RootSettings]）；远端连接生效时它作为备胎保留。 */
    private var localRoot: BrowserRootState? = null

    /** 当前远端连接的后端（**R2**：WebDAV / SFTP / FTP 三种连接共用这一个槽位）。 */
    private var remoteRoot: BrowserRootState? = null

    /** 远端后端的构造指纹：选路结果、根路径、账号、密码有无变化时才重建。 */
    private var remoteSignature: String? = null

    private val _remoteNotice = MutableStateFlow<String?>(null)

    /**
     * 远端连接切不过去时的中文提示（缺密码 / 配置不合法 / 当前网络没有可用地址）。
     *
     * 界面弹一条 Snackbar 后调 [dismissRemoteNotice] 消费掉；成功切过去会自动清空。
     * 有它才不会出现"点过设为当前连接、目录还是本地那套"的哑巴状态。
     */
    val remoteNotice: StateFlow<String?> = _remoteNotice.asStateFlow()

    /** 关掉一次性提示（Snackbar 消费完调用）。 */
    fun dismissRemoteNotice() {
        _remoteNotice.value = null
    }

    // ------------------------------------------------------------ 崩溃诊断（2026-10-03）

    /**
     * 最近一次崩溃的报告全文；没有崩溃过返回 null。
     *
     * 设置页「诊断」卡片直接显示它——自用 sideload 拿不到 logcat，用户把这段粘给我就能定位。
     */
    fun readLatestCrash(): String? = runCatching {
        CrashReporter.latest(appContext)?.readText(Charsets.UTF_8)
    }.getOrNull()

    /** 最近一次崩溃的时间（毫秒）；没有返回 null。 */
    fun latestCrashTimeMs(): Long? = runCatching { CrashReporter.latest(appContext)?.lastModified() }.getOrNull()

    /** 崩溃报告份数。 */
    fun crashReportCount(): Int = runCatching { CrashReporter.reports(appContext).size }.getOrDefault(0)

    /**
     * 上次进程退出原因（现读，形如"内存不足被系统杀掉 · 10-02 07:13"）；正常退出返回 null。
     *
     * **2026-10-03**：用户反馈"点内核闪退却没捕捉到日志"——Java 处理器抓不到的场景（原生崩溃/被系统杀）
     * 至少要能把"上次是怎么没的"摆到界面上。
     */
    fun lastExitSummary(): String? = CrashReporter.lastExitSummary(appContext)

    /** 磁盘上的面包屑（旧 → 新）：原生崩溃时唯一留得下的"最后走到哪一步"。 */
    fun readBreadcrumbs(): List<String> = CrashReporter.readBreadcrumbs(appContext)

    /** 清掉面包屑（与崩溃报告一起清）。 */
    fun clearBreadcrumbs() {
        runCatching { java.io.File(CrashReporter.dir(appContext), "breadcrumbs.txt").delete() }
    }

    /** 清空崩溃报告。 */
    fun clearCrashes() {
        CrashReporter.clear(appContext)
    }

    private val _remoteRootLabel = MutableStateFlow<String?>(null)

    /**
     * 当前远端连接的展示名（如「homedev · 局域网」）；null = 没有远端连接（用本地根目录）。
     *
     * 首页据此把话说清楚：**远端优先**是既有口径（[publishRoot] 里远端后端优先），
     * 但界面原先不体现，用户会以为自己在看本地目录（验收记录里的"文案未统一"）。
     */
    val remoteRootLabel: StateFlow<String?> = _remoteRootLabel.asStateFlow()

    /**
     * SFTP 已知主机指纹（plan 4.9 的 TOFU 落点）。
     *
     * **落库**（2026-10-03 补上，R2）：写穿到 Room 的 `sftp_host_key` 表，
     * 于是"重启后仍认识旧指纹"成立——否则一个被换掉的密钥在冷启动后会被当成新主机按 TOFU 放行，
     * 变更检测等于没做（[TofuHostKeyVerifier] 的规则：变更绝不静默接受）。
     * 换地址 / 重建后端也共享同一份，指纹变了照样拒绝并告警。
     */
    private val knownHosts: KnownHostsStore by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        PersistentKnownHostsStore(RoomHostKeyPersistence(database.hostKeyDao()))
    }

    private val sftpHostKeys: HostKeyVerifier by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        TofuHostKeyVerifier(
            store = knownHosts,
            policy = SftpHostKeyPolicy.TOFU,
            // 2026-11-18 日志脱敏（第二批）：告警文案带「主机:端口」与两枚指纹——指纹是核对依据要留，
            // 主机只留网段。界面/通知用的 event.message 本身不改。
            onChange = { event -> AppLog.w(TAG, redactForLog(event.message, event.host)) },
        )
    }

    /**
     * 已信任的 SFTP 主机指纹（设置页「安全」区块）。
     *
     * 为什么必须有这个出口：TOFU 一旦落库，**服务器真的换了密钥时用户会被永久拒之门外**
     * （拒绝是正确行为，但总得给一条"我看过新指纹，确认是服务器换钥"的路）。
     */
    val trustedHostKeys: StateFlow<List<TrustedHostKey>> =
        database.hostKeyDao().observeAll()
            .map { rows -> rows.map { TrustedHostKey(it.host, it.port, it.keyType, it.sha256, it.md5) } }
            .stateIn(ioScope, SharingStarted.Eagerly, emptyList())

    /** 忘掉某台主机的指纹（下次连接按 TOFU 重新记）。 */
    fun forgetHostKey(host: String, port: Int) {
        knownHosts.remove(host, port)
    }

    /** 忘掉全部（换机 / 大批服务器换钥时用）。 */
    fun forgetAllHostKeys() {
        trustedHostKeys.value.forEach { knownHosts.remove(it.host, it.port) }
    }

    private val _allFilesGranted = MutableStateFlow(hasAllFilesAccess())

    /** 是否已获得「所有文件访问」权限（首页按钮据此决定「去开启」还是「使用」）。 */
    val allFilesGranted: StateFlow<Boolean> = _allFilesGranted.asStateFlow()

    /**
     * 缩略图仓库（R5，plan 4.4）。
     *
     * 懒加载：只有真正进浏览页才建缓存目录与抽帧器；缓存目录落在 App 缓存内（系统可回收）。
     *
     * M1-F 补齐两条分支：音频走 MMR 内嵌封面（[EmbeddedArtworkExtractor]），
     * 图片走「解码 + 按目标宽度重编码」（[ImageThumbnailExtractor]）；
     * [ImagePreviewPipeline] 把编码格式一起带上，缓存文件扩展名才与实际内容一致。
     */
    /**
     * 列表排序（2026-10-03 用户要求）：DataStore 持久化，冷启动即生效。
     *
     * 用 stateIn + Eagerly：浏览页可能在设置读出来之前就组合了，先给默认值（名称升序）不会闪空。
     */
    override val sort: StateFlow<EntrySort> =
        settings.sort.stateIn(ioScope, SharingStarted.Eagerly, EntrySort())

    /** 「上次播放」高亮的数据源（2026-10-03 用户要求）：同步读内存那份，进入浏览页就有值。 */
    override val lastPlayedPath: String? get() = lastPlayed.value

    /** 冷启动是异步读的：浏览页订阅它，值到了再"补跳"到那个文件夹（2026-10-03 真机修复）。 */
    override val lastPlayedPathFlow: StateFlow<String?> get() = lastPlayed

    /** 上次浏览的目录（没有播放记录时的兜底）。 */
    override val lastBrowsedPathFlow: StateFlow<String?> get() = _lastBrowsedPath

    /** 浏览页每次换目录写一次。 */
    override suspend fun setLastBrowsedPath(path: String) {
        rememberLastBrowsed(path)
    }

    /** 改排序并落盘。 */
    override suspend fun setSort(sort: EntrySort) {
        settings.setSort(sort)
    }

    /**
     * 浏览器列目录失败时自愈：重建当前远端后端。
     *
     * 2026-11-15 用户反馈：公网重新打开软件后目录读不出来、连接显示断开；手动在连接页
     * “重新连接”就好。这里把同一动作自动化，避免用户每次手动操作。
     */
    override suspend fun recoverRemoteRoot(): Boolean {
        val record = currentRemoteRecord ?: return false
        AppLog.w(TAG, "浏览器目录读取失败，自动重建远端连接：" + record.name)
        Breadcrumbs.mark("浏览器自愈：重建远端连接 " + record.name)
        // 先真正关掉旧 SFTP 会话/通道，否则新后端会撞上同一个已卡死的会话。
        closeRemoteRoot()
        remoteSignature = null
        applyCurrentConnection(record, networkMonitor.context.value)
        AppLog.i(TAG, "浏览器自愈结果：remoteRoot=" + (remoteRoot != null))
        return remoteRoot != null
    }

    /**
     * **打开文件夹时自动缓存**（**2026-10-14 用户要求**：「可否单文件多线程，并且同时加载多个文件，
     * 定在同文件夹下，连接连接并且在打开文件夹时自动进行缓存」）。
     *
     * 分层实现（"多文件并发"在浏览器层，这里是"**单文件多线程**"）：
     * - **头部**：`PREFETCH_HEAD_SEGMENTS` 段**并发**取（`prefetchParallel`，一次 4 个 Range 请求）
     *   ——高延迟链路上这才是"更快"的来源（并发隐藏每次请求的往返）；
     * - **尾部**：再取 1 段（非 faststart 的 MP4 把 moov 放末尾，播放器一打开就要读它）；
     * - **播放不受影响**：读数据仍走"要哪段取哪段、单请求顺序写完"，而且**按段单飞**保证
     *   预取与播放不会重复下载同一段。
     *
     * 任何失败都只记日志（预取是尽力而为，绝不许影响播放）。
     */
    override suspend fun warmUpFile(path: String) {
        val cache = remoteCache ?: return
        val segment = networkTuning.tuning.value.segmentBytes
        val headBytes = segment * PREFETCH_HEAD_SEGMENTS
        runCatching {
            cache.prefetchParallel(
                path = path,
                offset = 0L,
                length = headBytes,
                concurrency = PREFETCH_CONCURRENCY,
            )
        }.onFailure { AppLog.w(TAG, "打开文件夹预热（头部）失败，不影响播放：" + redactPath(path), it) }
        val size = runCatching { cache.knownSizeOf(path) }.getOrNull() ?: return
        val tail = PrefetchTargets.tailOffset(size, segment, headBytes) ?: return
        runCatching { cache.prefetch(path, tail, segment) }
            .onFailure { AppLog.w(TAG, "打开文件夹预热（尾段）失败，不影响播放：" + redactPath(path), it) }
    }

    override val thumbnails: ThumbnailRepository by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        val imagePreview = ImageThumbnailExtractor()
        ThumbnailRepository(
            cache = ThumbnailCache(rootDir = File(appContext.cacheDir, THUMBNAIL_CACHE_DIR)),
            primary = MediaMetadataRetrieverFrameExtractor(),
            fallback = FfmpegFrameExtractor(workDir = File(appContext.cacheDir, THUMBNAIL_WORK_DIR)),
            audioArtwork = EmbeddedArtworkExtractor(),
            imagePreview = ImagePreviewPipeline(extractor = imagePreview, format = imagePreview.format),
        )
    }

    // ------------------------------------------------------------ 音频播放（M1-G，R1/R18）

    /** 当前后端流：音频页取封面、把路径编成 MediaItem 都用它（换根目录自动跟随）。 */
    private val audioBackend: StateFlow<StorageBackend?> =
        _root.map { it?.backend }.stateIn(ioScope, SharingStarted.Eagerly, null)

    /**
     * MediaController 连接与状态映射。
     *
     * 懒加载：只有真的进音频播放页（或起播）才去 bind 后台服务，冷启动不碰它。
     */
    private val audioSession: AudioSessionController by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        AudioSessionController(appContext, audioBackend, thumbnails)
    }

    /**
     * 断点续播存储（R18）：DataStore 实现，由 [io.github.gua123.mediagate.MediaGateApplication]
     * 通过 PlaybackHost 交给 :media:playback 的后台服务读写。
     */
    val playbackProgress: PlaybackProgressStore = PlaybackProgressSettings(appContext)

    /** 播放状态（来自 MediaController，见 [AudioSessionController]）。 */
    override val state: StateFlow<AudioPlaybackSnapshot> get() = audioSession.state

    /**
     * 当前根目录的后端；尚未选择时为 null。
     *
     * 直接给 [audioBackend] 这条流（与 AudioSessionController 内部那份是同一个实例），
     * 而不是走 audioSession：视频播放页也要这个后端，但不该顺手把音频后台服务绑起来。
     */
    override val backend: StateFlow<StorageBackend?> get() = audioBackend

    /**
     * 列出 [path] 所在目录里的音频（同目录队列，R1）。
     *
     * 复用当前后端与 [AudioPlayerMath.audioEntries] 的过滤/排序口径，与浏览页看到的顺序一致。
     *
     * @throws StorageException 列目录失败（无权限 / 不存在 / 网络…），播放页按分类给中文提示。
     */
    /**
     * **2026-10-03 用户要求**：「需要注意，播放时的列表也需要按照新的排序」⇒ 模块内的名称排序只是
     * 过滤后的兜底，真正的顺序由**用户选定的排序设置**决定（与浏览页、视频播放页同一口径）。
     */
    override suspend fun audioSiblings(path: String): List<RemoteEntry> = withContext(Dispatchers.IO) {
        val entries = AudioPlayerMath.audioEntries(currentBackend().list(parentOf(path), null))
        EntrySorter.sort(entries, settings.sort.first())
    }

    /** 用给定队列起播（R18）：交给后台服务，多首连播由服务的播放列表承担。 */
    override suspend fun play(paths: List<String>, startIndex: Int) {
        audioSession.play(paths, startIndex)
    }

    override fun playAt(index: Int) {
        audioSession.playAt(index)
    }

    override fun togglePlayPause() {
        audioSession.togglePlayPause()
    }

    override fun seekTo(positionMs: Long) {
        audioSession.seekTo(positionMs)
    }

    override fun setSpeed(speed: Float) {
        audioSession.setSpeed(speed)
    }

    override fun setRepeatMode(mode: AudioRepeatMode) {
        audioSession.setRepeatMode(mode)
    }

    // ------------------------------------------------------------ 视频播放（M2-B，R4/R9/R10/R18）

    /**
     * 视频播放页偏好（上次用的内核 + 解码档位，R9/R10）。
     *
     * **在容器构造时就建**（不是懒加载）：DataStore 的第一次读是异步的，早一点开始读，
     * 用户点开视频时拿到的才是上次的选择，而不是"还没读完"的默认值。
     */
    /** 横滑预览帧的小缓存（按"路径 + 5 秒桶"）：拖动时同一段不重复解码。 */

    /** 预览帧专用抽帧器（主策略 MMR；失败就返回 null，不折腾 FFmpeg——预览不值得等）。 */

    /**
     * 网络/缓冲可调参数（**2026-10-03 用户要求**：把并发数开放到设置里，他自己调）。
     *
     * 与 [videoPreferences] 同一考虑：容器构造时就开始读（Eagerly），界面一进来拿到的是真值。
     */
    val networkTuning = NetworkTuningSettings(appContext, ioScope)

    /** 当前远端根目录上的分段缓存实例（设置页读用量、清缓存用）；本地根目录时为 null。 */
    @Volatile
    private var remoteCache: SegmentedCacheBackend? = null

    /** 缓存当前占用字节数（用户要求"设置里增加缓存大小按 GB"，用量一并显示）。 */
    /**
     * **最后一次播放的文件路径**（2026-10-03 用户要求）：启动恢复目录与浏览页高亮都读它。
     *
     * 内存里放一份 StateFlow（界面要同步读），同时写进 DataStore 供下次启动用。
     */
    private val _lastPlayedPath = MutableStateFlow<String?>(null)

    val lastPlayed: StateFlow<String?> = _lastPlayedPath.asStateFlow()

    /** 最后一次浏览的目录（内存一份给界面同步读，异步写盘）。 */
    private val _lastBrowsedPath = MutableStateFlow<String?>(null)

    /** 记住当前浏览的目录（浏览页每次换目录都会调）。 */
    fun rememberLastBrowsed(path: String) {
        if (_lastBrowsedPath.value == path) return
        _lastBrowsedPath.value = path
        ioScope.launch { runCatching { settings.setLastBrowsedPath(path) } }
    }

    private fun rememberLastPlayed(path: String) {
        if (path.isBlank() || _lastPlayedPath.value == path) return
        _lastPlayedPath.value = path
        ioScope.launch { runCatching { settings.setLastPlayedPath(path) } }
    }

    /**
     * **切后台是否自动进画中画**（2026-10-03 用户要求「可以设置软件在后台时是否显示画中画」）。
     *
     * 设置页直接绑它；播放页读同一份偏好（进页面时生效）。
     */
    // 用 getter：这个属性声明在 videoPreferences 之前，直接赋值会踩"属性初始化顺序"（本项目有过 P0）
    val pipAutoEnterSetting: StateFlow<Boolean> get() = videoPreferences.pipAutoEnter

    /** 改画中画开关（落盘）。 */
    suspend fun updatePipAutoEnter(enabled: Boolean) {
        videoPreferences.setPipAutoEnter(enabled)
    }

    /** 控制层隐藏延时（2026-10-03 用户要求）：设置页绑它，播放页读同一份偏好。 */
    val controlsHideSeconds: StateFlow<Int> get() = videoPreferences.controlsHideSeconds

    /** 改控制层隐藏延时（落盘）。 */
    suspend fun updateControlsHideSeconds(seconds: Int) {
        videoPreferences.setControlsHideSeconds(ControlsAutoHide.normalizeSeconds(seconds))
    }

    /** 播放缓冲时间（2026-10-20，设置页绑它；引擎构造时读当前值）。 */
    val bufferSeconds: kotlinx.coroutines.flow.StateFlow<Int> get() = videoPreferences.bufferSeconds

    /** 改播放缓冲时间（落盘；越界值由偏好层夹回）。 */
    suspend fun updateBufferSeconds(seconds: Int) {
        videoPreferences.setBufferSeconds(seconds)
    }

    suspend fun remoteCacheBytes(): Long = remoteCache?.cachedBytes() ?: 0L

    /**
     * **手动缓存队列**（2026-10-15 用户要求：「增加手动批量多个文件的缓存方式，
     * 可以让我不打开对应文件夹就可以缓存视频」）。
     *
     * 单并发、可暂停、可取消；**播放时自动让路**（播放活跃就不开新段）；
     * 下完的文件会被**固定**（不被 LRU 淘汰）——手动点的东西被悄悄清掉比占空间更糟。
     */
    val cacheQueue: CacheQueueController by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        CacheQueueController(
            scope = ioScope,
            segmentBytes = { networkTuning.tuning.value.segmentBytes },
            knownSize = { path -> remoteCache?.knownSizeOf(path) },
            cachedBytesOf = { path -> remoteCache?.cachedBytesOf(path) ?: 0L },
            downloadSegment = { path, offset, length ->
                remoteCache?.downloadSegmentStrict(path, offset, length)
            },
            playbackActive = playbackActive,
        )
    }

    /** 缓存队列的持久化（进程被杀后要能续上，2026-10-19 用户要求「需要加前台服务」）。 */
    private val cacheQueueStore: CacheQueueStore by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        CacheQueueStore(appContext)
    }

    /** 把一批文件加入缓存队列（浏览页长按选中的那些）。 */
    fun enqueueCache(entries: List<Pair<String, String>>) {
        if (entries.isEmpty()) return
        cacheQueue.enqueue(entries)
        // 用户此刻在前台：这是拉起 dataSync 前台服务的唯一合法时机（Android 14+ 不允许后台拉起）
        CacheDownloadService.start(appContext)
    }

    /**
     * 启动时恢复上次没下完的队列（进程被杀之后**接着下**，已下好的段与 .pin 固定都还在）。
     *
     * 放在 init 之后由 [restoreCacheQueue] 调用（容器构造不碰 IO）。
     */
    fun restoreCacheQueue() {
        ioScope.launch {
            val restored = runCatching { cacheQueueStore.load() }.getOrElse { emptyList() }
            if (restored.isEmpty()) return@launch
            AppLog.i(TAG, "恢复缓存队列：" + restored.size + " 项")
            cacheQueue.enqueue(restored)
            CacheDownloadService.start(appContext)
        }
    }

    /** 队列变化时把待处理项落盘（节流交给 take(2) 之后的分支：状态频繁变化不值得每次都写）。 */
    private fun observeCacheQueueForPersistence() {
        ioScope.launch {
            cacheQueue.state
                .map { state -> state.tasks.filter { it.status == CacheTaskStatus.QUEUED || it.status == CacheTaskStatus.RUNNING } }
                .distinctUntilChanged { a, b -> a.map { it.path } == b.map { it.path } }
                .collect { tasks ->
                    runCatching { cacheQueueStore.save(tasks.map { it.path to it.name }) }
                }
        }
    }

    /**
     * 列出一个目录下的**子目录**（2026-10-15 用户要求：「将添加文件夹进队列和清理缓存界面放到一块」——
     * 缓存明细页里要能直接挑文件夹加队列，所以需要一个只列目录的轻量入口）。
     *
     * 只返回目录、按名字排序；列不出来的返回空（界面照常显示"没有子文件夹"）。
     */
    suspend fun listCacheFolders(path: String): List<Pair<String, String>> =
        runCatching {
            currentBackend().list(path, null)
                .filter { it.isDirectory }
                .map { it.path to it.name }
                .sortedBy { it.second.lowercase() }
        }.getOrElse { emptyList() }

    /**
     * 收集「要预约缓存的文件」（2026-10-15 用户要求：「可以不打开对应文件夹就缓存视频」）。
     *
     * 单个视频 → 就它一个；**文件夹 → 递归找里面的视频（含子目录）**。
     * 上限 [CACHE_PICK_MAX_FILES]：防止误点一个大目录把队列塞爆——超出就截断并如实告诉用户
     *（口径与别处一致：宁可少缓存，也不静默干一半）。
     */
    suspend fun collectCacheTargets(path: String, isDirectory: Boolean): CachePickResult {
        if (!isDirectory) {
            val name = path.substringAfterLast('/')
            return if (MediaKindGuesser.guess(name) == MediaKind.VIDEO) {
                CachePickResult(entries = listOf(path to name))
            } else {
                CachePickResult(entries = emptyList(), notVideo = true)
            }
        }
        val backend = currentBackend()
        val found = mutableListOf<Pair<String, String>>()
        var truncated = false
        val queue = ArrayDeque<String>()
        queue += path
        while (queue.isNotEmpty() && !truncated) {
            val dir = queue.removeFirst()
            val entries = runCatching { backend.list(dir, null) }.getOrElse { emptyList() }
            for (entry in entries) {
                if (entry.isDirectory) {
                    queue += entry.path
                    continue
                }
                if (MediaKindGuesser.guess(entry.name) != MediaKind.VIDEO) continue
                if (found.size >= CACHE_PICK_MAX_FILES) {
                    truncated = true
                    break
                }
                found += entry.path to entry.name
            }
        }
        return CachePickResult(entries = found, truncated = truncated)
    }

    /**
     * **缓存明细**（2026-10-15 用户要求：「关于缓存部分，是否可以增加一个可视化界面，告诉我哪些缓存过，哪些没有」）。
     *
     * 纯读盘：列出每个已缓存的文件（显示名 / 已缓存字节 / 段数 / 覆盖率），按占用从多到少。
     */
    suspend fun cachedFileEntries(): List<io.github.gua123.mediagate.data.storage.api.SegmentedCacheBackend.CachedFileEntry> =
        remoteCache?.cachedFiles() ?: emptyList()

    /** 固定/取消固定某个文件的缓存（手动预约的那些默认固定，不被自动清理）。 */
    suspend fun setCachePinned(path: String, pinned: Boolean) {
        remoteCache?.setPinned(path, pinned)
    }

    /** 删掉某一个文件的缓存段；返回释放的字节数。 */
    suspend fun removeCachedFile(
        entry: io.github.gua123.mediagate.data.storage.api.SegmentedCacheBackend.CachedFileEntry,
    ): Long = remoteCache?.removeCached(entry) ?: 0L

    /** 清空缓存，返回释放的字节数。 */
    suspend fun clearRemoteCache(): Long = remoteCache?.clearAll() ?: 0L

    private val videoPreferences: VideoPlayerPreferencesSettings =
        VideoPlayerPreferencesSettings(appContext, ioScope)

    /**
     * LibVLC 的回环 HTTP 代理（**只绑 127.0.0.1**）：VLC 只认 URL，用它复用当前
     * [StorageBackend] 的字节与 Range，WebDAV/SFTP/FTP 不需要第二套取数逻辑。
     */
    private var videoProxy: LoopbackHttpProxy? = null

    /** 当前远端地址的网络标签（LAN / WAN）；本地根目录时为 null（缓存档位见 [VlcCachePolicy]）。 */
    @Volatile
    private var remoteNetworkLabel: String? = null

    /** LibVLC 独立进程探针的结论；null = 本进程还没测过。 */
    private val _vlcUsable = MutableStateFlow<Boolean?>(null)

    /** 探针串行化：多个播放页同时打开时只跑一次（探针本身会拉独立进程）。 */
    private val vlcProbeMutex = Mutex()

    /** “LibVLC 起不来，已改用 Media3”的 Toast 只提示一次，避免每个视频都弹。 */
    private var vlcFallbackNoticeShown = false

    /**
     * 视频播放页的宿主能力（M2-B）：由 MediaGateApp 注入 LocalVideoPlayerEnvironment。
     *
     * **为什么不让 AppContainer 直接实现它**：:feature:viewer-image 的 ImageViewerEnvironment
     * 已经有一个同名同签名的 siblings(path)（列同目录图片），而视频侧要列的是同目录视频/音频。
     * JVM 上一个类只能有一份同签名实现，两个接口的语义又不同（viewer-image 属别的模块，不能改），
     * 所以视频这几个能力收进一个内部实现类——:app 依旧是唯一实现方，页面只认接口。
     */
    val videoPlayerEnvironment: VideoPlayerEnvironment = VideoPlayerHost()

    // ------------------------------------------------------------ 时间戳重建（R3/R11）

    /** 修复产物目录（cacheDir 下，系统可回收）；只在播放修复版期间被视频后端指向。 */
    private val timestampRepairDir: File get() = File(appContext.cacheDir, TS_REPAIR_DIR)

    /**
     * 视频专用的"修复根目录"后端（**只影响视频播放页**）。
     *
     * 时间戳重建的产物落在 App 缓存里，不属于任何用户根目录；如果把全局 [publishRoot] 切过去，
     * 浏览页/音频/图片都会跟着看到缓存目录。所以这里单独给视频一条覆盖流：置位时播放页读到的是
     * 修复目录，退出播放页（[VideoPlayerHost.exitRepairRoot]）立刻恢复。
     */
    private val _videoRepairRoot = MutableStateFlow<BrowserRootState?>(null)

    /** TS 索引（R3/R4）：限量扫描 + 落盘缓存 + 摘要（PCR 标记）。 */
    private val tsIndexPreparer: TsIndexPreparer by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        TsIndexPreparer(File(appContext.cacheDir, TS_INDEX_DIR))
    }

    private val videoBackend: StateFlow<StorageBackend?> =
        combine(audioBackend, _videoRepairRoot) { normal, repaired -> repaired?.backend ?: normal }
            .stateIn(ioScope, SharingStarted.Eagerly, null)

    /**
     * 视频会话控制器（R18 视频侧 / R19 让路）：把播放页借出的内核包成 MediaSession 的会话源，
     * 并在起播时连上 :media:playback 的 `VideoPlaybackService`（通知栏 / 锁屏可控）。
     */
    val videoSession: VideoSessionController = VideoSessionController(
        appContext,
        thumbnails,
        // 会话收起（停止播放 / 退出播放页）后，把"播放期间被推迟"的远端后端重建补上
        onSessionClosed = { flushDeferredPlaybackReconnect() },
    )

    /**
     * 视频会话/通知这条链路的一行自述（设置页诊断卡显示）。
     *
     * 2026-10-15 用户反馈「通知栏还是没有」之后加的：通知栏不出现有三条互相独立的链路
     * （通知权限 / 会话控制器 / 会话源），没有 adb 时**让 App 自己说清是哪一条断了**。
     */
    fun videoSessionDiagnostic(): String = videoSession.diagnostic()

    /**
     * **缓存自述**（2026-10-25 缓存改造）：命中/请求、下载字节、最近吞吐、段大小与预读。
     *
     * 与 [videoSessionDiagnostic] 一起摆进设置页诊断卡——用户截图就能回答
     * "是缓存命中低，还是网络慢"，不必靠猜。
     */
    /** 常见视频编码的硬解覆盖自述（真机诊断；不做开关）。 */
    fun codecDiagnostic(): String = CodecCoverage.summary()

    fun cacheDiagnostic(): String {
        val cache = remoteCache ?: return "缓存：未启用（当前为本地目录或已关闭）"
        val stats = cache.stats()
        val requests = stats.segmentHits + stats.segmentMisses
        val hitRate = stats.hitRate?.let { String.format(java.util.Locale.US, "%.0f%%", it * 100.0) } ?: "—"
        val downloadedMb = stats.downloadedBytes / (1024.0 * 1024.0)
        val throughputMb = stats.recentThroughputBytesPerSec / (1024.0 * 1024.0)
        val tuning = networkTuning.tuning.value
        return String.format(
            java.util.Locale.US,
            "缓存：命中 %d/%d（%s）· 下载 %.1f MB · 最近 %.2f MB/s · 段 %.0f MB · 预读 %d 段",
            stats.segmentHits,
            requests,
            hitRate,
            downloadedMb,
            throughputMb,
            tuning.segmentBytes / (1024.0 * 1024.0),
            cache.readAheadWindowSegments,
        )
    }

    /**
     * **播放预读段数**：设置里的「预读 N 段」是**单连接时代**的经验值（默认 4）。
     *
     * 多连接后端（SFTP 20 会话 × 10 通道）如果只有 4 段在飞，20 条连接里最多 4-5 条在干活，
     * 带宽还是上不去（2026-11-18 实测：200 通道并读才叠加到 23-25 MB/s）。所以按后端并行能力
     * 放大，最多 [MAX_READ_AHEAD_WINDOW] 段 = 20 × 4 MB ≈ 80 MB 在飞：够吃满公网，也不至于把手机顶爆。
     * 单会话后端（WebDAV / FTP 的 caps 是 2-4）保持用户设置不变。
     */
    private fun readAheadWindowFor(caps: Caps, configured: Int): Int =
        // 2026-11-21：逻辑挪进 PrefetchTargets.readAheadWindow（纯函数、有单测）。
        // 顺手修一个设置失效：用户设 0（不预读）以前会被 maxOf 抬成 20 段，
        // 对 SFTP 等于"这个设置项根本关不掉预读"——而预读正是真机读风暴的放大器。
        PrefetchTargets.readAheadWindow(configured, caps.maxParallelReads, MAX_READ_AHEAD_WINDOW)

    /** 视频播放宿主能力（直接复用容器里的后端流、偏好、断点存储与回环代理）。 */
    private inner class VideoPlayerHost : VideoPlayerEnvironment {

        /** 画中画宿主（R13）：由当前 Activity 的桥实现，页面只认接口。 */
        override val pip: VideoPipHost get() = pipHost

        /** 视频后台播放宿主（R18/R19）：会话 + 让路。 */
        override val playback: VideoPlaybackHost get() = videoSession

        override val backend: StateFlow<StorageBackend?> get() = videoBackend

        /**
         * 拖拽预览帧的小缓存（按「路径 + 5 秒桶」；**2026-11-28**，沿用 0.1.42 的做法）。
         *
         * 为什么要缓存：拖动时同一个 5 秒段会被反复经过，而抽一帧是几十到几百毫秒；
         * 用户明确要求「有内存缓存」——32 条 × 240 px WebP 不过几百 KB，换来回拖不重复解码。
         * 只放内存（不落盘）：预览是过程产物，退出播放页就该丢。
         */
        private val previewCache = LruCache<String, ByteArray>(PREVIEW_CACHE_SIZE)

        /**
         * 预览帧专用抽帧器：**只走 MMR**（失败就返回 null，不折腾 FFmpeg）。
         *
         * 与缩略图管线（[ThumbnailRepository] 那套「主策略 + 兜底」）刻意分开：
         * 预览要的是「快」，慢一步就等于没有；FFmpeg 兜底适合慢慢补封面，不适合拖动。
         */
        private val previewExtractor: FrameExtractor = MediaMetadataRetrieverFrameExtractor()

        override fun setPlayerVisible(visible: Boolean) {
            videoPlayerVisible = visible
        }

        override val preferences: VideoPlayerPreferences get() = videoPreferences

        /** 回环代理基址：没有它 LibVLC 没法把字节喂给播放器（起不来时返回 null）。 */
        override val proxyBaseUrl: String?
            get() = runCatching {
                AppLog.i(TAG, "proxyBaseUrl：开始取回环代理")
                requireVideoProxy().baseUrl.also { AppLog.i(TAG, "proxyBaseUrl：OK " + it) }
            }.onFailure { AppLog.w(TAG, "proxyBaseUrl 失败", it) }.getOrNull()

        /** LibVLC 探针结论；null = 还没测（第一次起播会现场测一次）。 */
        override val vlcUsable: Boolean? get() = _vlcUsable.value

        /** 手动重测（探针在独立进程跑，主进程不会崩）。 */
        override fun retestVlc() {
            _vlcUsable.value = null
            ioScope.launch { runCatching { ensureVlcReady() } }
        }

        /**
         * 时间戳重建（R3/R11）：当前后端随机读 → FFmpeg `-fflags +genpts -c copy` 重写 → 落缓存，
         * 然后把**视频后端**切到修复目录，播放页 reload 文件名即可续播修复版。
         */
        override suspend fun repairTimestamps(path: String, onProgress: (Int) -> Unit): TimestampRepairOutcome {
            val backend = videoBackend.value ?: return TimestampRepairOutcome.Failed("还没有选择媒体根目录")
            val dir = timestampRepairDir
            if (!dir.exists()) dir.mkdirs()
            val outFile = File(dir, repairedFileNameOf(path))
            return try {
                val repair = TimestampRepair(FfmpegKitRunner(), File(appContext.cacheDir, TS_REPAIR_WORK_DIR))
                val source = backend.openRandomAccessSource(path)
                val result = source.use {
                    repair.repairToFile(it, outFile, onProgress = { progress -> onProgress(percentOf(progress)) })
                }
                when (result) {
                    is TimestampRepairResult.Success -> {
                        _videoRepairRoot.value = BrowserRootState(
                            mode = RootModeKind.NONE,
                            label = appContext.getString(R.string.root_label_timestamp_repair),
                            displayPath = dir.absolutePath,
                            backend = LocalBackends.file(dir),
                        )
                        AppLog.i(TAG, "时间戳重建完成：" + outFile.name)
                        TimestampRepairOutcome.Repaired(outFile.name)
                    }

                    is TimestampRepairResult.Failure -> {
                        runCatching { outFile.delete() }
                        TimestampRepairOutcome.Failed(result.message)
                    }
                }
            } catch (e: CancellationException) {
                runCatching { outFile.delete() }
                throw e
            } catch (t: Throwable) {
                runCatching { outFile.delete() }
                AppLog.w(TAG, "时间戳重建失败：" + redactPath(path), t)
                TimestampRepairOutcome.Failed(ErrorText.of(t, "时间戳重建失败"))
            }
        }

        /**
         * 准备 TS 索引（R3/R4）：后台限量扫，用于"无 PCR 提示"与拖拽落点预取。
         */
        override suspend fun prepareTsIndex(path: String): TsIndexInfo? {
            val backend = videoBackend.value ?: return null
            val prepared = tsIndexPreparer.prepare(backend, path) ?: return null
            return TsIndexInfo(
                hasPcr = prepared.hasPcr,
                keyframeCount = prepared.index.keyframeCount,
                complete = prepared.complete,
            )
        }

        /**
         * 按索引预取拖拽落点（R4）：索引给出关键帧字节偏移，分段缓存负责把它拉下来。
         *
         * 只有"当前视频后端是分段缓存"时才预取——本地根目录本来就不需要预取。
         */
        /**
         * 落点预取：优先用 TS 索引，**没有索引的普通容器也要预取**（2026-10-03 用户反馈后补）。
         *
         * 没有索引时的估算：`字节偏移 ≈ 位置 / 时长 × 文件大小`——视频码率基本恒定，这个比例足够准，
         * 目的是把"续播/拖拽后要读的那一段"提前拉下来，而不是精确对齐关键帧（那由播放器自己找）。
         */
        override suspend fun prefetchSeek(path: String, positionMs: Long, durationMs: Long) {
            val cache = videoBackend.value as? SegmentedCacheBackend ?: return
            tsIndexPreparer.indexOf(path)?.let { index ->
                val offset = index.seekTarget(positionMs)
                if (offset >= 0L) {
                    cache.prefetchParallel(path, offset, PREFETCH_BYTES, concurrency = 2)
                    return
                }
            }
            val size = runCatching { cache.knownSizeOf(path) }.getOrNull() ?: return
            // 没有索引时的兜底换算由纯函数负责（参数不可用 ⇒ null ⇒ 不动，宁可不动也不瞎猜）
            val offset = PrefetchTargets.offsetForPosition(positionMs, durationMs, size) ?: return
            cache.prefetchParallel(path, offset, PREFETCH_BYTES, concurrency = 2)
        }

        /**
         * 拖拽预览帧（**2026-11-28 用户要求**：「播放页横向拖动进度时，在拖动位置附近显示该时间点的缩略图」）。
         *
         * 三件事缺一件真机就不好用（0.1.42 的教训）：
         * 1. **本地文件直读**：给 MMR 一个 File，比让它通过 MediaDataSource 一点点 readAt 快一个量级；
         *    滑动手势要的是即时反馈，慢一步就等于「没有」。直读拿不到时再回退到后端 openRead
         *    （历史实现就是这样：不能因为「不是文件」就直接放弃）。
         * 2. **按「路径 + 5 秒桶」缓存 32 条，且只在成功时写**：失败也写进去等于把这个桶永久判死，
         *    之后用户再拖回来也拿不到帧，只能一直「生成中」。
         * 3. **只对本地文件预热邻桶**：远端每抽一帧都要过网拉数据，预热等于「用户还没看就先花两份流量」，
         *    正撞上「远端文件不要拖一次拉一堆流量」这条要求；本地是磁盘直读，预热才划算
         *    （历史行为就是如此，保持）。
         *
         * 失败一律吞掉返回 null：HUD 退化成「预览生成中 / 只显示时间」，不影响拖动本身。
         * 只有协程取消照旧往外抛（播放页都退了，再解码纯属浪费）。
         */
        override suspend fun previewFrame(path: String, positionMs: Long): ByteArray? = withContext(Dispatchers.IO) {
            val at = positionMs.coerceAtLeast(0L)
            val bucket = at / PREVIEW_BUCKET_MS
            val key = path + "@" + bucket
            previewCache.get(key)?.let { return@withContext it }
            // 本地真实文件 = 路径本身就是个文件；content:// 之类交给后端，不要拿去 File 试探
            val local = if (path.startsWith("content://")) null else File(path).takeIf { it.isFile }
            val bytes = try {
                val direct = local?.let { previewExtractor.extractFromFile(it, at, PREVIEW_WIDTH_PX) }
                if (direct != null && direct.isNotEmpty()) {
                    direct
                } else {
                    val backend = videoBackend.value
                    if (backend == null) {
                        null
                    } else {
                        backend.openRead(path).use { stream ->
                            previewExtractor.extract(
                                source = stream.asRandomAccessSource(
                                    knownSize = if (stream.length > 0L) stream.length else -1L,
                                ),
                                mimeHint = null,
                                positionMs = at,
                                targetWidth = PREVIEW_WIDTH_PX,
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                AppLog.w(TAG, "取预览帧失败：" + redactPath(path) + " @" + at, t)
                null
            }
            if (bytes == null || bytes.isEmpty()) return@withContext null
            previewCache.put(key, bytes)
            // 邻桶预热只在**本次抽到了**并且是**本地文件**时做（失败就别再白烧两份 CPU）
            if (local != null) warmNeighbourPreviews(local, path, bucket)
            bytes
        }

        /**
         * 预热相邻预览桶（±1 个 [PREVIEW_BUCKET_MS]），**只用于本地文件**。
         *
         * 为什么异步且 best-effort：预热只是让「下一次拖动」几乎瞬时出图，
         * 来不及或失败都不该影响任何界面行为；挂在 ioScope 上，播放页退出也能跑完。
         * 「哪几个桶」的判据统一放在 [SeekPreviewPlan.neighbourBuckets]（纯函数、有单测），
         * 免得这里和拖拽判据各写一套 ±1 慢慢走偏。
         */
        private fun warmNeighbourPreviews(local: File, path: String, bucket: Long) {
            for (target in SeekPreviewPlan.neighbourBuckets(bucket, isLocal = true)) {
                val key = path + "@" + target
                if (previewCache.get(key) != null) continue
                ioScope.launch {
                    val at = SeekPreviewPlan.positionOf(target)
                    val bytes = try {
                        previewExtractor.extractFromFile(local, at, PREVIEW_WIDTH_PX)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        AppLog.w(TAG, "预热预览帧失败：" + local.name + " @" + at, t)
                        null
                    }
                    if (bytes != null && bytes.isNotEmpty()) previewCache.put(key, bytes)
                }
            }
        }

            /** 播放页每次打开文件后上报一行指标（起播 / seek 等待 / 丢帧 / 欠载 / 音画偏差）。 */
        override fun reportPlaybackMetrics(line: String) {
            recordPlaybackMetrics(line)
        }

        /**
         * **打开即预取**（2026-10-03 用户反馈「新视频在内网第一次打开会缓存很久」）。
         *
         * 播放页一确定要播这个文件，就在后台把**开头两段**拉进分段缓存——
         * 于是 Media3 起播要读头几个字节时，数据往往已经在本地了；
         * 段级"单飞"保证这次预取与起播的真实请求不会重复拉同一段。
         */
        /**
         * **打开即预取**（2026-10-03 用户反馈「第一次打开的视频，初次缓冲时间还是很长」后加强）。
         *
         * 只预取"开头两段"是不够的：**非 faststart 的 MP4 把 moov 索引放在文件末尾**，
         * 播放器一上来就要读最后那一段才能算出时长/关键帧 ⇒ 头部预取帮不上忙，用户还是会等。
         * 所以现在**同时**抓两头（两个不同段 → 段级单飞允许并行）：① 首段（起播数据）；
         * ② 尾段（moov / 索引用）。两个都在后台跑，不阻塞起播。
         */
        override fun prefetchHead(path: String) {
            // 顺手记下"最后一次播放"（这条路正是"这个文件已经被打开要播了"的唯一入口）
            rememberLastPlayed(path)
            // 与"点按预取"同一套分级计划（2026-10-15 统一）：首段 / 尾段 / 续播落点，
            // ≥1 GiB 的大文件多抓两段开头；区间并发发出、失败的只记日志
            warmUpForOpen(path)
            // 换文件了 ⇒ 「下一集预热」的"每个文件只做一次"标记要重置（P1.7）
            nextEpisodeWarmedPath = null
        }

        /** 上一个做窗口预取时的位置（0 = 还没发过）；每个文件一份。 */
        private var lastWindowPositionMs = 0L

        /** 上一次采样到的播放位置：用来识别"刚 seek 过"（回拖或前进超过 30 秒）。 */
        private var lastObservedPositionMs = 0L

        /** 已经预热过"下一集"的那个文件（每个文件只预热一次）。 */
        private var nextEpisodeWarmedPath: String? = null

        /**
         * **播放中的滑窗预取 + 下一集预热**（docs/方案-网络加载增强.md 的 P1.6 / P1.7）。
         *
         * 判据全在纯函数 [PrefetchWindow] 里（有单测）：位置至少前进 20 秒才发一次、
         * 只抓当前位置往后 30 秒那一段、快播完不发、大小未知不动——**预取永远给播放让路**。
         */
        override fun prefetchAhead(path: String, positionMs: Long, durationMs: Long) {
            val cache = remoteCache ?: return
            if (lastWarmedPath != path) {
                // 换文件：窗口、seek 检测与"下一集已预热"都重新开始
                lastWarmedPath = path
                lastWindowPositionMs = 0L
                lastObservedPositionMs = 0L
            }
            val segment = networkTuning.tuning.value.segmentBytes
            val seeked = lastObservedPositionMs > 0L &&
                (positionMs < lastObservedPositionMs || positionMs - lastObservedPositionMs > 30_000L)
            lastObservedPositionMs = positionMs
            val cap = networkTuning.tuning.value.readAheadSegments
            ioScope.launch {
                runCatching {
                    val size = cache.knownSizeOf(path)
                    // 2026-10-25：用户设置的预读段数是上限；自适应只能收缩（弱网/刚 seek 时少抓）
                    val ahead = AdaptiveReadAhead.segments(
                        throughputBytesPerSec = cache.recentThroughputBytesPerSec(),
                        seekedRecently = seeked,
                        capSegments = cap,
                    )
                    val window = PrefetchWindow.decide(
                        positionMs = positionMs,
                        durationMs = durationMs,
                        size = size,
                        segmentBytes = segment,
                        lastWindowPositionMs = lastWindowPositionMs,
                        aheadSegments = ahead,
                    )
                    if (window != null) {
                        lastWindowPositionMs = positionMs
                        AppLog.i(
                            TAG,
                            "滑窗预取 @" + (positionMs / 1000) + "s：" + path + "（" + ahead + " 段，自适应）",
                        )
                        // 两个连接并发拉：高延迟链路上把往返藏起来（2026-10-20）
                        cache.prefetchParallel(path, offset = window.offset, length = window.length, concurrency = 2)
                    }
                    // 下一集预热（P1.7）：播到 80% 时只抓下一集的头尾——连播切集几乎瞬时
                    if (PrefetchWindow.shouldWarmNextEpisode(
                            positionMs = positionMs,
                            durationMs = durationMs,
                            alreadyWarmed = nextEpisodeWarmedPath == path,
                        )
                    ) {
                        nextEpisodeWarmedPath = path
                        val siblings = runCatching { siblings(path) }.getOrElse { emptyList() }
                        val index = siblings.indexOfFirst { it.path == path }
                        val next = if (index >= 0) siblings.getOrNull(index + 1) else null
                        if (next != null) {
                            AppLog.i(TAG, "下一集预热：" + next.name)
                            warmUpForOpen(next.path)
                        }
                    }
                }.onFailure { AppLog.w(TAG, "滑窗预取失败（不影响播放）：" + redactPath(path), it) }
            }
        }

        /** 上一个上报位置的文件（换文件时重置窗口节流）。 */
        private var lastWarmedPath: String? = null



    /** 退出修复根目录（播放页销毁时调用）：视频后端回到正常的当前根目录。 */
        override fun exitRepairRoot() {
            val previous = _videoRepairRoot.value ?: return
            _videoRepairRoot.value = null
            // 修复产物留在缓存里由系统回收；这里只把后端收掉，避免文件句柄悬着
            runCatching { previous.backend.close() }
        }

        /** 断点续播存储（R18）：与音频后台播放共用同一份 DataStore 实现。 */
        override val progress: PlaybackProgressStore get() = playbackProgress

        /**
         * 按内核种类造内核（R9）：Media3 注入 [BackendDataSourceFactory]（本地/远端同一套数据源，
         * R4 拖拽 seek 靠它做 Range 重开）；LibVLC 注入回环代理与视频输出视图（VLC 只认 URL，
         * 画面挂在外部传进去的 SurfaceView 上，见 VlcEngine.attachVideoOutput）。
         *
         * 调用方（播放页 ViewModel）在主线程上调用，所以这里是真的在主线程构造播放器——两个内核都要求如此。
         */
        override suspend fun createEngine(kind: EngineKind): PlayerEngine {
            // **2026-11-12 用户要求：视频引擎改为 LibVLC + 硬解 + 按 LAN/WAN 调缓存。**
            // Media3 只作为兜底：LibVLC 独立进程探针失败 / 构造抛异常时回落，保证 App 仍能播。
            if (kind == EngineKind.VLC) {
                if (ensureVlcReady()) {
                    return try {
                        val cache = currentVlcCache()
                        AppLog.i(
                            TAG,
                            "创建 LibVLC 内核：硬解，网络缓存 " + cache.networkCachingMs + " ms（" +
                                (remoteNetworkLabel ?: "本地") + "）",
                        )
                        Breadcrumbs.mark("创建 LibVLC 内核：网络缓存 " + cache.networkCachingMs + " ms")
                        VlcEngine(
                            context = appContext,
                            proxy = requireVideoProxy(),
                            // 用偏好里的档位构造，避免 ViewModel 随后 setDecoderMode 又重建一次管线；
                            // VlcEngine 对“自动/强制硬解”都按硬解走（用户要求硬解）。
                            initialDecoderMode = videoPreferences.decoderMode.value,
                            cache = cache,
                            // 不传视图：VlcEngine 会用官方 VLCVideoLayout（自动处理尺寸/居中）
                        )
                    } catch (t: Throwable) {
                        AppLog.e(TAG, "LibVLC 内核创建失败，回落 Media3", t)
                        Breadcrumbs.mark("LibVLC 内核创建失败 → Media3")
                        showVlcFallbackNotice()
                        buildMedia3Engine()
                    }
                }
                AppLog.w(TAG, "LibVLC 探针未通过，本次回落 Media3")
                Breadcrumbs.mark("LibVLC 探针未通过 → Media3")
                showVlcFallbackNotice()
            }
            return buildMedia3Engine()
        }

        /** Media3 兜底内核（LibVLC 起不来时用；不再是默认视频内核）。 */
        private fun buildMedia3Engine(): PlayerEngine = ExoPlayerEngine(
            appContext,
            BackendDataSourceFactory { media3Backend() },
            bufferSeconds = { videoPreferences.bufferSeconds.value },
        )

        /**
         * Media3 兜底后端：**绕过分段缓存直读 delegate**。
         *
         * 2026-11-15 真机：LibVLC 卡住时切 Media3，Media3 也 0:00；缓存诊断 0/79、0.0 MB，
         * 说明它 join 到了同一个卡死的 SegmentJob。Media3 直读后若正常，问题就锁定在分段缓存/代理；
         * 若仍卡，问题在远端后端本身。
         */
        private fun media3Backend(): StorageBackend? {
            val current = videoBackend.value ?: return null
            if (current !is SegmentedCacheBackend) return current
            return object : StorageBackend by current {
                override suspend fun openRead(path: String, offset: Long, length: Long): RangeStream =
                    current.openReadDirect(path, offset, length)
            }
        }

        /**
         * 列出 [path] 所在目录里的视频与音频（R1 上下集队列）。
         *
         * 过滤与排序交给 [VideoPlayerMath.playableEntries]，与浏览页/音频页同一口径。
         *
         * @throws StorageException 列目录失败（无权限 / 不存在 / 网络…），播放页按分类给中文提示。
         */
        /**
         * 同目录可播列表（上下集队列）。
         *
         * **2026-10-03 用户要求**：「播放时的下一个和上一个需要根据排序后的文件顺序，而不是默认排序的
         * 文件顺序」⇒ 这里就按**浏览页当前的排序设置**（名称/大小/时间/类型 + 升降序）排一遍，
         * 于是"下一集"与列表里看到的下一行永远一致。
         */
        override suspend fun siblings(path: String): List<RemoteEntry> = withContext(Dispatchers.IO) {
            val entries = VideoPlayerMath.playableEntries(currentBackend().list(parentOf(path), null))
            EntrySorter.sort(entries, settings.sort.first())
        }
    }

    // ------------------------------------------------------------ 后台与保活（M8-A，R18）

    /**
     * 后台与保活引导（R18，澎湃 OS）：设置页读它显示四项状态、点它跳系统页/记手动确认。
     *
     * 与 [videoPreferences] 同一考虑：**容器构造时就开始查**（权限查询很便宜），
     * 用户进设置页时看到的不是占位状态。
     */
    val keepAlive: KeepAliveController = KeepAliveController(appContext)

    // ------------------------------------------------------------ 画中画（M8-A，R13）

    /**
     * 是否处于画中画（R13）。
     *
     * 状态放在容器而不是 Activity：Activity 会因 PIP 的配置变化重建，而"现在是不是小窗"是
     * 页面与容器都要读的事实（页面据此收控制层、提示"画中画中"）。
     */
    private val _pipVisible = MutableStateFlow(false)

    /** 画中画状态（R13）。 */
    val pipVisible: StateFlow<Boolean> = _pipVisible.asStateFlow()

    /** 当前 Activity 的 PIP 桥（R13）；没有 Activity 时为 null（PIP 调用全部变成空操作）。 */
    private var pipBridge: VideoPipBridge? = null

    /** 页面注册的 PIP 动作落点：Activity 重建后要重新补给它（否则小窗里的按钮会失灵）。 */
    private var pipSink: VideoPipActionSink? = null

    /** 页面最后一次说的"是否在播"与"是否允许自动进 PIP"：Activity 重建后要重新补给它。 */
    private var pipPlaying: Boolean = false
    private var pipAutoEnter: Boolean = false

    /**
     * 画中画宿主能力（R13）——交给 :feature:player-video 的稳定对象。
     *
     * 为什么是代理而不是直接把 Activity 的桥给页面：页面（ViewModel）活在导航栈里，
     * 比 Activity 长寿；用代理可以让"Activity 重建"对页面完全透明。
     */
    val pipHost: VideoPipHost = PipHost()

    private inner class PipHost : VideoPipHost {

        override val isInPip: StateFlow<Boolean> get() = _pipVisible

        override fun enterPip(aspectRatio: Float): Boolean = pipBridge?.enterPip(aspectRatio) ?: false

        override fun updateActions(isPlaying: Boolean) {
            pipPlaying = isPlaying
            pipBridge?.updateActions(isPlaying)
        }

        override fun setAutoEnterEnabled(enabled: Boolean) {
            pipAutoEnter = enabled
            pipBridge?.setAutoEnterEnabled(enabled)
        }

        override fun setActionSink(sink: VideoPipActionSink?) {
            pipSink = sink
            pipBridge?.setActionSink(sink)
        }
    }

    /**
     * MainActivity 附着 PIP 桥（R13）：把页面已经说过的三件事补给它。
     *
     * 为什么必须补：页面（ViewModel）比 Activity 长寿，Activity 重建后新的桥对这些一无所知——
     * 不补的话"按 Home 自动进 PIP"会失效、小窗里的动作按钮会点不动。
     */
    fun attachPipBridge(bridge: VideoPipBridge) {
        pipBridge = bridge
        bridge.setActionSink(pipSink)
        bridge.updateActions(pipPlaying)
        bridge.setAutoEnterEnabled(pipAutoEnter)
    }

    /** MainActivity 销毁时摘下 PIP 桥（R13）；幂等。 */
    fun detachPipBridge(bridge: VideoPipBridge) {
        if (pipBridge === bridge) pipBridge = null
        _pipVisible.value = false
    }

    /** MainActivity 回调：PIP 状态变化（R13）。 */
    fun setPipVisible(visible: Boolean) {
        _pipVisible.value = visible
    }

    /** 关闭回环代理、远端后端与网络监听（应用退出时由 MainActivity 调用）；幂等。 */
    fun close() {
        videoProxy?.let { proxy ->
            videoProxy = null
            runCatching { proxy.close() }
        }
        remoteRoot?.let { state ->
            remoteRoot = null
            remoteSignature = null
            _remoteRootLabel.value = null
            runCatching { state.backend.close() }
        }
        remoteNetworkLabel = null
        // 没初始化过就别为了 stop 去初始化（lazy 的 isInitialized）
        if (networkMonitorLazy.isInitialized()) runCatching { networkMonitor.stop() }
    }

    /**
     * 取回环代理（懒建）。
     *
     * 代理被 [close] 关掉、进程又被系统拉回前台时要重建一个，否则手里会拿着一个死端口，
     * LibVLC 会一直打不开。
     */
    private fun requireVideoProxy(): LoopbackHttpProxy {
        val existing = videoProxy
        if (existing != null && existing.isRunning) return existing
        return synchronized(this) {
            val current = videoProxy
            if (current != null && current.isRunning) {
                current
            } else {
                AppLog.i(TAG, "回环代理：准备创建")
                // 用 videoBackend（含“时间戳修复根目录”）而不是 _root：修复版播放时两者的后端不同
                LoopbackHttpProxy(
                    backendProvider = { videoBackend.value },
                    // 直读：绕过分段缓存。公网 SFTP 上分段缓存会卡在 SegmentJob/通道池，
                    // VLC 的 Range 请求本身已经够精确；先保证公网能播，再单独优化缓存。
                    directRead = { true },
                ).also { videoProxy = it }.also { AppLog.i(TAG, "回环代理：创建完成 " + it.baseUrl) }
            }
        }
    }

    /** 当前该用的 LibVLC 缓存档位：远端连接按 LAN/WAN，本地按默认。 */
    private fun currentVlcCache(): VlcCacheConfig =
        VlcCachePolicy.forNetwork(if (currentRemoteRecord != null) remoteNetworkLabel else null)

    /**
     * 确保 LibVLC 能在本机初始化。
     *
     * **绝不在主进程直接试**：LibVLC 的 .so 初始化可能把进程整个带走（2026-10-03 真机实证），
     * 所以先拉起独立进程 `:vlcprobe`，主进程只看它留下的 start / ok / done 文件；
     * 探针挂了也只带走它自己，本次播放回落 Media3。
     */
    private suspend fun ensureVlcReady(): Boolean {
        _vlcUsable.value?.let { return it }
        // 上一次进程/上一次播放已经探针成功：直接复用，避免每次换网络都重新起探针进程。
        if (VlcProbeService.succeeded(appContext)) {
            _vlcUsable.value = true
            return true
        }
        return vlcProbeMutex.withLock {
            _vlcUsable.value?.let { return@withLock it }
            val verdict = runVlcProbe()
            val usable = verdict == VlcProbeVerdict.OK
            _vlcUsable.value = usable
            usable
        }
    }

    /** 跑一次独立进程探针并判定（主进程不加载 libvlc）。 */
    private suspend fun runVlcProbe(): VlcProbeVerdict {
        VlcProbeService.reset(appContext)
        AppLog.i(TAG, "开始 LibVLC 探针进程")
        // 不要占主线程：主线程正在等 createEngine，起服务本身不需要 Main。
        withContext(Dispatchers.Default) { VlcProbeService.start(appContext) }
        AppLog.i(TAG, "已请求启动 LibVLC 探针进程")
        val deadline = System.currentTimeMillis() + VLC_PROBE_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline &&
            !VlcProbeService.succeeded(appContext) &&
            !VlcProbeService.finished(appContext)
        ) {
            delay(VLC_PROBE_POLL_MS)
        }
        val verdict = vlcProbeVerdict(
            started = VlcProbeService.started(appContext),
            succeeded = VlcProbeService.succeeded(appContext),
            finished = VlcProbeService.finished(appContext),
        )
        AppLog.i(TAG, "LibVLC 启动探针：" + verdict.name)
        Breadcrumbs.mark("LibVLC 启动探针：" + verdict.name)
        return verdict
    }

    /** LibVLC 起不来时给用户一句解释（每个进程只弹一次，别每个视频都弹）。 */
    private fun showVlcFallbackNotice() {
        if (vlcFallbackNoticeShown) return
        vlcFallbackNoticeShown = true
        runCatching {
            Toast.makeText(
                appContext,
                "LibVLC 内核在本机起不来，已自动改用 Media3 播放",
                Toast.LENGTH_LONG,
            ).show()
        }
    }


    // ------------------------------------------------------------ 音转字幕（M7-B，R14/R19）


    /**
     * 视频播放页（或其它模块）告知「我正在前台播放」，用于 R19 的播放让路。
     *
     * 这是容器对外的显式入口（R19 的让路闸门吃它）；播放页走的是
     * [io.github.gua123.mediagate.feature.player.video.VideoPlaybackHost.setActive]，两者落在同一处状态上。
     */
    fun setVideoPlaybackActive(active: Boolean) {
        videoSession.setActive(active)
    }

    /**
     * 前台是否正在播放（音频 ∨ 视频）。
     *
     * 懒加载：音频那条要 bind MediaController，只有真的用到让路（进任务中心/跑字幕）才建。
     * 视频侧不再需要页面额外交互：M8-A 起播放页在每个状态变化时把"是否真的在播"喂进来
     * （READY + 在播 + 没播完），所以让路判定与用户看到的状态一致。
     */
    private val playbackActive: StateFlow<Boolean> by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        combine(audioSession.state.map { it.playing }, videoSession.active) { audio, video -> audio || video }
            .stateIn(ioScope, SharingStarted.Eagerly, false)
    }

    // ------------------------------------------------------------ 播放指标（2026-10-15）

    /**
     * 最近几次播放的指标（新 → 旧，最多 [PLAYBACK_METRICS_KEEP] 条）。
     *
     * 来源是播放页每次打开文件后上报的那一行（起播 / seek 等待 / 丢帧 / 欠载 / 音画偏差）。
     * 摆进诊断卡的目的：用户截图就能给出"自研引擎起播多慢、卡不卡"的第一手数据。
     */
    private val _playbackMetrics = MutableStateFlow<List<String>>(emptyList())

    val playbackMetricsState: StateFlow<List<String>> = _playbackMetrics.asStateFlow()

    /** 记一条播放指标（播放页通过宿主回调进来；带时间戳，新的在前）。 */
    fun recordPlaybackMetrics(line: String) {
        if (line.isBlank()) return
        val stamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.CHINA).format(java.util.Date())
        // kotlinx.coroutines.flow.update 在这个文件里没导入：直接用 value 赋值（单线程写入点，够用）
        _playbackMetrics.value = (listOf(stamp + "  " + line) + _playbackMetrics.value).take(PLAYBACK_METRICS_KEEP)
    }

    /** 当前生效的远端连接记录（给任务页取"根路径"用）；[closeRemoteRoot] 置空。 */
    private var currentRemoteRecord: ConnectionRecord? = null


    // ------------------------------------------------------------ 应用内更新（R20）

    /**
     * 更新功能要的宿主能力（**R20**）：版本号、下载目录、签名校验、系统安装器、发布页。
     *
     * 为什么收在 :app：只有它拿得到 PackageManager 与 FileProvider；:feature:update 只认接口，
     * 于是状态机能在 JVM 单测里跑全（检查 → 下载 → 签名校验 → 待安装）。
     */
    val updateEnvironment: UpdateEnvironment = UpdateHost()

    /** 更新下载用的 HTTP 传输（与 ASR 模型下载同一套 HttpURLConnection 实现）。 */
    val updateTransport: HttpTransport by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        HttpUrlConnectionTransport(userAgent = "mediagate-android-update")
    }

    private inner class UpdateHost : UpdateEnvironment {

        override val currentVersionName: String
            get() = runCatching {
                appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName
            }.getOrNull().orEmpty()

        override val currentVersionCode: Long
            get() = runCatching {
                appContext.packageManager.getPackageInfo(appContext.packageName, 0).longVersionCode
            }.getOrDefault(0L)

        override fun downloadTarget(manifest: UpdateManifest): File {
            val dir = File(appContext.filesDir, UPDATE_DIR)
            if (!dir.exists()) dir.mkdirs()
            return File(dir, "mediagate-" + manifest.versionName + ".apk")
        }

        override fun verifySignature(apk: File): SignatureCheck {
            val expected = signerSha256(installedPackageInfo()) ?: return SignatureCheck.Unknown
            val actual = signerSha256(archivePackageInfo(apk))
            return when {
                actual == null -> SignatureCheck.Mismatch(expected, null)
                actual.equals(expected, ignoreCase = true) -> SignatureCheck.Match
                else -> SignatureCheck.Mismatch(expected, actual)
            }
        }

        override fun installApk(apk: File): Boolean = runCatching {
            // content:// + 临时读权限：Android 7 起 file:// 不允许外传给安装器
            val uri = FileProvider.getUriForFile(appContext, appContext.packageName + UPDATE_AUTHORITY_SUFFIX, apk)
            appContext.startActivity(
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, APK_MIME)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
            true
        }.getOrElse { t ->
            // 常见原因：没给「安装未知应用」权限、或系统没有安装器 Activity
            AppLog.w(TAG, "调起系统安装器失败", t)
            false
        }

        override fun openReleasesPage(): Boolean = runCatching {
            appContext.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(UpdateSource.RELEASES_PAGE))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            true
        }.getOrElse { t ->
            AppLog.w(TAG, "打开发布页失败", t)
            false
        }
    }

    /** 安装包签名证书的 SHA-256（小写十六进制）；读不出返回 null。 */
    private fun signerSha256(info: PackageInfo?): String? {
        val signing = info?.signingInfo ?: return null
        val signers = if (signing.hasMultipleSigners()) {
            signing.apkContentsSigners
        } else {
            signing.signingCertificateHistory
        }
        val cert = signers?.firstOrNull() ?: return null
        return MessageDigest.getInstance("SHA-256")
            .digest(cert.toByteArray())
            .joinToString("") { byte -> "%02x".format(byte) }
    }

    private fun installedPackageInfo(): PackageInfo? = runCatching {
        appContext.packageManager.getPackageInfo(appContext.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
    }.getOrNull()

    private fun archivePackageInfo(apk: File): PackageInfo? = runCatching {
        appContext.packageManager.getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
    }.getOrNull()

    // ------------------------------------------------------------ 图片查看器（M1-F，R1）

    /** 当前根目录的展示名（查看器顶栏用）；尚未选择根目录时是空串。 */
    override val rootLabel: StateFlow<String> =
        _root.map { it?.label.orEmpty() }.stateIn(ioScope, SharingStarted.Eagerly, "")

    /**
     * 列出 [path] 所在目录的**图片**（M1-F，R1 左右翻页的数据源）。
     *
     * 复用当前根目录的后端；过滤与排序口径交给 [ViewerMath.imageEntries]（与查看器同一份纯逻辑），
     * 保证「后端给什么顺序」都不会影响「第 i / n 张」。
     *
     * @throws StorageException 列目录失败（无权限 / 不存在 / 网络…），查看器按分类给中文提示。
     */
    /** 同目录图片列表（查看器左右滑动的顺序）：同样跟随用户排序设置（2026-10-03 用户要求）。 */
    override suspend fun siblings(path: String): List<RemoteEntry> = withContext(Dispatchers.IO) {
        val entries = ViewerMath.imageEntries(currentBackend().list(parentOf(path), null))
        EntrySorter.sort(entries, settings.sort.first())
    }

    /**
     * 读取 [path] 的原始字节（M1-F，R1）。
     *
     * 边读边计数：一旦超过 [MAX_VIEWER_IMAGE_BYTES] 立刻中止并抛 [ImageTooLargeException]，
     * 不会为了报错先把几百 MB 读进内存（目录项没给 size 时的唯一保护）。
     *
     * @throws StorageException 读取失败。
     * @throws ImageTooLargeException 超过体积上限。
     */
    override suspend fun open(path: String): ByteArray = withContext(Dispatchers.IO) {
        currentBackend().openRead(path).use { stream ->
            val buffer = ByteArray(READ_BUFFER_BYTES)
            val out = ByteArrayOutputStream(READ_BUFFER_BYTES)
            var total = 0L
            while (true) {
                val read = stream.read(buffer, 0, buffer.size)
                if (read <= 0) break
                total += read
                if (total > MAX_VIEWER_IMAGE_BYTES) throw ImageTooLargeException(total)
                out.write(buffer, 0, read)
            }
            val bytes = out.toByteArray()
            if (bytes.isEmpty()) throw StorageException.NotFound("图片内容为空：" + path)
            bytes
        }
    }

    /**
     * 当前根目录的后端。
     *
     * 尚未选择根目录（R12）时按「无权限」抛：查看器会提示「没有访问权限 + 尚未选择媒体根目录」，
     * 比笼统的「图片不存在」更贴近用户需要做的动作（去首页选目录）。
     */
    private fun currentBackend(): StorageBackend =
        _root.value?.backend ?: throw StorageException.AccessDenied("尚未选择媒体根目录")

    /** 目录路径（相对根目录，空串 = 根）：最后一个 `/` 之前的部分。 */
    private fun parentOf(path: String): String = path.substringBeforeLast('/', "")

    init {
        // 冷启动先把"最后一次播放的文件"读进内存：浏览页高亮与"恢复上次文件夹"都要它
        ioScope.launch {
            runCatching { settings.lastPlayedPath.first() }.getOrNull()?.let { _lastPlayedPath.value = it }
            runCatching { settings.lastBrowsedPath.first() }.getOrNull()?.let { _lastBrowsedPath.value = it }
        }
        ioScope.launch {
            rootConfig.collect { config -> applyConfig(config) }
        }
        // R7/R8：当前连接 + 连接记录 + 网络现场，任一变化就重算"用哪个后端"
        ioScope.launch {
            combine(
                currentConnectionId,
                connectionRepository.connections,
                networkMonitor.context,
            ) { id, records, network -> Triple(id, records, network) }
                .collect { (id, records, network) ->
                    // 网络现场变化（这条流最主要的触发源）不能在播放中拆后端，见 applyCurrentConnection
                    applyCurrentConnection(records.firstOrNull { it.id == id }, network, deferWhilePlaying = true)
                }
        }
        // 冷启动自愈：DataStore/网络现场/连接表是三条异步流，首帧可能还没齐，
        // 只发一次 null 就停在本地根目录（2026-11-15 用户反馈：公网重开软件连接断开）。
        // 前 12 秒每秒补一次，直到远端 root 真正建起来。
        ioScope.launch {
            repeat(12) {
                delay(1_000L)
                if (remoteRoot != null) return@launch
                val id = currentConnectionId.value ?: return@launch
                val record = connectionRepository.connections.first().firstOrNull { it.id == id } ?: return@repeat
                AppLog.i(TAG, "冷启动补连远端：" + record.name)
                remoteSignature = null
                applyCurrentConnection(record, networkMonitor.context.value)
            }
        }
    }

    // ------------------------------------------------------------ 权限与根目录

    /**
     * SAF 目录选择器回调（R12 SAF 模式）。
     *
     * 必须立刻 `takePersistableUriPermission`，否则重启后授权失效；部分提供方不支持写权限，
     * 所以先试「读 + 写」，失败再退化成「只读」，两次都失败才记日志（不抛给 UI）。
     *
     * @param uri `ActivityResultContracts.OpenDocumentTree` 返回的树 URI。
     */
    fun onSafTreePicked(uri: Uri) {
        val readWrite = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val persisted = runCatching {
            appContext.contentResolver.takePersistableUriPermission(uri, readWrite)
        }.isSuccess || runCatching {
            appContext.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }.isSuccess
        if (!persisted) {
            AppLog.w(TAG, "SAF 持久化授权失败，重启后可能需要重新选择目录：$uri")
        }
        val display = safDisplayName(uri)
        ioScope.launch { settings.setSaf(uri.toString(), display) }
        AppLog.i(TAG, "SAF 根目录已设置：$display")
    }

    /** 切到「所有文件访问」模式（已授权时才调用；未授权请先走 [requestAllFilesAccess]）。 */
    fun useAllFilesRoot() {
        refreshAllFilesAccess()
        if (!_allFilesGranted.value) {
            AppLog.w(TAG, "尚未获得「所有文件访问」权限，忽略切换请求")
            return
        }
        ioScope.launch { settings.setAllFiles(allFilesRootPath()) }
    }

    /**
     * 跳系统「所有文件访问」设置页（R12 全盘模式引导）。
     *
     * 先用带包名的 `ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION`（直达本应用）；
     * 个别 ROM 没有该 Activity，退回 `ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION` 列表页。
     */
    fun requestAllFilesAccess() {
        val appIntent = Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:${appContext.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            appContext.startActivity(appIntent)
        } catch (e: ActivityNotFoundException) {
            AppLog.w(TAG, "本机没有应用级「所有文件访问」设置页，改用列表页", e)
            val listIntent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { appContext.startActivity(listIntent) }
                .onFailure { AppLog.w(TAG, "无法打开「所有文件访问」设置页", it) }
        }
    }

    /** 清除根目录（回到「未选择」，首页重新显示引导卡片）。 */
    fun clearRoot() {
        ioScope.launch { settings.clear() }
    }

    /** 从系统重新读一次「所有文件访问」授权状态（页面 ON_RESUME 时调用）。 */
    fun refreshAllFilesAccess() {
        _allFilesGranted.value = hasAllFilesAccess()
    }

    // ------------------------------------------------------------ 内部实现

    /**
     * 本地根目录配置变化（R12）。
     *
     * 换根时关闭旧后端，避免 File 句柄 / SAF fd 泄漏；若当前有远端连接（WEBDAV），
     * 它优先于本地根目录（[publishRoot] 里决定谁生效），本地后端只做"备胎"保留。
     */
    private fun applyConfig(config: RootConfig?) {
        val previous = localRoot
        val next = config?.let { buildRoot(it) }
        localRoot = next
        if (previous?.backend !== next?.backend) {
            runCatching { previous?.backend?.close() }
        }
        publishRoot()
        if (next != null) {
            ioScope.launch { logProbe(next) }
        }
    }

    /**
     * 播放中推迟的「网络现场变化」（见 [applyCurrentConnection] 的 `deferWhilePlaying`）。
     *
     * null = 没有待补的重建。只保留最后一次：中间的网络抖动会被后一条覆盖，
     * 补太多次只会白建后端。
     */
    private var deferredConnectionApply: Pair<ConnectionRecord?, NetworkContext>? = null

    /**
     * 视频会话收起后补做被推迟的后端重建（由 [VideoSessionController] 的 `onSessionClosed` 回调）。
     *
     * 投到 [ioScope]：选路会做 TCP 探测，绝不能在主线程跑。
     */
    private fun flushDeferredPlaybackReconnect() {
        val pending = deferredConnectionApply ?: return
        deferredConnectionApply = null
        ioScope.launch {
            AppLog.i(TAG, "视频会话已收起：补做推迟的远端后端重建")
            runCatching { applyCurrentConnection(pending.first, pending.second) }
                .onFailure { AppLog.w(TAG, "补做远端后端重建失败（下次前台恢复会再试）", it) }
        }
    }

    /**
     * 把「当前连接」落成实际后端（**R8** + **R7**）。
     *
     * - **WEBDAV**：用 [AddressSelector] 先内网后外网选地址（局域网不通自动换公网），
     *   解密密码后构造 [WebDavStorageBackend]；
     * - **SFTP**：同一条选路 + Keystore 解密密码 + TOFU 主机密钥校验（[sftpHostKeys]）；
     * - **FTP**：同一条选路，`connection.tls` 决定明文 / 显式 FTPS / 隐式 FTPS；
     * - **LOCAL**：不建远端后端，改为把连接里的目录写回 [RootSettings]（SAF 树 URI 或绝对路径），
     *   于是浏览器拿到的仍是 [LocalBackends] 的双模式后端（R12）；
     * - 连接被删除 / 未选中 / 协议标识认不出：关掉远端后端，回落到本地根目录（认不出时给一句提示）。
     */
    private suspend fun applyCurrentConnection(
        record: ConnectionRecord?,
        network: NetworkContext,
        /**
         * 视频**正在播放**时遇到网络现场变化（锁屏后 Wi-Fi 抖动 / 切基站 / Wi-Fi→蜂窝）要不要推迟。
         *
         * 2026-11-20 锁屏停止播放的修复项之一：重建远端后端会 `close()` 旧的 SFTP/WebDAV 会话，
         * 而回环代理此刻正拿着旧会话的流在读——一关就断流，用户看到的就是"锁屏之后连接断了、播放停了"。
         * 连接/根目录变化仍传 false（用户的显式意图优先，必须立刻生效）。
         */
        deferWhilePlaying: Boolean = false,
    ) {
        if (deferWhilePlaying && remoteRoot != null && videoSession.videoSessionSource != null) {
            deferredConnectionApply = record to network
            AppLog.i(TAG, "视频播放中：网络现场变化暂不重建远端后端（等会话收起再收敛）")
            Breadcrumbs.mark("播放中：网络变化推迟重建后端")
            return
        }
        deferredConnectionApply = null
        if (record == null) {
            _remoteNotice.value = null
            closeRemoteRoot()
            return
        }
        when (record.protocol) {
            ProtocolKind.WEBDAV -> applyWebDavConnection(record, network)
            ProtocolKind.SFTP -> applySftpConnection(record, network)
            ProtocolKind.FTP -> applyFtpConnection(record, network)

            ProtocolKind.LOCAL -> {
                _remoteNotice.value = null
                closeRemoteRoot()
                applyLocalConnectionRoot(record)
            }

            null -> {
                AppLog.w(TAG, "连接 " + record.name + " 的协议标识 " + record.protocolId + " 认不出，继续使用本地根目录")
                _remoteNotice.value = "连接「" + record.name + "」的协议标识（" + record.protocolId +
                    "）认不出：仍在使用本地根目录，请到连接页编辑或删除它"
                closeRemoteRoot()
            }
        }
    }

    /**
     * 选路（**R7**）：当前网络下该连接要用的地址。
     *
     * **2026-10-25 用户要求「先内网后外网」**：先按「优先网络 → 同网络优先级」排好序，
     * 再依次 TCP 探测（1.5 s 上限）；局域网不通会自动改用公网，不再依赖 Wi-Fi / 蜂窝这类规则。
     *
     * **不做跨调用缓存**：VPN/网络回调不及时时缓存会把上一次的局域网选择继续用下去；
     * 选路只在换连接/网络变化时发生，多一次 TCP 探测换正确性。
     * 没有可用地址时给一条中文提示（界面弹 Snackbar），调用方随后回落到本地根目录——
     * 比起"悄悄什么都不做"，用户至少知道为什么目录还是本地那套。
     */
    private suspend fun selectAddress(record: ConnectionRecord, network: NetworkContext): SelectableAddress? {
        val selection = AddressSelector.select(record.selectableAddresses(), network, record.prefer)
        val primary = selection.primary
        if (primary == null) {
            AppLog.w(TAG, "连接 " + record.name + " 当前没有可用地址（" + selection.explanation + "）")
            _remoteNotice.value = "连接「" + record.name + "」当前没有可用地址：" + selection.explanation
            return null
        }

        // 不做跨调用缓存：旧实现用「连接 + network.revision + 地址」做 key，但 VPN/网络回调
        // 没及时刷新时会把上一次的局域网选择继续用下去，导致 5G 下目录一直超时。
        // 选路只发生在换连接/网络变化时，多一次 1.5s TCP 探测换来正确性，值得。
        val choice = addressFallbackProbe.choose(selection.ordered)
        val chosen = choice.address ?: primary
        if (choice.usedFallback) {
            AppLog.i(
                TAG,
                "先内网后外网：连接 " + record.name + " 的首选 " + redactUrl(primary.display) +
                    " 不通，已自动改用 " + redactUrl(chosen.display),
            )
        }
        return chosen
    }

    /**
     * 远端后端的统一收尾（WebDAV / SFTP / FTP 共用）：换根、关旧、发布、启动自检。
     *
     * @param signature 重建指纹（[ConnectionBackends.rebuildSignature]）：只有它变了才重建后端，
     *   否则网络抖动 / 重复回调都会把 SSH 会话或 FTP 控制连接拆掉重连。
     * @param build 真正造后端；抛异常时保持本地根目录并给一句能照做的中文提示（R16）。
     */
    private suspend fun installRemoteRoot(
        record: ConnectionRecord,
        address: SelectableAddress,
        signature: String,
        displayPath: String,
        protocolText: String,
        build: suspend () -> StorageBackend,
    ) {
        if (remoteSignature == signature && remoteRoot != null) return
        val previous = remoteRoot
        val next = runCatching {
            BrowserRootState(
                // 远端连接不是"本地根目录模式"：NONE 只影响首页那个本地卡片，浏览器只读 label/displayPath/backend
                mode = RootModeKind.NONE,
                label = record.name + " · " + address.label.zhText,
                displayPath = displayPath,
                // 降级链第二级（plan 4.1）：远端一律套一层分段缓存——不支持随机读的协议（无 Range 的
                // WebDAV、无 REST 的 FTP）因此也能被拖拽 seek；支持随机读的也省掉重复过网
                // 分段缓存：段内**并发取块** + 读到某段后**预读后面几段**（2026-10-03 用户问「缓冲能不能多线程」）。
                // readAheadScope 传 ioScope：预读任务挂在应用级作用域上，播放页退出也能跑完。
                // **超时保险**（2026-10-03 真机"放后台再回来像卡住"）：
                // 网络层的阻塞实现在链路悄悄断掉后可能一直等——那会让界面永远停在"刷新中"。
                // 先给原始后端套一层超时（任何操作超过上限就抛中文超时错误），再套分段缓存。
                // 缓存上限先按磁盘余量收紧（2026-10-20）：上限 0 = 关闭缓存；空间不够连一个段都放不下也关。
                backend = run {
                    remoteCache = null
                    val tuning = networkTuning.tuning.value
                    val free = runCatching { android.os.StatFs(appContext.cacheDir.absolutePath).availableBytes }
                        .getOrDefault(-1L)
                    val effectiveMax = CacheBudget.effectiveMaxBytes(tuning.maxBytes, free, tuning.segmentBytes)
                    if (effectiveMax <= 0L) {
                        if (tuning.maxBytes > 0L) {
                            AppLog.w(TAG, "磁盘余量不足，缓存关闭：free=" + free + " requested=" + tuning.maxBytes)
                        }
                        return@run TimeoutStorageBackend(build())
                    }
                    if (effectiveMax < tuning.maxBytes) {
                        AppLog.w(TAG, "缓存上限按磁盘余量下调：" + tuning.maxBytes + " → " + effectiveMax)
                    }
                    // 后端先造出来：预读窗口要看它的 caps（SFTP 多连接时 maxParallelReads = 200）
                    val delegate = build()
                    SegmentedCacheBackend(
                        delegate = TimeoutStorageBackend(delegate),
                        rootDir = File(appContext.cacheDir, SEGMENT_CACHE_DIR),
                        readAheadScope = ioScope,
                        // 段大小与缓存总上限在构造时定（改它等于缓存作废，所以"下次连接生效"）…
                        segmentBytes = tuning.segmentBytes,
                        maxBytes = effectiveMax,
                        // 预读段数每次现读 ⇒ 设置里一改就生效（段大小只能下次连接生效）
                        readAheadSegments = tuning.readAheadSegments,
                        // **喂满多连接**：并发段数 = 同时在飞的 SSH 通道数（SFTP 多连接按 caps 放大）
                        readAheadWindow = readAheadWindowFor(delegate.caps, tuning.readAheadSegments),
                        // **按"连接"而不是"地址"分缓存**（2026-10-03 用户提问「局域网留了缓存，
                        // 切公网还要重新缓存吗？」）：同一连接下的局域网/公网地址共用同一份段缓存，
                        // 在家缓存过的部分，出门走公网直接复用。
                        namespace = "conn:" + record.id,
                    ).also { remoteCache = it }
                },
            )
        }.onFailure { t ->
            AppLog.w(TAG, "构造 " + protocolText + " 后端失败：" + record.name + " → " + redactUrl(address.display), t)
            _remoteNotice.value = "连接「" + record.name + "」切不过去：" + friendlyReason(t) + "（仍在使用本地根目录）"
        }.getOrNull()

        remoteRoot = next
        currentRemoteRecord = if (next == null) null else record
        remoteNetworkLabel = if (next == null) null else address.label.id
        remoteSignature = if (next == null) null else signature
        _remoteRootLabel.value = next?.label
        if (previous?.backend !== next?.backend) runCatching { previous?.backend?.close() }
        if (next != null) _remoteNotice.value = null
        publishRoot()
        next?.let { ioScope.launch { logProbe(it) } }
    }

    /**
     * 后端构造失败 → 给用户看的中文原因（R16：不把异常类名或库的英文 message 甩到界面上）。
     *
     * 我们自己抛的配置类错误本来就是中文（如「还没有保存密码…」），[ErrorText] 会原样保留。
     */
    private fun friendlyReason(t: Throwable): String = ErrorText.of(t, "配置或网络有问题")

    /** 修复产物的文件名：Movie.ts → Movie.repaired.mp4（重建命令固定输出 MP4）。 */
    private fun repairedFileNameOf(path: String): String {
        val name = path.substringAfterLast('/')
        val base = name.substringBeforeLast('.', name).ifEmpty { "repaired" }
        return base + ".repaired.mp4"
    }

    /** ffmpeg 进度 → 0..100（报不出总时长时给 0，界面显示不确定进度）。 */
    private fun percentOf(progress: FfmpegProgress): Int = progress.percent.coerceAtLeast(0)

    /** 本地连接 → 写回根目录配置（R12：content:// 走 SAF，绝对路径走全盘模式）。 */
    private suspend fun applyLocalConnectionRoot(record: ConnectionRecord) {
        val path = record.addresses.firstOrNull()?.host?.trim().orEmpty()
        if (path.isEmpty()) {
            AppLog.w(TAG, "本地连接 " + record.name + " 没有地址，忽略")
            return
        }
        if (path.startsWith("content://")) {
            settings.setSaf(path, record.name)
        } else {
            settings.setAllFiles(path)
        }
    }

    /** WebDAV 连接 → 选路 + 解密密码 + 建后端（R7/R6）。 */
    private suspend fun applyWebDavConnection(record: ConnectionRecord, network: NetworkContext) {
        val address = selectAddress(record, network)
        if (address == null) {
            closeRemoteRoot()
            return
        }
        installRemoteRoot(
            record = record,
            address = address,
            signature = ConnectionBackends.rebuildSignature(record, address),
            displayPath = ConnectionEndpoints.baseUrl(address.scheme, address.host, address.port),
            protocolText = "WebDAV",
        ) {
            val password = runCatching { connectionRepository.revealSecret(record.id) }.getOrNull()
            WebDavStorageBackend(
                WebDavConfig(
                    baseUrl = ConnectionEndpoints.baseUrl(address.scheme, address.host, address.port),
                    username = record.username,
                    password = password,
                    rootPath = record.basePath,
                    allowInsecureHttp = record.options.allowInsecureHttp,
                    connectTimeoutMs = record.options.connectTimeoutMs ?: WebDavConfig.DEFAULT_CONNECT_TIMEOUT_MS,
                ),
            )
        }
    }

    /**
     * SFTP 连接 → 选路 + 解密密码 + TOFU 主机密钥 + 建后端（**R2** 四协议 / R7 / R6）。
     *
     * 没存过密码时直接给一句能照做的提示（而不是让后端抛"必须提供密码或私钥"）：
     * 自用场景最常见的失败就是"建了连接忘了填密码"。
     */
    private suspend fun applySftpConnection(record: ConnectionRecord, network: NetworkContext) {
        val address = selectAddress(record, network)
        if (address == null) {
            closeRemoteRoot()
            return
        }
        installRemoteRoot(
            record = record,
            address = address,
            signature = ConnectionBackends.rebuildSignature(record, address),
            displayPath = ConnectionBackends.remoteDisplayPath("sftp", address, record.basePath),
            protocolText = "SFTP",
        ) {
            if (record.username.isNullOrBlank()) {
                error("还没有填用户名，请在连接页编辑这条连接并填写用户名")
            }
            val secret = runCatching { connectionRepository.revealSecret(record.id) }.getOrNull()
            if (secret.isNullOrEmpty()) {
                error("还没有保存密码，请在连接页编辑这条连接并填写密码")
            }
            // **多连接加速（2026-11-20）**：用户报外网 SFTP 只有 2-3 MB/s；2026-11-18 开发机实测
            // 单连接 2.2 MB/s、20 连接 × 10 通道 23-25 MB/s（零失败）。这里把 App 默认设成
            // 「20 条会话 × 10 通道」：目录/缩略图与播放共用一个池（元数据本身走独立会话的临时通道），
            // 小文件（< 512 MB）自动只开 2 条会话——建连开销大于收益时不吃亏。
            val sftpConfig = ConnectionBackends
                .sftpConfig(record, address, secret, hostKeyPolicy = SftpHostKeyPolicy.TOFU)
                .withMultiConnectionAcceleration()
            SftpStorageBackend(sftpConfig, sftpHostKeys)
        }
    }

    /**
     * FTP 连接 → 选路 + 解密密码 + 建后端（R2 / R7）。
     *
     * tls 列决定明文 / 显式 FTPS / 隐式 FTPS（认不出的一律明文，与连通性测试同一口径）。
     */
    private suspend fun applyFtpConnection(record: ConnectionRecord, network: NetworkContext) {
        val address = selectAddress(record, network)
        if (address == null) {
            closeRemoteRoot()
            return
        }
        installRemoteRoot(
            record = record,
            address = address,
            // tls 参与指纹：改加密方式要重建后端（明文与 FTPS 是两条不同的连接路径）
            signature = ConnectionBackends.rebuildSignature(record, address, extra = record.tls.orEmpty().lowercase()),
            displayPath = ConnectionBackends.remoteDisplayPath("ftp", address, record.basePath),
            protocolText = "FTP",
        ) {
            if (record.username.isNullOrBlank()) {
                error("还没有填用户名，请在连接页编辑这条连接并填写用户名（匿名 FTP 就填 anonymous）")
            }
            val secret = runCatching { connectionRepository.revealSecret(record.id) }.getOrNull()
            FtpStorageBackend(ConnectionBackends.ftpConfig(record, address, secret))
        }
    }

    /** 关掉远端后端（清除当前连接 / 连接被删 / 换协议时调用）。 */
    private fun closeRemoteRoot() {
        val previous = remoteRoot ?: return
        remoteRoot = null
        currentRemoteRecord = null
        remoteNetworkLabel = null
        remoteSignature = null
        _remoteRootLabel.value = null
        runCatching { previous.backend.close() }
        publishRoot()
    }

    /** 生效的后端：远端连接优先，其次本地根目录（R12 与 R8 的汇合点）。 */
    private fun publishRoot() {
        _root.value = remoteRoot ?: localRoot
        // 任务页的来源跟着"生效的根目录"一起换（换好后端才发信号，避免列到旧后端的内容）
    }

    private fun buildRoot(config: RootConfig): BrowserRootState? = when (config.mode) {
        RootModeKind.SAF -> BrowserRootState(
            mode = RootModeKind.SAF,
            label = appContext.getString(R.string.root_label_saf),
            displayPath = config.display,
            backend = LocalBackends.saf(appContext, config.value),
        )

        RootModeKind.ALL_FILES -> BrowserRootState(
            mode = RootModeKind.ALL_FILES,
            label = appContext.getString(R.string.root_label_all_files),
            displayPath = config.display.ifEmpty { config.value },
            backend = LocalBackends.file(File(config.value)),
        )

        // NONE 不会出现在已保存配置里；真出现也只当成「未选择」，绝不抛异常把首页炸掉（R12）
        RootModeKind.NONE -> null
    }

    /** 启动时做一次根目录自检并记日志（失败只提示，不阻塞 UI——浏览页自己会给错误卡片）。 */
    private suspend fun logProbe(root: BrowserRootState) {
        val report = runCatching { root.backend.probe() }.getOrNull() ?: return
        AppLog.i(
            TAG,
            "根目录自检 mode=${root.mode} path=${redactPath(root.displayPath)} ok=${report.ok} ${report.message.orEmpty()}",
        )
    }

    private fun hasAllFilesAccess(): Boolean =
        runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)

    /** 全盘模式的根：内部存储挂载点（`/storage/emulated/0`）。 */
    private fun allFilesRootPath(): String = Environment.getExternalStorageDirectory().absolutePath

    /**
     * SAF 树 URI → 展示名。
     *
     * 形如 `content://com.android.externalstorage.documents/tree/primary%3AMovies`，
     * 末段解码后是 `primary:Movies`，取冒号后的目录名；整盘授权（`primary:`）没有名字，
     * 用「内部存储」兜底。
     */
    private fun safDisplayName(uri: Uri): String {
        val segment = uri.lastPathSegment ?: return uri.toString()
        val name = segment.substringAfterLast(':')
        return name.ifEmpty { appContext.getString(R.string.root_label_internal_storage) }
    }

    // **2026-10-03 第二版教训**：LibVLC 探针**不再在启动时自动跑**。
    // 它跑在独立进程里，但"启动瞬间就拉一个会原生崩溃的进程"这件事本身在真机上会表现成
    // "打开 App 就看到崩溃提示"（用户报的就是"更新后打不开"）。现在改成**按需**：

    private companion object {

        /** 预读窗口上限（段）：20 段 × 4 MB ≈ 80 MB 在飞，喂满多连接又不把手机顶爆。 */
        const val MAX_READ_AHEAD_WINDOW = 20

        /** 后台不足 2 秒（转屏/权限框/PIP 切换）不重建连接。 */
        const val FOREGROUND_RECONNECT_MIN_BG_MS = 2_000L
        const val TAG = "app-container"

        /** LibVLC 启动探针最长等多久（主进程只读文件；等不到就按“不可用”回落 Media3）。 */
        const val VLC_PROBE_TIMEOUT_MS = 8_000L

        /** 探针轮询间隔。 */
        const val VLC_PROBE_POLL_MS = 120L






        /** 一次最多预约多少个文件（防止误点一个大目录）。 */
    const val CACHE_PICK_MAX_FILES = 300

    /** 播放指标留几条（诊断卡里够看清最近几次就够）。 */
    const val PLAYBACK_METRICS_KEEP = 5

    /** 缩略图两级缓存的磁盘根（App 缓存目录下）。 */
        const val THUMBNAIL_CACHE_DIR = "thumbnails"

        /** FFmpeg 兜底抽帧的临时文件目录。 */
        const val THUMBNAIL_WORK_DIR = "thumb-work"

        /** 图片查看器读取整张图片时的缓冲块（256 KiB）。 */
        private const val READ_BUFFER_BYTES = 256 * 1024

        /** 无写权限时字幕的落地目录（R14：App 私有目录，可分享/稍后重试）。 */


        /** 时间戳重建（R3/R11）产物目录（cacheDir 下）与 ffmpeg 中间文件目录。 */
        /** 远端随机读的分段缓存（plan 4.1 降级链第二级）。 */
        const val SEGMENT_CACHE_DIR = "segments"

        /** 打开即预取的段数（2 段 ≈ 8 MB，内网几乎瞬间，公网也不至于太铺张）。 */
        const val PREFETCH_HEAD_SEGMENTS = 2L

        /**
         * 预取时的**同一文件并发请求数**（**2026-10-14 用户问"可否单文件多线程"**）。
         *
         * 4 是折中：每次请求的往返（本项目实测公网 ≈600 ms）能被藏掉大部分，
         * 又不至于把一条家用上行/反代链路压出队头阻塞。**只用于预取，播放路径不并发。**
         */
        const val PREFETCH_CONCURRENCY = 4

        /** 拖拽预取的字节数（R4）：4 MB = 一个段。 */
        const val PREFETCH_BYTES = 4L * 1024 * 1024

        /**
         * 拖拽预览帧的时间桶（毫秒；**2026-11-28** 恢复 0.1.42 的能力）。
         *
         * 必须与 :feature:player-video 的 SeekPreviewPlan.BUCKET_MS 同一口径：
         * 界面按它判「同桶不重发」，这里按它算缓存 key——两边一旦错开，缓存等于没有。
         */
        const val PREVIEW_BUCKET_MS = 5_000L

        /** 预览图宽度（像素）：HUD 里放得下就行，别为预览花大成本（沿用 0.1.42 的 240 px）。 */
        const val PREVIEW_WIDTH_PX = 240

        /** 预览帧缓存条数：32 条 × 240 px WebP ≈ 几百 KB，够覆盖一次拖动经过的轨迹。 */
        const val PREVIEW_CACHE_SIZE = 32

        /** TS 索引缓存目录（R4）：与 :media:tsext 的 TsIndexStore 配套。 */
        const val TS_INDEX_DIR = "ts-index"

        const val TS_REPAIR_DIR = "ts-repair"
        const val TS_REPAIR_WORK_DIR = "ts-repair-work"

        /** 应用内更新（R20）：下载好的 APK 落在 filesDir/updates（已通过 FileProvider 暴露给安装器）。 */
        const val UPDATE_DIR = "updates"

        /** FileProvider authorities 后缀（applicationId + 它，debug 包也不会冲突）。 */
        const val UPDATE_AUTHORITY_SUFFIX = ".updates"

        /** APK 的 MIME（系统安装器只认它）。 */
        const val APK_MIME = "application/vnd.android.package-archive"
    }
}
