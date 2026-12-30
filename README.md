# PocketRig (Game Connector)

> **把你的高性能 PC 游戏主机装进口袋** — 面向 Windows 11 + Android（深度调校真我 GT8 Pro 等 2K 144Hz 旗舰机）的一体化超低延迟跨网串流与掌机操控系统。

[![Release](https://img.shields.io/badge/Release-v20.8.0%20(Win%20%2B%20Android)-1ce8a5?style=flat-square)](https://github.com/lajiaomian0307/pocket-rig/releases/tag/v20.8.0)
[![Tests](https://img.shields.io/badge/Tests-459%20Passing-1ce8a5?style=flat-square)](#验证与测试)
[![Platform](https://img.shields.io/badge/Platform-Windows%2011%20%7C%20Android%207.0+-0f172a?style=flat-square)](#快速开始)

**PocketRig**（内部工程名 `Game Connector`）将 **Apollo / SudoVDA + Artemis (Moonlight) + 内置免配置 EasyTier P2P 穿透内核 + 一体化 Electron/Fastify/React 控制台 + 深度定制 Android 掌机客户端** 整合为开箱即用的完整软件方案：手机扫码完成一次绑定后，即可在 **局域网、内置 5G P2P 穿透（无 TUN 不占 VPN 槽位）、异地组网 VPN 或公网 DDNS** 下直连电脑，独占 2K 144Hz 独立扩展虚拟屏畅玩 PC 游戏。

---

## 核心特性

### 1. 真·双屏独立扩展与零污染游戏画质对齐
- **Win32 CCD 三层防镜像引擎 & 认证级断连自动回收守护**（[windows-display.cs](scripts/windows-display.cs)、[topology.ts](pc-hub/backend/src/display/topology.ts)、[V15_CHANNEL_STABILITY_PLAN.md](docs/V15_CHANNEL_STABILITY_PLAN.md)）：串流启动自动打破 Windows 11 记忆的 SudoVDA 跨显卡克隆模式，将独立虚拟屏扩展为主屏并精准应用手机目标分辨率与刷新率（如 `2560×1440 @ 144Hz`），电脑物理屏保持独立可用；若游戏误开在物理屏自动迁移至虚拟屏，并内置**认证级两层虚拟屏自动回收守护**（通过登录态 Apollo 管理接口 `GET /api/clients/list` 精确核验 `connected` 状态，杜绝匿名 `/serverinfo` 误杀活动串流，异常断网预留 15 秒缓冲 / 孤儿屏 3 次确认后再无损回收并恢复游戏配置）。
- **按手机真实硬件上限自动对齐游戏本体设置**（[adapters/](pc-hub/backend/src/games/adapters/)、[DeviceCapabilities.kt](android-client/app/src/main/java/com/gameconnector/display/DeviceCapabilities.kt)）：自动探测手机原生分辨率与最高刷新率（真我 GT8 Pro 默认 `2560×1440 @ 144Hz` 16:9 2K 满帧，可切 `3136×1440` 原生宽屏或省显卡档），启动前自动对齐游戏内分辨率、宽高比、帧率上限与无边框全屏（内置 **Longshot TOML** 与 **Unreal Engine `GameUserSettings.ini`** 适配器），退出后 **SHA-256 100% 字节级无损复原**。

### 2. 极限低延迟与丝滑画质链路
- **PC 端 NVENC 三档预设**（[encoding.ts](pc-hub/backend/src/apollo/encoding.ts)）：一键切换 `极速竞技（关 Two-Pass）` / `均衡 2K144` / `超清画质` 并热重载串流引擎。
- **手机端低延迟全栈调校**（[WifiLatencyLock.kt](android-client/app/src/main/java/com/gameconnector/display/WifiLatencyLock.kt)、[StreamProfile.kt](android-client/app/src/main/java/com/gameconnector/display/StreamProfile.kt)）：串流自动锁定 Android `WIFI_MODE_FULL_LOW_LATENCY` 抑制 Wi-Fi 省电抖动；开放帧同步（最低延迟 / 丝滑防抖 / 极致顺滑）、解码协议（HEVC 10-bit / AV1 / H.264）、手动/自动码率（15–150 Mbps）、HDR 与音频路由（仅手机发声 / 双端发声）。
- **实时主机遥测 & 局域网毫秒探针**：桌面端与手机首页胶囊实时展示 RTX 显卡占用/温度、当前网络模式、LAN/WAN 延迟（ms）与显示拓扑。

### 3. 旗舰掌机级操控体验（实体手柄 + 虚拟手柄双栖）
- **零顶部遮挡游戏画布**：彻底去除游戏顶部悬浮拉手，仅通过 **返回键/手势、三指轻点、或实体手柄 `LB + RB + START`** 呼出总控抽屉。
- **全程手不离柄**（[ControllerNavigation.kt](android-client/app/src/main/java/com/gameconnector/gamepad/ControllerNavigation.kt)、[ControllerChordRouter.kt](android-client/app/src/main/java/com/gameconnector/gamepad/ControllerChordRouter.kt)、[RadialShortcutOverlay.kt](android-client/app/src/main/java/com/gameconnector/hud/RadialShortcutOverlay.kt)）：首页与抽屉全手柄导航；支持 Steam Deck 式 `BACK` 组合快捷键（`BACK+A` 2K 截图入相册、`BACK+X` 切手柄模拟鼠标、`BACK+Y` 呼出 `F1` 游戏设置、`BACK+RB` 8 方向 PC 快捷键盘轮盘），完整保留短按 `BACK+START` 透传给游戏。
- **手机硬件补强实体手柄**（[GyroAimController.kt](android-client/app/src/main/java/com/gameconnector/gamepad/GyroAimController.kt)、[HapticRumbleEngine.kt](android-client/app/src/main/java/com/gameconnector/gamepad/HapticRumbleEngine.kt)、[StickCurve.kt](android-client/app/src/main/java/com/gameconnector/gamepad/StickCurve.kt)）：用手机高精度陀螺仪为无陀螺仪拉伸手柄补强体感瞄准（支持 **按住 LT 拉弓/开镜自动激活**）；XInput 双马达震动透传至手机 X 轴线性马达；实体/虚拟摇杆抗漂移死区与响应曲线；Switch↔Xbox 键位一键互换；**每款游戏独立记忆全套档案（Per-Game Profile）**。
- **144Hz 零分配虚拟手柄工作室**：自由拖拽布局编辑、云同步、宏按键、连发/锁定切换与抽屉内实时透明度滑条。

### 4. 内置免配置 5G P2P 穿透 & 任意网络直连 & 在线自升级（OTA）
- **内置无 TUN 全网必通 5G P2P 穿透与外网高稳定通道（V11–V15）**（[p2p.ts](pc-hub/backend/src/network/p2p.ts)、[EmbeddedP2pTunnel.kt](android-client/app/src/main/java/com/gameconnector/companion/EmbeddedP2pTunnel.kt)、[StreamProfile.kt](android-client/app/src/main/java/com/gameconnector/display/StreamProfile.kt)、[NetworkMonitor.kt](android-client/app/src/main/java/com/gameconnector/companion/NetworkMonitor.kt)）：PC 与 Android 双端内嵌 EasyTier `v2.7.2` 用户态核心（`--no-tun --use-smoltcp --multi-thread --multi-thread-count 4 --default-protocol udp --need-p2p` 四线程 + UDP 优先直连，免装虚拟网卡、不占用手机 `VpnService` 槽位）；PC 端优先绑定真实物理网卡 IPv4/IPv6 避免被 `198.18.0.0/15` 代理虚拟网卡（TUN）劫持，支持 TUN 冲突预警与防 FakeIP 虚假 `0ms` 误排测速；支持最多 **8 个多主机多协议中继池** + `wss://域名:443/路径` 穿墙 + **Wi-Fi ↔ 5G 切网自动重连**；非局域网强制启用 **`1024B` 零分片包 + `STREAM_CFG_REMOTE`**、抗抖动 `60Hz · 16→12→10→8 Mbps` 稳连阶梯与 `SMOOTH` 帧同步，并在串流总控抽屉实时显示 `5G 直连 / IPv6 直连 / 5G 中继` 及支持 **「一键稳连降档」**。
- **连接后智能画质推荐与弱网预警（[StreamNetworkAdvisor.kt](android-client/app/src/main/java/com/gameconnector/display/StreamNetworkAdvisor.kt)）**：连上电脑后综合当前链路（直连/中继、延迟、抖动、丢包率）与手机硬件上限自动评定四档可玩性（`网络极佳 / 网络良好 / 网络受限 / 网络过差`），首页卡片直接给出推荐分辨率/帧率/码率/帧同步/编码并支持 **「一键应用推荐」**；若网络过差暂不支持正常游玩，首页标红预警并在开玩前弹出确认拦截（支持「按最低兼容设置临时尝试 / 仍按当前设置进入 / 取消」）。
- **多地址自动故障切换**（[remote.ts](pc-hub/backend/src/network/remote.ts)、[EndpointResolver.kt](android-client/app/src/main/java/com/gameconnector/companion/EndpointResolver.kt)）：保留严格绑定安全模型（120 秒一次性配对码 + Android Keystore AES-256-GCM 令牌 + Apollo 证书 + 按 IP 滑动窗口 `429` 限流），支持 **局域网 → 异地组网 VPN → 内置 5G P2P 穿透 → 公网/DDNS** 无感切换，在家连 Wi-Fi 自动停掉 P2P 隧道省电，切 5G 自动拉起隧道并收敛码率防卡顿。
- **双源安全自升级**（[updates/index.ts](pc-hub/backend/src/updates/index.ts)、[AppUpdater.kt](android-client/app/src/main/java/com/gameconnector/companion/AppUpdater.kt)）：支持自动后台检查（6 小时节流 + 跳过版本）与一键手动检查；默认支持 GitHub Releases 与已绑定 PC Hub 双源更新，安装前强制校验 **字节长度 + SHA-256 + 包名 + 版本递增 + 签名一致** 后拉起系统升级。

---

## 系统架构

```mermaid
flowchart LR
    Phone["Android Client (PocketRig / Artemis Fork)\n2K 144Hz · Gyro · Haptics · OTA · Multi-Endpoint"]
    Hub["PC Hub (Electron + Fastify + React)\nPairing · Scanner · Telemetry · CCD Guard · OTA Server"]
    Apollo["Apollo + SudoVDA + ViGEmBus\nNVENC 10-bit HEVC · Virtual Display · Virtual Gamepad"]
    Game["PC Games (Steam / Epic / Longshot / UE)\nAuto-Aligned Config + Lossless SHA-256 Restore"]

    Phone <-->|"LAN / VPN / DDNS\nBearer Token + Rate Limit"| Hub
    Phone <-->|"Moonlight Protocol\nHEVC 144Hz + XInput + Rumble"| Apollo
    Hub -->|"Managed Lifecycle + Win32 CCD"| Apollo
    Hub -->|"Config Adapter + Window Relocate"| Game
    Apollo -->|"Independent Virtual Display"| Game
```

### 仓库结构

| 目录 | 说明 |
| --- | --- |
| `pc-hub/backend` | Fastify 控制面服务端（配对授权、Apollo 托管、Win32 显示拓扑守卫、游戏扫描/适配器、GPU 遥测、OTA 更新服务端） |
| `pc-hub/frontend` | React + Vite + Tailwind CSS 桌面管理台（游戏库、扫码与远程连接、手柄布局、环境体检） |
| `pc-hub/desktop` | Electron 单实例托盘壳进程（内置后端进程同开同关、快捷托盘恢复单屏与引擎重载） |
| `android-client` | 定制 Android 客户端（基于 Artemis/Moonlight-Android GPLv3，`com.gameconnector.*` 全部旗舰模块） |
| `shared/schemas` | PC 与 Android 共享的 JSON Schema Draft 7 契约 |
| `scripts` | Windows 体检、Apollo/防火墙配置、Win32 CCD 桥接、隔离 Android 工具链与免 UAC 自启脚本 |
| `docs` | 完整架构蓝图、通信协议与 V2–V10 演进设计文档 |

---

## 快速开始

### 下载预编译发行版（Windows + Android）
前往 [Releases · v20.8.0 (Latest)](https://github.com/lajiaomian0307/pocket-rig/releases/latest) 直接下载：
- **Windows 11 电脑端安装程序**：`PocketRig-Setup-v20.8.0-x64.exe`（Hydra 纯黑炭灰 + Win11 Fluent 旗舰桌面 UI，NSIS 一键安装向导，内置后端与 **4 线程 UDP 优先 EasyTier P2P 核心** + **认证级 Apollo `/api/clients/list` 虚拟屏守护（根治串流中误回收）** + **物理网卡监听绑定与代理 TUN 冲突预警/防假延迟测速** + 原生 TLS，无需预装 Node.js）
- **Android 手机端安装包**：`PocketRig-Android-v20.8.0.apk`（Steam Deck / Daijishō 掌机画廊风首页，ARM64 + v2 签名，`versionCode 66`，内置 **4 线程 UDP 优先** `libeasytier_core.so` + **抗抖动跨网稳连阶梯（`1080p 60Hz · 16M` → `720p 60Hz · 8M`）** + **串流内实时直连/中继通道标识与总控抽屉「一键稳连降档」** + Wi-Fi↔5G 自动重连 + 四档智能画质推荐与弱网拦截，支持 GitHub Releases / PC Hub 双源在线自升级）

### 运行 PC Hub（Windows 11）
环境要求：Windows 11 64-bit、Node.js 22.12+、npm 10、已安装 [Apollo](https://github.com/ClassicOldSong/Apollo/releases/latest)（含 SudoVDA 与 ViGEmBus）。

```powershell
Set-Location .\pc-hub
npm ci
npm run typecheck
npm test
npm run build
npm run desktop
# 可选：按 SHA-256 下载并校验 EasyTier v2.7.2 内置 P2P 二进制（不入库 Git）
..\scripts\fetch-easytier.ps1 -Platform All
# 或直接打包 Windows x64 安装程序（输出至 pc-hub/release/PocketRig-Setup-v20.8.0-x64.exe）
npm run dist:win
```

> 建议以管理员身份运行 PC Hub（或运行 `.\scripts\relaunch-elevated.ps1` / 可选 `.\scripts\setup-autostart.ps1 -Install` 配置开机提权自启），以解锁完整的 Windows 11 SudoVDA 独立虚拟屏拓扑切换能力。

### 构建 Android 客户端（隔离工具链）

```powershell
# 首次初始化隔离 JDK 17 / Android SDK / NDK（不污染系统环境变量）
.\scripts\setup-android-toolchain.ps1

# 运行单元测试、编译 Debug APK 并验证 ARM64 与 v2 签名
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\android-gradle.ps1 testDebugUnitTest
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\android-gradle.ps1 assembleDebug
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\verify-android-apk.ps1
```

### 跨任意网络连接指引
1. 先在电脑端打开「手机配对」，用手机扫码完成一次性设备绑定；
2. **推荐零端口映射方案**：在电脑与手机同时安装 **Tailscale**（或 ZeroTier）并登录同一账号，PC Hub 会自动识别虚拟组网地址并同步给已绑定手机，出门切 5G 自动切换直连；
3. **公网 IP / DDNS 方案**：在 PC Hub「手机配对 → 跨网与远程连接」填入域名与端口，按需执行 `.\scripts\setup-apollo.ps1 -AllowRemoteNetwork` 放行防火墙并在路由器配置端口映射。

---

## 验证与测试

- **PC Hub**：`npm run typecheck`、`npm test`（213 项单元测试覆盖 V15 认证级 Apollo `/api/clients/list` 串流守护与 fail-closed 防误杀、物理网卡监听绑定、`198.18.0.0/15` TUN 代理检测与防假延迟测速排序、EasyTier 4 线程 UDP 优先双核实测、V13 8 节点中继池与 `wss://...:443/path` 校验、V12 Hydra/Fluent 旗舰 UI、TLS 证书固定、限流、OTA、扫描器、Unreal/Longshot 适配器与 Win32 CCD 模拟）、`npm run build`、`npm run smoke:desktop`
- **Android Client**：`testDebugUnitTest`（40 套件 246 项单元测试覆盖 V15 EasyTier `--default-protocol udp --need-p2p`、抗抖动跨网 `60Hz · 16→12→10→8 Mbps` 阶梯与 `720p` 兜底、串流内直连/中继通道标识与总控抽屉一键稳连降档、非局域网 `1024B` 零分片包与 `STREAM_CFG_REMOTE`、`NetworkMonitor` 切网防抖自动重连、`StreamNetworkAdvisor` 四档智能画质推荐与弱网拦截、公网 HTTPS 指纹固定、安全 OTA、陀螺仪、震动与一游一档）、`assembleDebug`、`verify-android-apk.ps1`

---

## 安全模型与开源许可

- **安全边界**：所有本地高权限管理 API 严格限制于回环地址（拒绝 `X-Forwarded-*` 反代头伪造）；跨网接口强制 256-bit Bearer 令牌 + 滑动窗口限流；内置 P2P 隧道采用每机随机 256-bit 密钥 + 默认拒绝 Forward ACL（硬拦截 `47990`/`19527`）+ 隧道内 TLS 证书固定；外部 OTA 更新源强制仅允许 HTTPS 且绝不携带电脑令牌，安装前校验长度、SHA-256、包名、版本与签名；游戏配置文件修改前均创建 SHA-256 原子备份并自动无损还原。
- **上游致谢与许可证**：
  - `android-client` 基于 [ClassicOldSong/moonlight-android (Artemis)](https://github.com/ClassicOldSong/moonlight-android) 与 [moonlight-common-c](https://github.com/ClassicOldSong/moonlight-common-c) 深度定制，沿用 **GPLv3** 许可证；详细上游提交与版权声明见 [android-client/UPSTREAM.md](android-client/UPSTREAM.md)。
  - 内置 P2P 穿透核心基于 [EasyTier/EasyTier](https://github.com/EasyTier/EasyTier)（**LGPL-3.0**）；串流服务端与虚拟显示驱动致谢 [Apollo](https://github.com/ClassicOldSong/Apollo)、SudoVDA 与 ViGEmBus。
