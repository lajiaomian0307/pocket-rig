# Game Connector — 系统架构与分阶段开发蓝图

> **项目定位**：面向局域网 60/120FPS 极致流畅体验的「PC 游戏 → Android 手机」串流与双模操控软件。  
> **核心策略**：底层音视频硬编解码与低延迟 UDP 传输完全复用成熟的 **Apollo（Sunshine 分支）+ Artemis（Moonlight Android 分支）+ SudoVDA + ViGEmBus** 引擎；自研层专注打造「零门槛扫码配对、`.lnk`/启动器级游戏库管理、按游戏定制的专业虚拟手柄与实体手柄无感接管、环境一键体检」。

---

## 1. 本机实测基线与真实约束（Hardware & Environment Ground Truth）

在设计架构前，已对目标开发机完成实机摸底，所有方案严格贴合以下事实：

| 维度 | 本机实测状态 | 架构设计影响 |
| :--- | :--- | :--- |
| **操作系统** | Windows 11 家庭版 64-bit (`10.0.26300`) | 原生支持 DXGI Desktop Duplication、WGC 与 SudoVDA 虚拟显示器 |
| **显卡配置（关键）** | **双显卡笔记本**：`NVIDIA GeForce RTX 3060 Laptop GPU`（2560×1600 @ 165Hz）+ `AMD Radeon(TM) Graphics` | **必须显式绑定 NVIDIA GPU**（NVENC H.265/H.264 硬编），防止采集落到核显导致跨 GPU 拷贝掉帧或黑屏 |
| **虚拟手柄驱动** | `Nefarius Virtual Gamepad Emulation Bus` (**ViGEmBus**) **已安装且状态正常 (`OK`)** | 无需重新折腾内核签名驱动；PC Hub 启动体检直接验证可用性 |
| **已有虚拟显示器** | 存在 `GameViewer Virtual Display Adapter`、`OrayIddDriver` | Apollo 内置 **SudoVDA** 会为每台手机分配独立虚拟显示 ID；体检模块需提示用户避免与其他远控虚拟屏争抢主屏 |
| **首个目标游戏** | `D:\Games\Longshot`（含 `Longshot.lnk`、`LongshotLauncher.exe`、`exefs/`、`romfs/`、`.portable`） | **重大发现**：`Longshot.lnk` 带有关键启动参数：`--play D:\Games\Longshot\Longshot\data\versions\bf7a28c824f93611 --profile D:\Games\Longshot\Longshot\data\profiles\default --launcher-home D:\Games\Longshot\Longshot\data`（工作目录 `D:\Games\Longshot`）。**游戏扫描器必须原生解析 `.lnk` 快捷方式参数与工作目录，而非只扫 `.exe`！** |
| **本机工具链** | 已安装 `git`、`node v22.22.0`、`npm`、`python 3.15.2`、`java 25.0.3`、`gh` | **缺失 Android 编译环境**（无 `ANDROID_HOME`、无 Android SDK/NDK，且 `Java 25` 不兼容 Artemis 所需的 `Java 17`）。Phase 0 需提供隔离式工具链引导脚本，下载独立 JDK 17 + Android Command-Line Tools + SDK/NDK |
| **串流内核现状** | 本机尚未安装 Apollo / Sunshine | PC Hub 需内置「Apollo 状态检测 + 一键引导安装/配置同步」流程 |
| **目标手机（专机适配）** | **真我 GT8 Pro (16+256GB)**：6.79" 2K 直屏 **3136×1440**（约 19.6:9 / 2.178:1，大 R 角）、**144Hz** 刷新率、3200Hz 瞬时触控、**第五代骁龙 8 至尊版 (Adreno 840)** + 独显芯片 R1 | 内置 **GT8 Pro 专属画质档位**（无黑边精确比例 `3136×1440` / `2352×1080` / `1960×900`、144Hz/120Hz 强制锁定、`HEVC 10-bit` 与 RTX 3060 NVENC 黄金配对，避免使用 3060 不支持的 AV1 硬件编码）+ 大 R 角安全区与防侧滑误触适配 |

