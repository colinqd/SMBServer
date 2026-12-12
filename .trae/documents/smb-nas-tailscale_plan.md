# P2P 摄像头手动录像最小链路实施计划

## 1. 首版目标

只交付一条可实际使用的最小链路：

```text
一台远端摄像头的 RTSP 流
        ↓
摄像头侧配套代理（Android 网关模式 / Linux agent）
        ↓ 内嵌 EasyTier，P2P 直连优先，失败可加密中继
本 App 内的 P2P + RTSP 客户端
        ↓ 手动开始 / 停止
现有共享目录中的 MP4
        ↓
Windows 通过现有 SMB 读取、播放
```

首版限制：

- 只接入**一台摄像头、最多一路正在进行的录像**；
- 只做**手动启停录像**，不做移动侦测、ONVIF 事件和连续录像；
- App 内提供录像列表，并调用系统播放器打开；不做专用播放器、筛选和视频编辑；
- 不做多路、PTZ、AI、转码、配额、复杂保留策略和开机自启；
- Windows 首版指与手机同一局域网、通过现有 SMB 访问。Windows 自身的外网 P2P 接入不在本次范围；
- 用户不安装 Tailscale/EasyTier 等第三方 App，但允许 EasyTier 开源库/核心作为我们程序的一部分；
- 不承诺所有 NAT 都能直连。直连失败时按已确认需求使用端到端加密中继，并在界面显示“直连/中继/离线”。

事件录像、Linux 完整安装包、长期运行加固等在最小链路实测通过后另行迭代，不阻塞首版。

## 2. 调研结论

- 当前项目是单 App 的 SMB 服务器，没有摄像头、P2P、RTSP 或录像模块。
- SMB 监听所有网卡的 `4450`；`ConfigManager` 管理共享、用户和端口；`StorageUtils` 可将 SAF 目录转成 `java.io.File`，适合直接写入 MP4。
- 现有网络回调在活动 IP 变化时会断开全部 SMB 客户端。新增虚拟网络后需要验证并避免误断 LAN 连接。
- 当前 SMB 声明签名能力但未实现完整签名。只有 Windows 实测因签名失败时才补齐，不预先重写 SMB。
- EasyTier 官方提供 Android JNI：`runNetworkInstance`、`stopAllInstances`、节点信息查询等；支持 `arm64-v8a` 等 ABI。
- EasyTier 的 `--no-tun`、`--socks5`、`-n/--proxy-networks` 和 `--port-forward` 可在不建立全局 Android VPN 的情况下，让本 App 主动访问远端摄像头或其所在局域网。
- `alexeyvasilyev/rtsp-client-android` 支持 RTSP over TCP、Basic/Digest、H.264/H.265，并能直接输出未解码的 NAL 单元和音频样本，适合不转码录制。候选版本 `7.2.2`，实施时锁定实际验证版本。
- EasyTier 为 LGPL-3.0，RTSP 库为 Apache-2.0；需要保留许可证、版权声明和版本/源码获取说明。

## 3. 前置确认

实施阶段 0 前准备一台可测试的 Android 或 Linux 摄像头，并取得（不写入计划、不提交 Git）：

- RTSP URL、用户名、密码；
- 视频编码（优先 H.264/H.265）和音频编码；
- 摄像头与代理是同一设备，还是代理与摄像头位于同一局域网；
- 测试网络：至少能模拟两个不同网络，而不是只在同一 Wi-Fi 下验证。

若暂时没有远端网络条件，先在同一 LAN 验证 RTSP 和 MP4，再用手机热点/另一网络验证 P2P；不能把同 LAN 测试称为外网 P2P 验证。

## 4. 实施步骤

### 步骤 1：先打通 P2P + RTSP 技术链路

