# 局域网 RTSP 手动录像最小实施计划

## 1. 目标与边界

先实现一条可在真实环境验证的链路：

```text
同一局域网内的摄像头 RTSP 流
        ↓ RTSP over TCP
当前 Android 手机
        ↓ 手动开始 / 停止，不转码封装 MP4
现有可写共享目录 /Recordings
        ↓
App 内系统播放器查看；Windows 通过现有 SMB 读取和复制
```

本轮只做：

- 一台摄像头、一路录像、手动启停；
- RTSP URL、用户名、密码和测试连接；
- H.264 + AAC 优先，H.265 按真机与播放器兼容性验证；
- 录像状态、时长、文件大小、错误提示；
- 录像列表，点击调用系统播放器；
- 写入现有 SMB 共享目录，Windows 局域网读取。

本轮明确不做：

- 不做 P2P、NAT 穿透、中继、虚拟组网或摄像头侧代理；
- 不做移动侦测、ONVIF 事件、连续录像、分段和预录；
- 不做多路、回放播放器自研、筛选、剪辑、保留策略和开机自启；
- 不修改 Windows 外网访问能力。

**外网结论**：用户确认摄像头没有公网 IPv6、没有厂商 P2P SDK，远端也没有可运行连接器。只有摄像头内网 RTSP 地址时，手机无法从外网单方面与其建立 P2P。后续若要做外网访问，必须先具备上述条件之一，不能把本轮局域网成果当作外网能力。

## 2. 仓库调研

- 当前 App 是 SMB 服务器，没有 RTSP、录像或摄像头配置模块。
- `ConfigManager` 已管理共享和用户；`ShareConfig` 包含本地路径、只读和启用状态，可直接选择一个可写共享作为录像目标。
- `StorageUtils` 已用于 SAF 目录到 `java.io.File` 路径的转换；本轮优先复用已配置共享路径，不新增另一套存储授权流程。
- `SmbForegroundService` 已有前台通知、Wi-Fi 锁和服务状态管理，但它的启动前提是存在启用共享。录像服务应独立，避免与 SMB 生命周期互相影响。
- `BootReceiver`、网络变化断连和 SMB 签名不属于本轮必要改动，默认不修改。
- `app/build.gradle.kts` 的 minSdk 24、targetSdk 35，已启用 ViewBinding、协程和前台服务。
- 候选 RTSP 库为 `com.github.alexeyvasilyev:rtsp-client-android`，已核实支持 RTSP over TCP、Basic/Digest，以及未解码 H.264/H.265/AAC 数据回调；候选版本 `7.2.2`，实施时锁定并验证。
- 该 RTSP 库为 Apache-2.0；新增依赖时保留版本和许可证声明。

## 3. 实施步骤

### 1. 引入并验证 RTSP 依赖

1. 在 Gradle 版本目录中锁定 RTSP 库版本，添加 JitPack 仓库（如尚未配置）。
2. 先实现最小连接诊断：连接、OPTIONS/DESCRIBE/SETUP/PLAY、鉴权和读取音视频能力。
3. 使用真实摄像头验证 RTSP over TCP；记录编码、SPS/PPS/VPS、AAC 配置和鉴权方式。
4. 若依赖在当前构建环境不可用，再比较固定源码模块或其他维护中的 RTSP 客户端，不自行从零实现 RTSP/RTP。

### 2. 保存单摄像头配置

新增 `CameraConfig` 与 `CameraRepository`：

- 摄像头名称、RTSP URL、用户名、目标共享名；
- 密码通过 Android Keystore 加密后保存，不写入明文 SharedPreferences、日志或配置导出；
- 首版只维护一条配置，JSON/偏好读取异常时回退到未配置状态，不导致 App 崩溃；
- RTSP 日志只记录 host、port 和 path 的必要部分，隐藏 userinfo、密码及完整查询参数。

### 3. 实现录制核心

新增 `RtspRecorder` 和 `Mp4Writer`：