### 1.1 真我 GT8 Pro (16+256GB) 专属优化档案
针对真我 GT8 Pro 的硬件特性，在 PC 端虚拟屏配置与 Android 客户端中内置以下一级优化（自动识别 `ro.product.model` 或用户一键勾选）：
1. **点对点无黑边分辨率预设（严格匹配 `3136:1440 = 2.1778:1`）**：
   - **GT8 Pro 竞技 144Hz（推荐默认）**：`2352 × 1080` @ **144 FPS**（或 120 FPS）、HEVC (H.265)、55 Mbps — RTX 3060 跑游戏轻松高帧且全屏无黑边，骁龙 8 至尊版硬解延迟 `< 4ms`。
   - **GT8 Pro 2K 满血原画**：`3136 × 1440` @ **120 FPS**（或 60 FPS）、HEVC 10-bit HDR、80 Mbps — 点对点 508 PPI 无缩放模糊。
   - **GT8 Pro 稳帧省电**：`1960 × 900` @ **60 FPS**、HEVC、25 Mbps。
2. **编码黄金配对**：RTX 3060 Laptop（Ampere 架构）支持 **NVENC H.264 / HEVC (H.265 10-bit)**，不支持 AV1 硬编；GT8 Pro 预设强制优选 **HEVC 10-bit**，既省带宽又保留 2K 暗部细节与低延迟。
3. **realme UI 高刷锁帧与大 R 角防误触**：
   - Android 串流 Activity 主动通过 `WindowManager.LayoutParams.preferredDisplayModeId` 与 `Surface.setFrameRate(fps, FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)` 锁定 144Hz / 120Hz，防止 realme UI 自动降频到 60Hz。
   - 读取 Android `WindowInsets.displayCutout` 与 `getRoundedCorner(...)` 动态计算虚拟手柄安全边界，并通过 `setSystemGestureExclusionRects` 屏蔽左右边缘系统侧滑返回误触。

---

## 2. 总体系统架构

```mermaid
flowchart TB
    subgraph PC["Windows 11 PC 端（RTX 3060 + ViGEmBus）"]
        UI["PC Hub 桌面应用\n(React + Vite + Electron 托盘)"]
        COMP["PC Hub Companion 服务\n(Node.js + TypeScript :19527)\nmDNS广播 / 扫码配对代理 / 游戏库(.lnk解析) / 布局云同步 / 环境体检"]
        APOLLO["Apollo 串流内核\n(NVENC硬编 + SudoVDA动态虚拟屏 + UDP低延迟传流 + REST API :47990)"]
        VIGEM["ViGEmBus 内核驱动\n(虚拟 Xbox 360 / DS4 手柄 + 震动反馈)"]
        GAME["目标游戏进程\n(如 D:\\Games\\Longshot)"]

        UI <-->|"HTTP / WS"| COMP
        COMP <-->|"Apollo REST API & apps.json 原子同步"| APOLLO
        APOLLO -->|"创建匹配手机比例/高刷的虚拟屏"| GAME
        APOLLO -->|"注入手柄/键鼠输入 & 读取震动"| VIGEM
        VIGEM -->|"原生 XInput"| GAME
    end

    subgraph LAN["5GHz / Wi-Fi 6 局域网"]
        CTRL["控制面：HTTP + WebSocket + mDNS\n(扫码配对 / 游戏封面 / 虚拟键位同步)"]
        DATA["媒体与操控面：Apollo/Moonlight 加密 UDP\n(H.265/H.264 60~120fps + Opus音频 + 毫秒级手柄回传)"]
    end

    subgraph PHONE["Android 手机客户端（基于 Artemis 内核增强）"]
        APP_UI["Game Connector App UI\n(Kotlin + Jetpack Compose)\n自动发现 / 扫码秒连 / 游戏库 / 性能HUD"]
        STUDIO["双模操控引擎\n• 专业虚拟手柄 + 可视化编辑器\n• 实体手柄热插拔侦测与自动接管"]
        ENGINE["Artemis / moonlight-common-c 原生内核\n(MediaCodec SurfaceView硬解 + Opus + JNI手柄通道)"]

        APP_UI <-->|"Companion API"| CTRL
        APP_UI --> ENGINE
        STUDIO -->|"MoonBridge ControllerInput"| ENGINE
        ENGINE <--> DATA
    end

    COMP <--> CTRL
    APOLLO <--> DATA
```

### 核心设计原则（不可违背的工程红线）
1. **控制面与数据面严格分离**：
   - **数据面（画面/音频/手柄输入）** 100% 走 Apollo ↔ `moonlight-common-c` 原生加密 UDP 硬件管线，**绝不经过 Node.js 或 HTTP/WebSocket 中转**，确保 120fps 毫秒级低延迟。
   - **控制面（发现、扫码配对、游戏库与封面、按游戏虚拟键位同步、诊断状态）** 走轻量级 PC Hub Companion 服务（`:19527`）。