1. 固定 EasyTier 版本并引入官方 Android JNI 及接口；优先构建 `arm64-v8a`，避免一开始处理全部 ABI。
2. 用最小配置启动 No-TUN 实例：私有网络名、高强度密钥、固定虚拟 IP、`secure-mode`、本地 SOCKS5、测试 peer。
3. Linux 摄像头侧先提供一个最小 `camera-agent`：托管同一版本 EasyTier 核心，配置固定虚拟 IP；摄像头在另一局域网时配置 `proxy_networks`。
4. 在本 App 调试界面或诊断入口验证：
   - 能启动/停止 P2P；
   - 能看到对端和直连/中继状态；
   - 通过 SOCKS5 访问摄像头的 RTSP TCP 端口；
   - RTSP `DESCRIBE/SETUP/PLAY` 成功并收到 H.264/H.265 数据。
5. 如果摄像头或 RTSP 库对 SOCKS5 兼容不好，改用 EasyTier `port_forward`：把 `127.0.0.1:<本地端口>` 转发到摄像头虚拟 IP/子网地址的 `554`。
6. 如果 JNI 在指定设备上无法工作，依次评估官方 FFI 或随包核心进程；若必须改变整体网络架构，暂停并说明原因。

**检查点**：不打开第三方组网 App，本 App 能经 P2P 收到真实摄像头视频；直连和中继状态可区分。此检查点未通过前，不投入完整录像 UI。

### 步骤 2：实现手动录像核心

1. 新增一个简单摄像头配置：名称、RTSP URL、用户名、密码、摄像头目标地址；首版只保存一条记录。
2. RTSP 固定优先使用 TCP interleaved，避免额外协商 RTP/UDP 端口。
3. 从 SDP/RTP 获取 H.264/H.265 的 SPS/PPS/VPS，等待关键帧后开始写入。
4. 使用 `MediaMuxer` 将编码样本直接封装为 MP4：
   - 不转码；
   - 优先支持 H.264 + AAC；H.265 按设备/播放器实测决定是否保留；
   - 不支持的音频编码先只录视频并提示，不做实时音频转码；
   - 归一化 RTP 时间戳，处理断线和重连。
5. 提供开始、停止、当前录制时长/大小、连接状态和错误信息。
6. 录像中使用前台服务，持有 Wi-Fi 高性能锁；息屏测试时再决定是否默认持有 CPU WakeLock，避免不必要耗电。
7. 录制文件先写 `.part`，正常停止后再改为 `.mp4`；断线时尽可能收尾当前文件并停止/按用户选择重连。首版不承诺进程被强杀后最后一段仍可播放。

### 步骤 3：接入现有存储、SMB 和最简 UI

1. 用户选择现有可写共享目录，录像保存到：

   ```text
   <共享根目录>/Recordings/<摄像头ID>/<yyyyMMdd_HHmmss>.mp4
   ```

2. 写入前检查目录存在、可写和剩余空间；失败时明确提示，不影响已有共享文件。
3. 已完成文件加入媒体扫描；录像列表显示文件名、时间、大小，点击调用系统播放器，支持分享/删除由系统或后续版本处理。
4. 主页增加“远程摄像头”入口和 P2P 状态；保留现有 SMB 管理功能。
5. 摄像头密码和网络密钥使用 Android Keystore 加密保存，不写入日志或配置导出；RTSP URL 日志必须脱敏。
6. 检查 `NetworkManager`/`SmbForegroundService`：建立或断开虚拟网络只更新 P2P 状态，不断开已有 LAN SMB；只有真实 LAN 地址变化才执行原有清理。

### 步骤 4：Windows/SMB 兼容验证

1. 保持 SMB 端口 `4450`、强密码用户和现有共享，不向公网开放端口。
2. Windows 通过 `\\<手机LAN-IP>\<共享名>` 映射并播放、复制录像。
3. 若 Windows 因签名策略无法连接，先记录协商和错误；确认是 SMB 签名缺失后，再最小补齐 SMB 2.1 签名。否则不扩大改动。
4. 按既有要求，Android 端只用猫头鹰做 SMB 回归，不使用 Xplore。

## 5. 涉及文件

预计新增：