1. 使用独立 IO 线程维持 RTSP 会话，停止时关闭 Socket 并退出读取循环。
2. 优先请求 RTP interleaved over TCP，避免额外协商 UDP 端口。
3. 根据 SDP 和首个关键帧初始化 `MediaMuxer`：
   - H.264 处理 SPS/PPS；
   - H.265 处理 VPS/SPS/PPS；
   - AAC 处理 AudioSpecificConfig；
   - 视频等待关键帧后开始写入，避免开头花屏；
   - 归一化 RTP 时间戳，处理回绕和明显异常跳变。
4. 不重新编码。AAC 等受支持音轨与视频一起写入；G.711/Opus 等不能直接进入当前 MP4 轨道的音频先忽略，并在界面提示“仅录制视频”，不做实时转码。
5. 录制文件先写入目标共享下的 `Recordings/.part/`，文件名由时间戳和会话 ID 生成；正常停止并完成 muxer 收尾后，再移动为：

   ```text
   <共享根目录>/Recordings/<yyyyMMdd_HHmmss>.mp4
   ```

6. 开始前检查共享存在、已启用且非只读、目录可写、剩余空间达到安全阈值；失败则直接提示，不创建无效录制。
7. 出现鉴权失败、超时、Socket 断开或写入失败时停止本次录制，尽可能收尾当前文件并显示错误。首版不做无限自动重连。
8. 进程被强杀可能导致当前 `.part` 无法播放；`.part` 不进入完成录像列表，不承诺崩溃恢复。

### 4. 增加独立录像前台服务

新增 `CameraRecordingService`：

- 提供开始/停止操作和 `StateFlow` 状态：空闲、连接中、录制中、停止中、错误；
- 通知显示摄像头名称、录制时长、文件大小和停止动作；
- 录制期间持有 Wi-Fi 高性能锁，停止或服务销毁时释放；
- 与 `SmbForegroundService` 解耦；本轮不改变 SMB 的启动、停止和网络回调；
- Android 14+ 使用 `specialUse` 前台服务类型，用途明确为“从局域网摄像头录制视频”；
- 服务被销毁时关闭 RTSP、muxer、线程和 WakeLock，避免泄漏。

### 5. 增加最简界面

新增 `CameraActivity` 和对应布局：

- 配置摄像头名称、RTSP URL、用户名、密码和目标可写共享；
- “测试连接”只验证连接和媒体信息，不开始录像；
- 开始/停止录像，显示状态、错误、时长和大小；
- 完成录像列表显示时间、文件大小，点击通过 `FileProvider` + `ACTION_VIEW` 调用系统播放器；
- 长按或详情提供系统分享入口可选；不实现专用播放器和删除策略；
- 在 `MainActivity` 增加“摄像头录像”入口，保留现有 SMB 界面和操作。

新增 `FileProvider` 配置，仅暴露本应用生成的录像目录，不暴露整个共享存储。

### 6. 存储与 Windows 验证

1. 完成的 MP4 通过 `MediaScannerConnection` 扫描，并确保 SMB 能立即看到完整文件。
2. Windows 通过 `\\<手机LAN-IP>\<共享名>` 打开、复制和播放。
3. 如果 Windows 因 SMB 签名策略无法访问，先确认失败确实由签名缺失导致，再单独制定最小 SMB 2.1 签名修复；本轮不预先修改协议代码。
4. Android 端 SMB 回归按既有要求使用猫头鹰，不使用 Xplore。

## 4. 涉及文件

新增：

- `app/src/main/java/com/example/smbserver/camera/CameraConfig.kt`
- `app/src/main/java/com/example/smbserver/camera/CameraRepository.kt`
- `app/src/main/java/com/example/smbserver/camera/CredentialStore.kt`（或放入 `security/`）
- `app/src/main/java/com/example/smbserver/camera/RtspRecorder.kt`
- `app/src/main/java/com/example/smbserver/camera/Mp4Writer.kt`
- `app/src/main/java/com/example/smbserver/camera/RecordingRepository.kt`
- `app/src/main/java/com/example/smbserver/service/CameraRecordingService.kt`
- `app/src/main/java/com/example/smbserver/ui/CameraActivity.kt`
- `app/src/main/res/layout/activity_camera.xml`
- `app/src/main/res/xml/file_paths.xml`