2. **零配置扫码配对（消灭手抄 IP 和 PIN 码）**：
   - PC 端生成 120 秒有效的一次性配对二维码 → 手机扫码获得 PC 的 LAN IP + Companion 临时 Token → 手机向 Apollo 发起原生配对并拿到本地生成的 4 位 PIN → 手机把 PIN 经 Companion 安全通道提交给 PC Hub → PC Hub 自动调用 Apollo `/api/pin` 完成授权，全程 3 秒内无感完成。
3. **双显卡防踩坑保障**：
   - PC Hub 环境体检会自动检测双显卡并一键生成/核验 Apollo 的 `adapter_name` / `encoder=nvenc` 配置，同时提供一键设置游戏高性能 GPU 首选项的建议与脚本。
4. **虚拟手柄与实体手柄无缝协同**：
   - 手机接上蓝牙/Type-C 拉伸手柄时，通过 Android `InputManager.InputDeviceListener` 即时感知：自动淡出屏幕虚拟按键，将物理摇杆、线性扳机（L2/R2）、全按键和震动反馈直通 PC；断开实体手柄后自动平滑恢复该游戏专属的虚拟按键布局。

---

## 3. 代码仓库目录规划（Monorepo）

```text
E:\GAME CONNECTOR\
├── docs/
│   ├── BLUEPRINT.md                  # 本蓝图文档（架构与分阶段计划）
│   ├── PROTOCOL.md                   # 控制面 API、QR 载荷、数据模型与安全规范
│   └── REVIEW_GATES.md               # 架构师审核验收清单（每个 Phase 的硬门槛）
├── shared/
│   └── schemas/                      # 跨端共享 JSON Schema（GameEntry / LayoutProfile / PairQR / DoctorReport）
├── pc-hub/
│   ├── package.json                  # npm workspaces 根配置
│   ├── backend/                      # Node.js 22 + TypeScript（Fastify + ws + bonjour-service）
│   │   ├── src/
│   │   │   ├── server.ts             # 服务入口（LAN 监听 + 鉴权中间件）
│   │   │   ├── discovery/            # mDNS (_gameconnector._tcp) 广播与网卡选择
│   │   │   ├── pairing/              # 一次性 QR Token 状态机 + 设备持久化授权 + Apollo PIN 代理
│   │   │   ├── apollo/               # Apollo REST API 客户端 + apps.json 原子读写与备份
│   │   │   ├── games/                # .lnk 解析 / .exe 扫描 / 图标提取 PNG / 封面管理
│   │   │   ├── layouts/              # 按 gameId 持久化虚拟手柄布局（与手机端双向同步）
│   │   │   └── doctor/               # 系统体检（RTX3060/ViGEmBus/Apollo/SudoVDA/防火墙）
│   │   └── tests/                    # Vitest 单元测试与集成测试
│   ├── frontend/                     # React 19 + TypeScript + Vite + Tailwind CSS
│   │   └── src/
│   │       ├── pages/                # 游戏库 / 扫码配对 / 环境体检 / 手柄方案 / 设置
│   │       └── components/
│   └── desktop/                      # Electron 轻量壳（系统托盘、自启、自动拉起 backend）
├── android-client/                   # 基于 ClassicOldSong/moonlight-android (Artemis) 演进
│   ├── app/src/main/java/com/gameconnector/
│   │   ├── companion/                # Companion HTTP/WS 客户端、mDNS 发现、自动配对协调器
│   │   ├── ui/                       # Compose 现代化主界面（发现/扫码/游戏库/画质预设）
│   │   ├── hud/                      # 串流中半透明性能监控浮窗（FPS/解码ms/RTT/丢包）
│   │   └── gamepad/                  # 专业虚拟手柄引擎 + 可视化编辑器 + 实体手柄仲裁器
│   └── ...                           # 复用 Artemis 底层 JNI / MediaCodec / InputDevice 管线
└── scripts/
    ├── doctor-windows.ps1            # 独立环境体检与防火墙配置脚本
    ├── setup-apollo.ps1              # 检测/引导安装 Apollo 并下发 RTX 3060 推荐配置
    └── setup-android-toolchain.ps1   # 隔离式安装 JDK 17 + Android cmdline-tools + SDK + NDK
```

---

## 4. 核心功能详细设计