- `app/src/main/java/com/example/smbserver/p2p/EasyTierManager.kt`
- `app/src/main/java/com/example/smbserver/camera/CameraConfig.kt`
- `app/src/main/java/com/example/smbserver/camera/CameraRepository.kt`
- `app/src/main/java/com/example/smbserver/camera/RtspRecorder.kt`
- `app/src/main/java/com/example/smbserver/camera/Mp4Writer.kt`
- `app/src/main/java/com/example/smbserver/service/CameraForegroundService.kt`
- `app/src/main/java/com/example/smbserver/ui/CameraActivity.kt` 及对应布局
- `camera-agent/`：Linux 最小启动配置、systemd 示例和版本说明；Android 先复用 App 内网关配置，不另做完整摄像头 App。

预计修改：

- `app/build.gradle.kts`、`gradle/libs.versions.toml`：EasyTier JNI、RTSP 库、ABI 和许可证配置；
- `app/src/main/AndroidManifest.xml`：摄像头 Activity、前台服务及 `specialUse` 用途；
- `app/src/main/java/com/example/smbserver/manager/NetworkManager.kt`；
- `app/src/main/java/com/example/smbserver/service/SmbForegroundService.kt`；
- `app/src/main/java/com/example/smbserver/MainActivity.kt` 与 `activity_main.xml`：入口和状态；
- 必要时 `app/src/main/java/com/example/smbserver/smb/SmbProtocolHandler.kt`：仅在 Windows 签名问题确认后修改。

## 6. 验证标准

### P2P 与拉流

- App 内可启动/停止内嵌 P2P，重启后配置仍可恢复。
- 在两个不同网络下能连接摄像头；记录直连或中继、延迟和重连结果。
- 中继模式可用且界面如实显示“中继”；不能把中继连接显示成 P2P。
- 错误密码、摄像头离线、P2P 离线和 RTSP 超时均有明确提示。

### 录像

- 手动开始后生成 `.part`，停止后变成可播放 `.mp4`。
- 至少录制一段包含画面和（摄像头支持时）声音的文件；检查时长、音视频同步、拖动播放和无持续花屏。hgffghiiihgydd
- 拉流中断后不破坏之前完成的文件；App 能显示错误并允许重新开始。
- 空间不足/目录不可写时停止并提示，不删除已有录像。

### App 与 Windows 访问

- App 录像列表能看到完成文件，并能用系统播放器打开。
- Windows 能通过现有 SMB 看到、复制和播放同一文件。
- 建立/断开 P2P 不会误断现有 LAN SMB；原有共享、用户和设置回归正常。
- `.\gradlew.bat assembleDebug --console=plain` 成功。

## 7. 主要风险与处理

- **严格 NAT/CGNAT 导致无法直连**：使用已确认的加密中继兜底；若用户后续要求纯直连，只能明确失败，不能保证成功。
- **Android JNI/ABI 构建受阻**：步骤 1 先验证，必要时使用 FFI/核心进程；架构变化需重新确认。
- **摄像头 RTSP 兼容性差**：首版限定 H.264/H.265 + 常见鉴权，优先 TCP；记录具体型号和编码，不承诺所有摄像头。
- **手机后台/息屏导致断流**：首版先验证前台服务和 Wi-Fi 锁；若 MIUI 限制明显，再增加电池白名单引导和 CPU 锁。完整开机恢复放到下一阶段。
- **进程异常导致最后一段 MP4 损坏**：正常停止必须收尾；`.part` 不进入完成列表。后续再做短分段或崩溃恢复。
- **许可证合规**：固定 EasyTier/RTSP 库版本，保留 LICENSE、NOTICE 和对应源码获取信息。

## 8. 最小链路之后的迭代

只有上述真实链路通过后，才按优先级增加：

1. ONVIF PullPoint / 画面变化事件录像、事件前后预录和冷却；
2. 多摄像头、自动重连、分段、保留策略和开机自启；
3. Linux 安装包、Android 摄像头网关完整界面和长期运行诊断；
4. 更完整的 App 回放、筛选、导出与 Windows 外网访问代理。
