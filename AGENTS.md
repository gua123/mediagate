# mediagate — 项目工作空间约定

> Android 多协议媒体播放器（本地 / WebDAV / SFTP / FTP），小米澎湃 OS，自用 sideload。
> **计划权威：`docs/plan.md`**。

## 1. 硬约束与红线

- **记忆数据绝不入库 git**：`.dsh-meow/` 已在 .gitignore；提交前双查 `git check-ignore -v .dsh-meow/memory.db` 与 `git diff --cached --name-only | grep dsh-meow`。
- **凭据不进 git**：账号密码只存工作区记忆库与 App 连接记录（Keystore 加密）；`keystore/`、`keystore.properties`、`*.jks/keystore`、`local.properties` 均已忽略。
- **环境按项目隔离**：构建/命令前先 `source scripts/env.sh`；JDK 21 / Gradle 9.8 / Android SDK / NDK 都在项目私有 `.toolchain/`。
- **仓库公开**：任何真实内网地址、公网域名/IP、账号、端口一律用示例值；发版走 `scripts/publish-update.sh`。
- 发版纪律：小改动攒着，重大错误修好即发；发版后冻结源码、核对 tag 指向 release commit。

## 2. 方案要点

- minSdk 33 / targetSdk 36 / compileSdk 37.2；界面简体中文单语。
- **视频播放：LibVLC 3.7.7 内核**（2026-11-12 用户要求「将视频播放引擎更改为 libvlc，并设置为硬解模式」）；媒体源经本机回环 HTTP 代理复用同一 `StorageBackend`（WebDAV/SFTP/FTP/本地都走它），代理支持 Range 拖拽。
- **硬解**：`Media.setHWDecoderEnabled(true, true)`（Android 上落成 `:codec=mediacodec_ndk,all`）；**Media3 只作内部兜底**（独立进程 `:vlcprobe` 探针失败/构造异常时回落，不进入切换入口），音频仍用 Media3 ExoPlayer。
- **LibVLC 网络缓存按连接地址类型**：局域网 1500 ms、公网 4000 ms、本地/未知 1000 ms（`VlcCachePolicy`，2026-11-12 用户要求）。
- 数据层：统一 `StorageBackend` → `RandomAccessSource`；Media3 `BackendDataSource` 实现远端拖拽 seek；.ts 索引缓存。
- 字幕已整条移除；FFmpeg 只做抽帧兜底、时间戳重建。
- 后台播放：MediaSessionService + 前台服务。
- **连接模型（2026-11-01 用户要求）**：一条连接只能一个地址、一种网络类型（公网或局域网二选一）；不再先内网后外网自动切换；卡片上的复制动作统一为全量复制连接。

## 3. 目录

    app/ core/{common,model,database,crypto,network,download} data/{storage-api,storage-local,storage-webdav,storage-sftp,storage-ftp}
    media/{engine,playback,thumbnail,tsext,ffmpeg}
    feature/{home,browser,viewer-image,player-video,player-audio,connections,settings,update}
    docs/ scripts/

## 4. 常用命令

    source scripts/env.sh
    ./gradlew :app:assembleDebug
    ./gradlew :app:testDebugUnitTest

## 5. 当前进度

- 线上正式版 **0.1.115 / versionCode 116**（0.1.109～0.1.114 已连续发布）。
- 2026-11 完成连接模型简化：单地址/单网络类型、全量复制连接（复制后打开副本编辑器）。
- 2026-11-12 视频内核改为 LibVLC 3.7.7 + 硬解 + LAN/WAN 缓存；回环代理恢复，独立进程探针把关，失败自动回落 Media3。
- 2026-11-17 修两处浏览器/存储层缺陷：① 超时被当成取消抛出 → 界面永久「正在加载…」（0.1.111）；② 硬超时后作废 SFTP 会话，避免卡死线程拖死后续请求（0.1.112）。
- **2026-11-18 修复 SFTP 大文件播不出**（三个 bug）：① 存储层 newFixedThreadPool(12) 被永不返回的 JSch 阻塞读占满 → 后续 withContext 排队、连 openRead 第一行都进不去，改 newCachedThreadPool；② SftpRangeStream 里 absolute = pos 少加流起点 start → 任何偏移都从文件第 0 字节读，VLC 请求尾部拿到 ftyp、报 moov atom not found，改 absolute = start + pos；③ 播放页返回只导航不停播，新增 VideoPlayerViewModel.stop()（返回/左上角走它，HOME/锁屏仍保持后台播放）。新增 LoopbackProxyRealSftpTest（真 SFTP + 真代理）钉住大偏移读取，改存储层后务必跑它。
- **2026-11-29 发布 0.1.115**（versionCode 116，六项）：① 蓝牙耳机下视频没声音——LibVLC 音频输出钉死 `--aout=android_audiotrack`、`AudioDeviceCallback` 路由一变就重建输出并用 `:start-time` 续位置、蓝牙起播预热（经典 300 ms / LE 100 ms）、起播收敛为唯一入口 `startPlayback()`（7c6eeeb）；② WebDAV 流内并行读——稳态 3 路 × 1 MiB、起播 8 MiB 用 4 路、429/503 降级 + Retry-After、`parallelReadWindows` 开关（默认 3，0 = 旧行为，3403b92）；③ 横屏播放设置弹层加 `verticalScroll` + 源码护栏测试；④ 音量语义重构——手势路径 App ≤100% 联动系统媒体音量（100% = 系统满档）、>100% 纯增强、LibVLC 立方刻度换算（200% 下发 126%，两内核响度对齐）、恢复路径只写 App 内增益（2026-11-29 真机缺陷：恢复记忆值把系统音量拉到 150/150）；⑤ 拖动进度条显示缩略图（`SeekPreviewGate` 去抖/单飞 + HUD「生成中…」+ 手势内 8 条缓存 + :app 32 条 LRU）；⑥ `SeekSettleGuard` 防快进后进度回滚（真机 560 采样 0 负增量）。全量 JVM 单测 **1670 例 0 失败**（1 例缓存基准按 `MEDIAGATE_BENCHMARK` 环境变量跳过）。
- 本机无安卓设备，真机验收靠用户（adb over mDNS 可远程调试）。