### 4.1 PC Hub — 游戏库与 `Longshot` 深度适配
- **支持三种添加方式**：选择 `.lnk` 快捷方式、选择 `.exe` 可执行文件、扫描整个游戏目录（如 `D:\Games\Longshot` 自动识别出 `Longshot.lnk` 优先于裸 `LongshotLauncher.exe`）。
- **`.lnk` 解析器**：通过 Windows Shell COM (`WScript.Shell`) / 二进制解析提取：
  - `executable`：`D:\Games\Longshot\LongshotLauncher.exe`
  - `args`：`--play D:\Games\Longshot\Longshot\data\versions\bf7a28c824f93611 --profile D:\Games\Longshot\Longshot\data\profiles\default --launcher-home D:\Games\Longshot\Longshot\data`
  - `workingDir`：`D:\Games\Longshot`
  - `icon`：从可执行文件/快捷方式提取高分辨率 PNG 缓存到 `data/icons/<gameId>.png`。
- **同步到 Apollo `apps.json`**：
  - 每次修改自动对原 `apps.json` 做带时间戳的备份，再原子写入（写临时文件后 rename）。
  - 为每个托管游戏注入唯一标记（如 `gc-<shortId>`），不破坏用户手动在 Apollo 里添加的其他应用（如 Desktop）。
  - 默认开启 Apollo 虚拟显示器标志（`virtual-display: true`），确保手机启动 `Longshot` 时自动切换为手机原生分辨率与刷新率，且退出游戏时自动还原。

### 4.2 PC Hub — 环境体检中心（Doctor）
每次启动自动检测并返回结构化诊断项（`ok` / `warn` / `error` + 一键修复动作）：
1. **GPU 与 NVENC 检查**：识别 `RTX 3060 Laptop GPU` 及双显卡状态，校验 Apollo `sunshine.conf` 是否锁定 NVIDIA 显卡与 NVENC。
2. **ViGEmBus 虚拟手柄驱动**：校验 `Nefarius Virtual Gamepad Emulation Bus` 设备状态是否为 `OK`。
3. **Apollo 服务与 SudoVDA 检查**：检查 Apollo 是否安装、服务是否运行、本地管理端口（默认 `47990`）是否响应、SudoVDA 虚拟显示驱动是否就绪。
4. **网络与防火墙检查**：筛选有效局域网 IPv4（排除虚拟网卡/WSL/回环干扰），检查 Windows 防火墙是否放行 Apollo 端口（TCP `47984, 47989, 47990, 48010` / UDP `47998-48000, 48002, 48010`）及 Companion 端口（TCP `19527` / UDP `5353` mDNS）。

### 4.3 Android 端 — 专业虚拟手柄与实体手柄仲裁
这是相对原版 Moonlight/Artemis 体验拉开代差的核心模块：
- **输入仲裁器 (`InputModeArbiter`)**：
  - 状态：`VIRTUAL_ONLY` / `PHYSICAL_ACTIVE` / `HYBRID`（用户可设“检测到实体手柄自动隐藏虚拟按键”）。
  - 监听系统 `InputDevice` 增删，区分真实手柄（具备 `SOURCE_GAMEPAD` / `SOURCE_JOYSTICK` 且排除手机指纹/音量键等误报设备）。
  - 物理手柄完整透传：左右摇杆（含死区校准）、L2/R2 模拟量扳机、全按键、双向震动（优先路由至实体手柄马达，无马达或虚拟模式时可选路由至手机线性马达）。
- **虚拟手柄引擎 (`VirtualGamepadStudio`)**：
  - **支持控件类型**：
    1. `JOYSTICK`（左/右摇杆：支持固定中心或触摸点动态浮动、可调死区与灵敏度曲线、按压映射 L3/R3）
    2. `DPAD`（十字键：支持 8 向滑动）
    3. `BUTTON`（A/B/X/Y/LB/RB/LT/RT/Start/Back/Home，支持按住、切换锁定 `toggle`、连发 `turbo`）
    4. `TOUCH_LOOK_PAD`（右半屏任意滑动区域直接模拟右摇杆视角转动，玩 3D/射击/动作游戏远比搓小摇杆顺手）
    5. `MACRO_BUTTON`（单键触发多键组合，如 `LB + RB` 一键释放技能）
  - **可视化实时编辑器**：串流画面内侧滑/快捷键呼出编辑模式，直接拖拽位置、双指或滑块缩放大小、调节整体/单键透明度、吸附网格对齐、撤销/重置、一键保存并同步到 PC Hub。
  - **内置预设模板**：`标准动作手柄`、`3D视角触控增强`、`极简独立游戏`、`Longshot 专属预设`。