修改：

- `app/build.gradle.kts`、`gradle/libs.versions.toml`：RTSP 依赖、仓库和必要的打包配置；
- `app/src/main/AndroidManifest.xml`：Activity、Service、FileProvider 和前台服务用途；
- `app/src/main/java/com/example/smbserver/MainActivity.kt`、`app/src/main/res/layout/activity_main.xml`：入口；
- `app/src/main/res/values/strings.xml`：新增界面文案；
- `app/src/main/java/com/example/smbserver/smb/SmbProtocolHandler.kt`：仅在确认 Windows 签名问题后修改。

## 5. 验证

### 构建与配置

- `.\gradlew.bat assembleDebug --console=plain` 成功。
- 摄像头配置、密码加密保存和进程重启后的读取正常；错误 JSON/缺失字段不会导致崩溃。
- 错误 RTSP 地址、错误密码、摄像头离线和目录不可写都有明确提示。

### 真实录像

- 同一局域网内测试连接成功，并能收到视频。
- 手动开始后状态变为“录制中”，停止后生成完整 `.mp4`，临时 `.part` 不进入完成列表。
- 至少验证一段实际录像：可播放、时长正确、拖动正常、无持续花屏；摄像头支持 AAC 时验证音画同步。
- 录制中断开 Wi-Fi 或停止摄像头，服务能结束本次录制并显示错误，不残留无法停止的通知或线程。
- 存储不足、共享被禁用/改为只读时有明确错误，不删除已有文件。

### SMB 与 App 访问

- App 录像列表可打开系统播放器。
- Windows 可通过现有 SMB 看到、复制并播放录像。
- 原有共享、用户、启动/停止 SMB 和猫头鹰文件操作无回归。
- 不修改路由器、不开放公网端口，也不新增任何外网服务。

## 6. 风险与处理

- **摄像头 RTSP 实现不兼容**：优先 H.264 + AAC、TCP 和 Basic/Digest；记录具体品牌型号与编码，按真实错误适配。
- **音频无法直接封装**：先保证视频完整，明确提示仅视频；不在首版引入复杂转码。
- **H.265 封装/播放差异**：以真机和 Windows 实测为准，不把 H.265 作为首版必须通过项；必要时提示改用 H.264 子码流。
- **RTP 时间戳或丢包导致 MP4 异常**：使用库解析后的样本，等待关键帧并校验时间戳；异常时结束当前文件，避免无限写入损坏样本。
- **息屏后录像中断**：首版通过前台服务和 Wi-Fi 锁验证；若设备省电策略仍杀进程，记录具体 ROM 限制，后续再增加电池白名单和 CPU 锁。
- **最后一段因强杀损坏**：使用 `.part` 隔离，不声称支持崩溃恢复；后续再做分段或 fragmented MP4。
- **外网需求仍未解决**：这是网络可达性问题，不是 RTSP/SMB 协议问题。后续依据真实条件选择公网 IPv6、厂商 SDK 或远端连接器，另行评审。

## 7. 实施记录与实测结果（2026-12-12）

### 实际实现偏差

