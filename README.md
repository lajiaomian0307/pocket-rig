# PocketRig (Game Connector)

> **把你的高性能 PC 游戏主机装进口袋** — 面向 Windows 11 + Android（深度调校真我 GT8 Pro 等 2K 144Hz 旗舰机）的一体化超低延迟跨网串流与掌机操控系统。

[![Release](https://img.shields.io/badge/Release-v20.9.0%20(Win%20%2B%20Android)-1ce8a5?style=flat-square)](https://github.com/lajiaomian0307/pocket-rig/releases/tag/v20.9.0)
[![Tests](https://img.shields.io/badge/Tests-491%20Passing-1ce8a5?style=flat-square)](#验证与测试)
[![Platform](https://img.shields.io/badge/Platform-Windows%2011%20%7C%20Android%207.0+-0f172a?style=flat-square)](#快速开始)

**PocketRig**（内部工程名 `Game Connector`）将 **Apollo / SudoVDA + Artemis (Moonlight) + 内置免配置 EasyTier P2P 穿透内核 + 一体化 Electron/Fastify/React 控制台 + 深度定制 Android 掌机客户端** 整合为开箱即用的完整软件方案：手机扫码完成一次绑定后，即可在 **局域网、内置 5G P2P 穿透（无 TUN 不占 VPN 槽位）、异地组网 VPN 或公网 DDNS** 下直连电脑，独占 2K 144Hz 独立扩展虚拟屏畅玩 PC 游戏。

---

## 核心特性

### 1. 真·双屏独立扩展与零污染游戏画质对齐
- **Win32 CCD 三层防镜像引擎 & 认证级断连自动回收守护**（[windows-display.cs](scripts/windows-display.cs)、[topology.ts](pc-hub/backend/src/display/topology.ts)、[V15_CHANNEL_STABILITY_PLAN.md](docs/V15_CHANNEL_STABILITY_PLAN.md)）：串流启动自动打破 Windows 11 记忆的 SudoVDA 跨显卡克隆模式，将独立虚拟屏扩展为主屏并精准应用手机目标分辨率与刷新率（如 `2560×1440 @ 144Hz`），电脑物理屏保持独立可用；若游戏误开在物理屏自动迁移至虚拟屏，并内置**认证级两层虚拟屏自动回收守护**（通过登录态 Apollo 管理接口 `GET /api/clients/list` 精确核验 `connected` 状态，杜绝匿名 `/serverinfo` 误杀活动串流，异常断网预留 15 秒缓冲 / 孤儿屏 3 次确认后再无损回收并恢复游戏配置）。
- **按手机真实硬件上限自动对齐游戏本体设置**（[adapters/](pc-hub/backend/src/games/adapters/)、[DeviceCapabilities.kt](android-client/app/src/main/java/com/gameconnector/display/DeviceCapabilities.kt)）：自动探测手机原生分辨率与最高刷新率（真我 GT8 Pro 默认 `2560×1440 @ 144Hz` 16:9 2K 满帧，可切 `3136×1440` 原生宽屏或省显卡档），启动前自动对齐游戏内分辨率、宽高比、帧率上限与无边框全屏（内置 **Longshot TOML** 与 **Unreal Engine `GameUserSettings.ini`** 适配器），退出后 **SHA-256 100% 字节级无损复原**。

### 2. 极限低延迟与丝滑画质链路
- **PC 端 NVENC 四档预设（含跨网抗突发高容错）与双栈/UPnP 控制**（[encoding.ts](pc-hub/backend/src/apollo/encoding.ts)、[V16_NETWORK_CEILING_PLAN.md](docs/V16_NETWORK_CEILING_PLAN.md)）：一键切换 `极速竞技（关 Two-Pass）` / `均衡 2K144` / `超清画质` / **`跨网稳连（VBV 增量 0 防突发 + 滚动帧内刷新 + 30% FEC）`**，并可在「环境体检」一键开关 Apollo **IPv6 原生双栈 (`address_family = both`)** 与 **UPnP 自动端口映射**并热重载引擎。
- **手机端低延迟全栈调校**（[WifiLatencyLock.kt](android-client/app/src/main/java/com/gameconnector/display/WifiLatencyLock.kt)、[StreamProfile.kt](android-client/app/src/main/java/com/gameconnector/display/StreamProfile.kt)）：串流自动锁定 Android `WIFI_MODE_FULL_LOW_LATENCY` 抑制 Wi-Fi 省电抖动；开放帧同步（最低延迟 / 丝滑防抖 / 极致顺滑）、解码协议（HEVC 10-bit / AV1 / H.264）、手动/自动码率（15–150 Mbps）、HDR 与音频路由（仅手机发声 / 双端发声）。
- **实时主机遥测 & 局域网毫秒探针**：桌面端与手机首页胶囊实时展示 RTX 显卡占用/温度、当前网络模式、LAN/WAN 延迟（ms）与显示拓扑。

### 3. 旗舰掌机级操控体验（实体手柄 + 虚拟手柄双栖）
- **零顶部遮挡游戏画布**：彻底去除游戏顶部悬浮拉手，仅通过 **返回键/手势、三指轻点、或实体手柄 `LB + RB + START`** 呼出总控抽屉。
- **全程手不离柄**（[ControllerNavigation.kt](android-client/app/src/main/java/com/gameconnector/gamepad/ControllerNavigation.kt)、[ControllerChordRouter.kt](android-client/app/src/main/java/com/gameconnector/gamepad/ControllerChordRouter.kt)、[RadialShortcutOverlay.kt](android-client/app/src/main/java/com/gameconnector/hud/RadialShortcutOverlay.kt)）：首页与抽屉全手柄导航；支持 Steam Deck 式 `BACK` 组合快捷键（`BACK+A` 2K 截图入相册、`BACK+X` 切手柄模拟鼠标、`BACK+Y` 呼出 `F1` 游戏设置、`BACK+RB` 8 方向 PC 快捷键盘轮盘），完整保留短按 `BACK+START` 透传给游戏。
- **手机硬件补强实体手柄**（[GyroAimController.kt](android-client/app/src/main/java/com/gameconnector/gamepad/GyroAimController.kt)、[HapticRumbleEngine.kt](android-client/app/src/main/java/com/gameconnector/gamepad/HapticRumbleEngine.kt)、[StickCurve.kt](android-client/app/src/main/java/com/gameconnector/gamepad/StickCurve.kt)）：用手机高精度陀螺仪为无陀螺仪拉伸手柄补强体感瞄准（支持 **按住 LT 拉弓/开镜自动激活**）；XInput 双马达震动透传至手机 X 轴线性马达；实体/虚拟摇杆抗漂移死区与响应曲线；Switch↔Xbox 键位一键互换；**每款游戏独立记忆全套档案（Per-Game Profile）**。
- **144Hz 零分配虚拟手柄工作室**：自由拖拽布局编辑、云同步、宏按键、连发/锁定切换与抽屉内实时透明度滑条。

### 4. 内置免配置 5G P2P 穿透 & 任意网络直连 & 在线自升级（OTA）
- **原生公网 IPv6 零隧道直连 + 全网必通 5G P2P 与真·多通道无缝续连（V11–V16）**（[p2p.ts](pc-hub/backend/src/network/p2p.ts)、[remote.ts](pc-hub/backend/src/network/remote.ts)、[EmbeddedP2pTunnel.kt](android-client/app/src/main/java/com/gameconnector/companion/EmbeddedP2pTunnel.kt)、[ConnectorGameActivity.kt](android-client/app/src/main/java/com/gameconnector/ui/ConnectorGameActivity.kt)）：
  - **原生公网 IPv6 零隧道直连**：PC Hub HTTPS 默认双栈监听，启用 Apollo IPv6 双栈后自动通过 `ipv6Endpoints` 发布物理全局单播 IPv6；手机端按 **局域网 → 原生 IPv6（1.8s 极速探测 + 证书指纹固定）→ VPN → 内置 P2P → 公网远程** 优先直通，直连时自动停掉 EasyTier 零封装开销，低延迟档直上 `1080p @ 60Hz · 20 Mbps`。
  - **内置无 TUN EasyTier `v2.7.2` 穿透内核加固**：双端四线程 + `--default-protocol udp --need-p2p --enable-kcp-proxy`（UDP 优先直连 + TCP 控制面 KCP 弱网加速）；PC 端锁定物理网卡监听并启用 `--bind-device true` 防御 `198.18.0.0/15` TUN 代理劫持，支持 8 节点池、`wss://...:443` 穿墙、可选 `--derp-map`（HTTPS）以及界面内置 **1 分钟自建国内低延迟专属中继命令生成器**。
  - **真·多通道无缝续连 & 开局直连等待窗 & 串流内实时调控**：串流中 `NetworkMonitor` 实时感知切网并强制刷新 EasyTier 套接字，断流按 `1.5s → 3s → 5s` 最多自动重连 **3 次**并支持 `LAN ↔ IPv6 ↔ 5G P2P` 跨通道自动重路由与码率钳位；开玩前若暂走中继自动提供 **3 秒直连打洞等待窗**；串流内每 10 秒实时刷新 `5G 直连 / IPv6 直连 / 5G 中继` 标识，弱网或连续高丢包时非模态横幅支持 **直接点击一键稳连降档**（`1080p 60Hz 14M → 900p 10M → 720p 8M`）。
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
前往 [Releases · v20.9.0 (Latest)](https://github.com/lajiaomian0307/pocket-rig/releases/latest) 直接下载：
- **Windows 11 电脑端安装程序**：`PocketRig-Setup-v20.9.0-x64.exe`（Hydra 纯黑炭灰 + Win11 Fluent 旗舰桌面 UI，NSIS 一键安装向导，内置双栈 HTTPS + **Apollo 跨网抗突发编码预设 (`wan_stable`) & IPv6/UPnP 一键开关** + **4 线程 UDP 优先 / `--bind-device true` / KCP 加速 / `--derp-map` EasyTier 核心 & 1 分钟自建中继助手** + 认证级虚拟屏守护，无需预装 Node.js）
- **Android 手机端安装包**：`PocketRig-Android-v20.9.0.apk`（Steam Deck / Daijishō 掌机画廊风首页，ARM64 + v2 签名，`versionCode 67`，内置 **原生公网 IPv6 零隧道直连** + **真·多通道 3 次指数退避无缝续连与切网套接字刷新** + **KCP 加速 `libeasytier_core.so`** + **开局 3 秒 P2P 直连等待窗** + **串流内实时通道刷新与高丢包可点横幅一键降档**，支持 GitHub Releases / PC Hub 双源在线自升级）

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
# 或直接打包 Windows x64 安装程序（输出至 pc-hub/release/PocketRig-Setup-v20.9.0-x64.exe）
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

- **PC Hub**：`npm run typecheck`、`npm test`（230 项单元测试覆盖 V16 双栈 HTTPS 监听与 IPv4 回退、物理全局 IPv6 发布门控、Apollo `wan_stable` 跨网防突发预设与 `/apollo/network-mode` 双栈/UPnP 开关、EasyTier `--bind-device true` / `--enable-kcp-proxy` / `--derp-map` 校验与真实双核 KCP+HTTPS 指纹实测、自建中继零密钥泄露助手、V15 认证级 Apollo 虚拟屏守护、TUN 代理预警、TLS 证书固定、限流、OTA、扫描器、Unreal/Longshot 适配器与 Win32 CCD 模拟）、`npm run build`、`npm run smoke:desktop`
- **Android Client**：`testDebugUnitTest`（41 套件 261 项单元测试覆盖 V16 原生公网 IPv6 严格证书固定直连与 `LAN → IPV6 → VPN → P2P → REMOTE` 选路、真·多通道 3 次指数退避无缝续连与 `LAN → 5G` 码率钳位、EasyTier KCP 加速与切网强制重启、开局 3 秒 P2P 直连等待窗、串流内实时线路刷新与高丢包可点横幅一键降档、非局域网 `1024B` 零分片包、四档智能画质推荐、安全 OTA、陀螺仪、震动与一游一档）、`assembleDebug`、`verify-android-apk.ps1`

---

## 安全模型与开源许可

- **安全边界**：所有本地高权限管理 API 严格限制于回环地址（拒绝 `X-Forwarded-*` 反代头伪造）；跨网接口强制 256-bit Bearer 令牌 + 滑动窗口限流；内置 P2P 隧道采用每机随机 256-bit 密钥 + 默认拒绝 Forward ACL（硬拦截 `47990`/`19527`）+ 隧道内 TLS 证书固定；外部 OTA 更新源强制仅允许 HTTPS 且绝不携带电脑令牌，安装前校验长度、SHA-256、包名、版本与签名；游戏配置文件修改前均创建 SHA-256 原子备份并自动无损还原。
- **上游致谢与许可证**：
  - `android-client` 基于 [ClassicOldSong/moonlight-android (Artemis)](https://github.com/ClassicOldSong/moonlight-android) 与 [moonlight-common-c](https://github.com/ClassicOldSong/moonlight-common-c) 深度定制，沿用 **GPLv3** 许可证；详细上游提交与版权声明见 [android-client/UPSTREAM.md](android-client/UPSTREAM.md)。
  - 内置 P2P 穿透核心基于 [EasyTier/EasyTier](https://github.com/EasyTier/EasyTier)（**LGPL-3.0**）；串流服务端与虚拟显示驱动致谢 [Apollo](https://github.com/ClassicOldSong/Apollo)、SudoVDA 与 ViGEmBus。