### 4.4 Android 端 — 流畅度预设与性能监控 HUD
- **三档开箱即用画质预设**（仍支持高级自定义）：
  - **极致流畅（推荐）**：手机原生短边 1080p 对应比例、120 FPS、HEVC (H.265)、40 Mbps、低延迟解码模式开启。
  - **原画高码率**：原生分辨率（最高 1440p 级）、60 FPS、HEVC、60 Mbps、HDR（若支持）。
  - **稳帧省电**：720p/900p 对应比例、60 FPS、H.264/HEVC、20 Mbps。
- **半透明性能 HUD 浮窗**：单指点按可折叠为极小角标，展开显示：`FPS | 解码延迟(ms) | 网络RTT(ms) | 丢包率(%) | 码率(Mbps) | 编码格式`。

---

## 5. 分阶段开发路线与审核门禁（Codex 执行 + 架构师逐期审核）

协作模式：**由我（架构师）派发精确任务给 Codex 开发，每完成一个 Phase 后必须停在 Review Gate，由我审查代码质量、运行自动化测试与实机命令验证，确认无回归与安全隐患后，再推进下一阶段。**

### Phase 0：仓库初始化、共享契约与工具链底座
- **Codex 交付物**：
  1. 初始化 `E:\GAME CONNECTOR` Git 仓库、`.gitignore`、根目录 `README.md`。
  2. 根据 `docs/PROTOCOL.md` 生成 `shared/schemas/*.json` 共享契约文件。
  3. 编写 `scripts/doctor-windows.ps1`（输出 JSON 诊断报告，实测通过本机 GPU/ViGEmBus/防火墙/Longshot 检查）。
  4. 编写 `scripts/setup-apollo.ps1`（引导安装 Apollo 与 RTX 3060 推荐配置生成）与 `scripts/setup-android-toolchain.ps1`（独立安装 JDK 17 + Android SDK/NDK 到工作目录外部缓存，不污染全局环境）。
- **审核门禁（Gate 0）**：运行 `doctor-windows.ps1` 验证准确识别 RTX 3060、ViGEmBus OK、`Longshot.lnk` 完整参数；`git status` 干净。

### Phase 1：PC Hub 后端核心服务（`pc-hub/backend`）
- **Codex 交付物**：
  1. Node.js 22 + TypeScript + Fastify 服务，监听 LAN `:19527`，启动 mDNS 广播。
  2. `games` 模块：Windows `.lnk` 解析 + 图标提取 + 游戏库 SQLite/JSON 持久化 + `D:\Games\Longshot` 一键导入测试。
  3. `apollo` 模块：Apollo REST API 客户端（带自签名证书安全处理）、`apps.json` 原子同步与自动备份、配置读取与 RTX 3060 推荐参数补丁。
  4. `pairing` 模块：120 秒一次性 QR Token 生成、防重放校验、设备 Token 颁发、Apollo PIN 自动化代理（含 Mock 测试与真机接口）。
  5. `layouts` 与 `doctor` 模块：按 `gameId` 存储/查询/导入导出虚拟手柄布局 + 系统诊断 API。
  6. 完整的 Vitest 单元与集成测试套件。
- **审核门禁（Gate 1）**：`npm test` 与 `npm run typecheck` 全绿；实机启动服务并用脚本验证解析 `D:\Games\Longshot`、生成配对 QR、Token 过期拒绝、布局读写往返全部通过。

### Phase 2：PC Hub 桌面端界面与托盘打包（`pc-hub/frontend` + `desktop`）
- **Codex 交付物**：
  1. React + Vite + Tailwind 深色电竞风格 UI：
     - 游戏库网格页（支持选择文件夹/快捷方式添加、启动参数可视化、虚拟屏开关、一键测试启动）。
     - 扫码配对页（大号清晰二维码、120s 倒计时自动刷新、已配对手机管理与踢出）。
     - 环境体检页（实时展示 RTX 3060 / ViGEmBus / Apollo / SudoVDA / 防火墙卡片与一键修复）。
     - 虚拟手柄布局库页（预览/导入/导出/删除手机同步的按键方案）。
  2. Electron 轻量壳（自动托管 backend 生命周期、系统托盘最小化、关闭到托盘、单实例锁）。