- 未使用 `MediaMuxer/MPEG4Writer`。测试机 Android 13/MIUI 对 AVC CSD 和 Annex-B 样本处理不一致，出现过 `FORTIFY: write` abort 及 `Missing codec specific data`。
- 改为录制时顺序保存 Annex-B H.264 和 ADTS AAC 原始流，停止后使用 `org.mp4parser:isoparser/muxer:1.9.56` 生成 MP4；音频封装失败时回退为纯视频。
- 增加 `AnnexB` 统一 NAL 起始码，并在文件头/IDR 前写入 SPS/PPS。
- 使用只读 `RecordingContentProvider`，按已配置共享中的文件名校验并提供 `Recordings/*.mp4`，未新增 `file_paths.xml`。
- 新增 `THIRD_PARTY_NOTICES.txt` 记录 RTSP、mp4parser、AspectJ 和 SLF4J 依赖。
- **音频修复（2026-12-12 补充）**：音频一直为 0，根因有两处，均在 RTSP 库内部：
  1. `RtpHeaderParser` 只接受 interleaved 通道 `0x00`，而音频 SETUP 使用 `2-3`，导致音频包被整体跳过；
  2. `AacParser` 只支持“一个 RTP 包恰好一个 AU”，低码率 AAC 常见的多 AU 包被丢弃。
  5.7.1 仍只接受通道 0 且强制 `compileSdk 37`，因此改为把该库最小源码集（`com/alexvas/**`，Apache-2.0，tag 5.3.0）内置到项目中，只做上述两处最小修改，并改为显式依赖 `media3-common/media3-container 1.4.1`，不升级 Kotlin/compileSdk。

### 已通过

- `assembleDebug`、`testDebugUnitTest`、`assembleRelease` 均成功；release R8/资源压缩通过。
- 单元测试 4 项通过，其中 `AdtsAacTest` 3 项覆盖 ADTS 头（44.1kHz 单声道帧长 107）、不支持的采样率返回 null、Annex-B 起始码归一化。
- 安装到 `192.168.110.7:37005`（M2012K10C，Android 13）成功。
- 使用电脑 `192.168.110.228` 上的 MediaMTX + ffmpeg 合成 H.264/AAC RTSP 测试源，App 的“测试连接”成功。
- 手动录像并正常停止后生成 `20261212_102446.mp4`（4,506,009 字节，仅视频，修复前）。
- `ffprobe`：H.264、1280×720、201 帧、8.04 秒；`ffmpeg -v error -i ... -f null -` 未报告解码错误。
- App 录像列表显示文件，点击后由 MIUI 系统播放器打开；修复了列表项系统资源导致的主线程崩溃。
- **音频修复后实测**：
  - `20261212_110712.mp4`：视频 H.264 1280×720 / 249 帧 / 9.96s，音频 AAC 44100Hz 单声道 / 428 帧 / 9.94s，完整解码无误。
  - `20261212_110955.mp4`：视频 6.000s / 150 帧，音频 5.991s / 258 帧，音视频时长对齐。
  - `volumedetect`：mean -21.1 dB、max -18.0 dB，确认不是静音。
  - 界面提示为“录像已保存：…”，不再出现“仅含视频”告警。

### 尚未通过/未验证

- Windows 11 `New-SmbMapping -TcpPort 4450` 返回系统错误 1208（`ERROR_EXTENDED_ERROR`）。当前 Windows 强制 SMB 签名，而服务端没有完整签名实现，需后续确认并补齐 SMB 2.1 签名；因此 Windows SMB 播放/复制未通过。
- 未使用真实品牌摄像头验证；未验证息屏、网络中断、存储不足、进程强杀和猫头鹰完整回归。
- 跨包分片的 AAC（RFC 3640 §3.3.5）仍未支持；低码率摄像头通常不触发，若遇到会表现为该帧丢失而非整段失败。
- 未提交、未推送 Git；未修改 `D:\MyProg\aegis` 中任何文件。

## 8. 音视频同步实现（2026-12-12 补充）

### RTSP 的事实

RTSP/RTP 不会传输“已经混好音轨的 H.264”。H.264 是纯视频编码，标准 RTSP 会话由多条独立 track 组成（视频 RTP、音频 RTP），每条 track 有独立 RTP 时钟；把它们合成 MP4 是**接收端**的职责。只有少数设备/服务提供 MPEG-TS over RTP（m=video, MP2T）这类已复用流，此时才能原样落盘，但本项目当前对接的标准摄像头不提供。

### 本次改动

1. 视频时间戳改用 RTP 时钟（90kHz）换算为微秒；音频改用 track 采样率（如 44.1kHz）换算。原库把两者都按 90kHz 的固定系数换算，音频时间轴会错一倍。
2. 录制器按 RTP 时间戳把 NAL 聚合成访问单元，并为每个视频/音频样本记录 PTS；只有开放 GOP 的 I 帧也能作为起始画面（原实现只认 IDR，遇到非 IDR I 帧会永远不开始录制）。
3. 封装时用 PTS 差值生成逐帧时长（`TimedTrack` 覆盖 `getSampleDurations()`），不再假设固定帧率；丢帧表现为更长的显示间隔，而不是让整段视频“变慢”而与音频脱节。
4. 音频在首个可解码视频帧之前不写入，避免音轨早于画面；`TimedTrack` 支持通过空编辑（elst）延迟轨道起始，用于存在明确起始偏移时对齐。

### 实测

| 录像 | 视频 | 音频 | 说明 |
|---|---|---|---|
| `20261212_115041.mp4` | 1036 帧 / 47.08s | 2024 帧 / 46.997s | 逐帧时长 989×40ms + 47×160ms（丢帧保留间隔），两轨相差 83ms（0.18%） |
| `20261212_115520.mp4` | 217 帧 / 9.76s | 407 帧 / 9.45s | 短录制，尾部音频在停止时未完全到达 |

- 提示音检测：`silence_end` 间隔 0.9985s（源为 1s），音频无累积漂移。
- `ffmpeg -v error -i ... -f null -` 解码无错误。

### 已知限制

- 停止录制时不做网络排空，末尾最多一个音频包的数据可能缺失。
- 若摄像头/服务提供 MPEG-TS 单流，可直接落盘 `.ts` 实现零重封装；这是后续可选的兼容分支。

## 9. RTCP SR 精确轨间对齐（2026-12-12 补充）

### 实现

1. `RtpHeaderParser`：interleaved 奇数通道（1/3）按 RTCP 整包读掉，解析首个 SR 的 SSRC、NTP 时间与对应 RTP 时间戳；复合包首包不是 SR 时直接丢弃。
2. `RtspClient`：新增 `TrackClock`，按 32 位有符号差展开 RTP 时间戳（处理回绕/重复包），并保存每轨最近一次 SR 的 NTP↔RTP 映射；用 RTP 包的 SSRC 识别 track，早到的 SR 先按 SSRC 缓存，认出 track 后归属。
3. 新增回调 `onRtspSenderReport(isVideo, ntpUs, rtpUs)`；`RtspRecorder` 记录两轨最近一次 SR，停止时连同两轨首样本的绝对 RTP 时间传给 `Mp4Finalizer`。
4. `Mp4Finalizer`：`视频起始 = SR.ntpUs + (首视频样本RTP - SR.rtpUs)`，音频同理；差值即真实轨间偏移，写为空编辑（elst）延迟较晚的一条轨。两轨缺 SR、或偏移超过 2s 时回退为逐轨首样本对齐。
5. `AlignedMp4Builder`：mp4parser 的 `DefaultMp4Builder.createEdts()` 用 `Movie.getTimescale()`（实测为首条轨的 25），而 mvhd 用 `getTimescale(movie)`（各轨最小公倍数 44100），导致空编辑时长按错误刻度写入（173ms 被写成 0.09ms）；改为覆盖 `createEdts` 统一使用 mvhd 的时间刻度。注意不能等到 `build()` 之后再加 elst，否则 mdat 偏移会失效、H.264 解析直接报 `Invalid NAL unit size`。

### 实测