- **审核门禁（Gate 2）**：前端构建与类型检查全绿；实际启动 PC Hub 服务与页面，核查核心交互无报错、无跨域/鉴权缺陷、UI 在 2560×1600 高 DPI 屏下显示清晰不错位。

### Phase 3：Android 端内核集成与扫码互联（`android-client` 第一阶段）
- **Codex 交付物**：
  1. 执行 `scripts/setup-android-toolchain.ps1` 就绪便携式 JDK 17 + Android SDK/NDK。
  2. 拉取/集成 `ClassicOldSong/moonlight-android` (Artemis) 到 `android-client/` 并打通本机 `./gradlew assembleDebug` 稳定编译。
  3. 封装 `com.gameconnector.companion`（mDNS 发现、CameraX/MLKit 或 ZXing 二维码扫码、与 PC Hub 的自动配对与 Apollo 静默 PIN 授权）。
  4. 新增 Game Connector 主导航界面（发现 PC、扫码连接、带封面的游戏库点击直连串流、画质预设选择）与串流内可折叠性能 HUD 浮窗。
- **审核门禁（Gate 3）**：本机 Gradle + NDK 编译产出的 `app-debug.apk` 无报错，Kotlin 单元测试全绿，架构师审查原生层对接无内存泄漏或线程阻塞。

### Phase 4：Android 双模操控引擎（虚拟手柄工作室 + 实体手柄仲裁）
- **Codex 交付物**：
  1. `InputModeArbiter`：实体手柄（蓝牙/USB-C）热插拔检测、自动切换显示/隐藏虚拟覆盖层、完整透传摇杆/线性扳机/震动回传。
  2. `VirtualGamepadStudio`：完整支持摇杆（固定/浮动）、十字键、普通键/连发键/锁存键、右半屏触控视角区、组合宏键、按键触觉微震动。
  3. 串流内可视化拖拽编辑器（调位置/大小/透明度/死区/网格吸附）+ 4 套默认模板（含 `Longshot` 默认方案）+ 与 PC Hub 双向同步布局。
- **审核门禁（Gate 4）**：新增虚拟手柄坐标映射、死区曲线、输入合并与 JSON 序列化单元测试全绿；APK 打包通过；架构师逐项核对触控多点并发（如左手摇杆 + 右手视角 + 技能键同时触发）的 PointerId 追踪逻辑无串键 Bug。

### Phase 5：端到端联调与 `D:\Games\Longshot` 真机验收
- **交付与验收**：
  1. 引导本机安装并配置好 Apollo（含 SudoVDA + RTX 3060 NVENC）。
  2. 在 PC Hub 一键导入 `D:\Games\Longshot`，生成配对二维码。
  3. 生成最终可安装 APK（支持 USB ADB 一键安装或局域网网页直接下载 APK 到手机）。
  4. 实机验证清单：扫码 3 秒配对 → 手机点击 `Longshot` 自动在虚拟屏无黑边拉起 → 60/120fps 画面流畅 → 虚拟手柄操控正常 → 接上实体手柄自动隐去虚拟按键并正常操控与震动。

---

## 6. 风险清单与应对预案

| 风险点 | 触发条件 | 预防与兜底机制 |
| :--- | :--- | :--- |
| **双显卡采集黑屏/掉帧** | 笔记本默认核显跑桌面，游戏跑 RTX 3060 | Apollo 配置强制锁定 `RTX 3060` + SudoVDA 绑定独显；Doctor 主动预警 |
| **Android NDK/SDK 下载慢或编译版本冲突** | 国内网络环境或 Java 25 冲突 | 工具链脚本使用独立 JDK 17，严格锁定 Artemis 对应的 `compileSdk`/`ndkVersion`，支持代理环境变量透传 |
| **Apollo 自签名 HTTPS 证书校验失败** | PC Hub 调 `https://127.0.0.1:47990` | 仅对 `127.0.0.1` 的 Apollo 本地环回连接允许受控证书固定/自签名放行，绝不全局关闭 TLS 校验 |
| **`Longshot` 启动器子进程退出识别** | 启动器拉起子进程后自身退出 | 同步到 Apollo 时支持 `detached` / 进程树配置选项，避免游戏刚开串流就误判退出 |
| **手机多指触控断触/摇杆漂移** | 三指/四指同时按虚拟键 | 严格基于 Android `MotionEvent.getPointerId(actionIndex)` 独立追踪每根手指生命周期，并编写自动化手势状态机测试 |