- 单元测试新增 `RtcpSenderReportTest`：解析 SR、忽略 RR、拒绝无效 NTP。
- E2E（MediaMTX + ffmpeg，音频用 `-itsoffset 0.5` 发布）：日志 `RTCP 对齐：音频相对视频偏移 219ms`，`mux … delay audio=219ms`；`ffprobe` 显示 `audio start_time=0.219049`、`video start_time=0`，elst 条目为 `9660 / 1,492,992`（movie timescale 44100），`ffmpeg -v error` 解码无报错。
- 修复前的旧实现（无 SR 对齐）两轨起点恒为 0，无法反映这类偏移。

### 仍未覆盖

- SR 由服务端按发送时刻生成；若摄像头 SR 的 NTP 与 RTP 对应关系本身不准，偏移会跟随其误差。
- 偏移超过 2s 会被夹到 2s，正常摄像头不会出现。
- 视频样本数由 `H264TrackImpl` 决定（多 slice 帧会被拆成多个样本），数量与访问单元数不一致时逐帧时长回退为固定帧率；本轮流已实测解码与时长正常。

## 10. 多摄像头、分段与保留策略（2026-12-12 补充）

### 实现

- **多摄像头配置**：`CameraConfig` 增加 `id`；`CameraRepository` 改为保存列表（`cameras_v2`），首次读取时自动把旧的单条 `single_camera_v1` 迁移为列表并删除旧键。界面增加摄像头下拉框与“新建/删除”，删除只移除配置、不动录像文件。
- **同一时间只录一路**：`CameraRecordingService` 通过 `EXTRA_CAMERA_ID` 指定本次录制对象，未指定时取列表第一路；同时录制多路未实现。
- **分段录像**：新增 `RecordingSettings`（单段分钟数、单段 MB、保留天数、容量上限）。达到任一分段阈值后，在**下一个 I 帧**处切换新文件，不重连 RTSP、不丢帧；每段独立封装为 MP4 并按时间戳命名。封装放在独立的 `rtsp-mux` 线程，避免读盘阻塞 RTP 读取。
- **删除**：录像列表长按 → 确认 → `RecordingStorage.deleteRecording()`，只允许删除所选共享 `Recordings` 根目录下的文件。
- **保留策略**：`RecordingStorage.planRetention()` 为纯函数——先删超龄文件，再在总容量超限时从最旧的删起、但至少保留最新一段；开始录像前和每段完成后各执行一次。
- 分段完成通过新回调 `onSegmentReady(file)` 通知服务，用于媒体扫描、列表刷新和保留清理。

### 实测（MediaMTX + 两路 ffmpeg 源，设备 192.168.110.7:37005）

- 旧单条配置成功迁移为列表，界面可在两路摄像头之间切换并各自保存 URL。
- 将单段大小设为 3 MB 后录制：生成 `20261212_152733/152805/152836/152906.mp4`（前 3 段各 3.18 MB，末段 2.48 MB），`ffprobe` 显示视频 800 帧/32s、音频同期，`ffmpeg -v error` 解码无报错；界面提示“已保存 …（共 4 段）”。
- 第二组录像（camtest）生成 5 段，其中一段 SR 偏移为负，`delay video=343ms` 被正确写入（音频在前时改为延迟视频）。
- 长按删除 `20261212_151400.mp4` 后文件从设备消失、列表刷新。
- 人为构造一个 2025-01-01 的过期文件，开始录像时被保留策略自动删除。
- 测试后已通过 `run-as` 把设备上的单段大小恢复为默认 1024 MB（30 分钟）。

### 已知限制

- MediaMTX 日志出现一次 `reader is too slow, discarding 38 frames`：分段封装时的磁盘 IO 竞争会让服务端丢掉少量帧；如需更稳，可限制并发封装或把分段写入放到独立存储。
- 分段边界最多丢一个访问单元：切段时音频从新分段的第一个包开始，边界处可能有 <100ms 的音频截断。
- 同时录制多路摄像头未实现，配置与界面已支持多路切换。
- Windows SMB 签名、真实摄像头回归仍未处理。
