# Game Connector V2 — 大厂级体验重构与 PC 一体化整合蓝图

> **目标**：从「功能跑通的工程原型」全面进化为「大厂商业掌机串流级产品」——手机端达到旗舰级 UI、流畅加载过渡、自由比例与完整总控菜单；电脑端彻底合二为一，消灭「双软件、网页登录、手动重启」的割裂感。

---

## 一、 Wave 1：PC 端一体化整合与 V2 控制面能力（`pc-hub/` + `scripts/`）

### 1.1 彻底消灭「网页登录 / 双重配对 / 手动重启」
1. **自动零配置内核初始化（Managed Core Bootstrap）**：
   - 探测内置/本地 Apollo 目录（支持 `E:\GAME CONNECTOR\Apollo`、标准 `Program Files\Apollo` 等）及 `sunshine.exe`。
   - 新增受控接口 `POST /api/v1/core/bootstrap`（`local`）：
     - 若本机尚未保存 DPAPI 凭据且检测到未初始化的 `sunshine_state.json`（无 `username`），自动生成高强度随机内部凭据（`gc_managed_<rand>` + 32 字节随机密钥），调用 `sunshine.exe --creds <user> <pass> "<sunshine.conf>"` 完成静默初始化，并将凭据经 Windows DPAPI 原子写入 `apollo.dpapi`，**全程无需用户打开 `https://127.0.0.1:47990` 网页、无需手动编账号密码**！
     - 同时确保写入推荐的 **RTX 3060 NVENC + HEVC Main10** 配置并自动重载内核。
     - 若本机已有旧凭据（已手动初始化过），则优雅复用并保持完全兼容；仅在确实无法连通且缺少凭据时，才在「高级选项」中提示手动绑定或一键重置内部凭据。
2. **游戏同步后自动热重载（消灭“Apollo 中没有这款游戏”）**：
   - 在 `pc-hub/backend/src/apollo/client.ts` 新增 `restart()`（调用本地 `POST /api/restart` 并轮询等待 `127.0.0.1:47990` 重新就绪，带超时保护）与 `closeApp()`（调用本地 `POST /api/apps/close`）。
   - `POST /api/v1/games/sync-apollo` 在成功写入 `apps.json` 且有变更时，自动在安全空闲状态触发 `apollo.restart()` 并等待重载完成，返回 `{ changed, managed, backup, reloaded: boolean }`。用户点完「导入/同步游戏」后，手机端立即可玩，**永远不再需要手动去网页重启 Apollo**！
3. **统一启动脚本与桌面快捷方式**：
   - 新增 `scripts/create-desktop-shortcut.ps1`（幂等在桌面或指定路径生成 `Game Connector.lnk` 一键启动桌面端，绝不弹出黑框终端）。
   - 新增 `scripts/init-pc-environment.ps1`（将“专用网络 + LocalSubnet 防火墙放行 + NVENC 独显配置 + 驱动检查”收束成单一可一键执行的引导脚本）。

### 1.2 为手机端 V2 新增两大关键控制面 API
1. **远程彻底退出游戏：`POST /api/v1/stream/stop`**（鉴权：`shared` — 已配对手机 `Bearer` 或本机）
   - 调用 Apollo 本地 `POST /api/apps/close`，彻底关闭当前正在串流的游戏进程并销毁虚拟显示器，返回 `{ stopped: boolean }`。
   - 手机端串流总控面板点击 **「退出游戏并断开」** 时调用此接口，真正把电脑上的 `Longshot` 干干净净关掉！
2. **游戏窗口就绪探针：`GET /api/v1/games/:gameId/status`**（鉴权：`shared`）
   - 仅检查已登记游戏的进程与窗口状态（通过安全 PowerShell/Win32 桥接，检查匹配 `executable` 或其 `workingDir` 目录下派生子进程是否存在**可见且尺寸 ≥ 640×360 的前台/主渲染窗口**），返回：
     ```json
     {
       "gameId": "game_...",
       "running": true,
       "windowReady": true,
       "stage": "ready",
       "checkedAt": 1798270000000
     }
     ```
   - `stage` 取值：`idle`（未启动） / `launching`（进程已起但主画面窗口尚未渲染就绪） / `ready`（游戏主画面窗口已可见就绪）。
   - 手机端启动 `Longshot` 时展示电影级加载遮罩，轮询此接口 + 结合本地 `MediaCodec` 首帧稳定解码门控，做到**等游戏真画面出来再平滑揭幕，彻底屏蔽 Windows 桌面与启动器闪烁**！

### 1.3 PC Hub 前端「一体化」减法精简
- 在 **环境体检 / 设置** 中把繁琐的「Apollo 管理员账号密码表单」收纳进可折叠的 **「高级：外部引擎凭据」**；当内置引擎已托管就绪时，只展示简洁安心的 **「✓ 串流引擎已一体化托管（零配置自动运行）」** 卡片 + **「一键同步并重载」** + **「生成桌面快捷方式」** 入口。
- 顶部状态栏与游戏库保持清晰高级质感，进一步打磨卡片细节与交互反馈。

---

## 二、 Wave 2：Android 端大厂级 UI 全面重构与核心体验升级（`android-client/`）

### 2.1 全页面安全区适配（修复真我 GT8 Pro 顶部时间/信号/电池遮挡）
- `HomeActivity` 与 `QrScannerActivity` 开启 Edge-to-Edge 并通过 `ViewCompat.setOnApplyWindowInsetsListener` 严格把 `statusBars + navigationBars + displayCutout` 叠加到根容器安全内边距，设置深色背景配浅色状态栏图标，彻底杜绝顶部内容撞状态栏或底部按钮贴小白条。

### 2.2 手机端 UI 全面大厂化重构（参考 Razer Nexus / Steam Big Picture / VoidLink / Pegasus）
- **视觉升级目标（彻底告别原生粗糙 LinearLayout）**：
  - 统一精致设计令牌：深邃曜石底色 `#070B14`、分层磨砂卡片 `#111A2B`（带微妙 1dp 顶部高光描边 `rgba(255,255,255,0.08)`）、翡翠霓虹主强调 `#1CE8A5`、柔和辅助文字 `#94A3B8`。
  - **定制矢量 SVG 图标全替换**：彻底淘汰 `android.R.drawable.ic_media_play` / `ic_menu_edit` 等老旧系统图标，全面采用精致统一风格的 Android VectorDrawable（扫码、手柄、全屏、16:9、退出、断开、性能、设置、键盘、刷新等）。
  - **掌机画廊式主页**：
    - 顶部极简呼吸灯状态胶囊（主机在线状态、LAN IP、RTX 3060 / 引擎状态、右上角扫码与刷新图标按钮）。
    - **大封面 Hero 游戏卡片**：支持从游戏图标/封面动态提取柔和氛围光晕渐变背景，大号圆角卡片展示游戏名、虚拟屏标签、当前绑定手柄方案胶囊、醒目翡翠绿「开始游玩」按钮；横屏/竖屏自适应流畅排版，卡片带柔和按压缩放反馈。
    - **画质与画面比例一体化精致分段选择器**：清晰选择 **画质档位**（GT8 Pro 竞技 144Hz / 2K 满血原画 120Hz / 稳帧省电 60Hz）与 **画面比例**（`16:9 原比例` / `全屏拉伸铺满` / `原生 2.178:1 宽屏`）。
- **虚拟手柄质感全面升级（对标 VoidLink / 盖世小鸡）**：
  - 升级 [GamepadView.kt](file:///E:/GAME%20CONNECTOR/android-client/app/src/main/java/com/gameconnector/gamepad/GamepadView.kt) 绘制引擎：
    - 按键采用**径向渐变磨砂质感 + 柔和外阴影 + 内环高光 + 按下时翡翠绿光晕扩散与轻微缩放感**。
    - 摇杆升级为**双层同心刻度底盘 + 立体感摇杆帽 + 偏移方向发光弧线**。
    - 十字键升级为**精致一体式方向浮雕 + 活跃方向高亮**。

### 2.3 画面比例自由选择（支持主页预设 + 串流内实时热切换）
- 新增 `DisplayAspectMode` 枚举（持久化保存，支持主页预设 + 串流中实时切换）：
  1. `RATIO_16_9`（**16:9 原比例**）：串流启动时按选定画质高度自动计算标准 16:9 分辨率（`1920×1080` / `2560×1440` / `1600×900`）+ `ScaleMode.FIT`，左右黑边适合放虚拟按键且画面零畸变。
  2. `FULL_STRETCH`（**全屏拉伸铺满**）：特别针对 `Longshot` 等原生锁 16:9 的游戏——虚拟屏仍给标准 16:9 分辨率（避免游戏自己画黑边），客户端启用 `ScaleMode.STRETCH` 直接铺满整块 GT8 Pro `3136×1440` 屏幕，**彻底消除黑边且不裁切血条和 UI**！
  3. `NATIVE_WIDE`（**原生宽屏 2.178:1**）：发送 `2352×1080` / `3136×1440` / `1960×900` 给虚拟屏 + `ScaleMode.FIT`，适合原生支持超宽屏的 PC 3A 游戏。
- **串流内实时切换**：在总控面板点选 `16:9 原比例` / `全屏拉伸` / `等比裁切铺满` 时，直接即时更新 `streamContainer` 缩放模式并刷新 `Surface` 布局，**零重连、零闪烁、瞬间生效**！

### 2.4 悬浮性能浮窗彻底隐藏 + 串流总控侧边抽屉（完整退出与控制中心）
- **HUD 彻底隐藏**：
  - `PerformanceHud` 支持 `HIDDEN` / `BRIEF` / `EXPANDED` 三态（默认可设为 `HIDDEN` 或轻点进入总控面板一键隐藏）；处于 `HIDDEN` 时 `visibility = GONE`，屏幕上**零残留像素、零遮挡**！
- **按返回键 / 侧滑返回呼出「串流总控抽屉（`StreamControlDrawer`）」**：
  - 磨砂玻璃质感侧边抽屉（不打断后台画面渲染，呼出时自动暂停并归零虚拟手柄防误触），集成全部核心控制：
    1. **实时状态头**：游戏名、实时 FPS / 解码延迟 / RTT / 丢包率 / 编码格式。
    2. **画面比例快切**：`16:9 原比例` | `全屏拉伸` | `等比铺满` 三选一分段按钮，即点即变。
    3. **操控快捷区**：
       - **编辑虚拟手柄**（直接进入实时拖拽编辑器）
       - **切换手柄方案**（快速切 4 套模板）
       - **性能浮窗开关**（显示 / 彻底隐藏左上角 FPS 胶囊）
       - **呼出键盘 / 鼠标触控切换**（方便点游戏启动器弹窗或输文字）
    4. **醒目退出区（彻底解决“找不到退出游戏”）**：
       - **仅断开连接**（退出串流回到手机游戏库，电脑上游戏继续跑）
       - **退出游戏并断开**（带二次确认防止误触 → 调用 PC Hub `POST /api/v1/stream/stop` 关闭电脑端游戏并恢复显示器 → 回到手机游戏库）

### 2.5 电影级游戏启动加载遮罩（`GameLaunchSplashOverlay`）
- 点击游戏进入串流 Activity 时，最顶层覆盖全屏高级加载遮罩（动态渐变氛围背景 + 游戏图标 + 脉冲光环 + 阶段文案：`连接主机 → 配置虚拟屏 → 启动 Longshot → 等待游戏画面就绪`）。
- **双端就绪门控**：
  - 并行监控：① 本地 `MediaCodec` 解码器已输出稳定视频帧（`decodedFrames >= 8`）；② 轮询 PC Hub `GET /api/v1/games/:gameId/status` 直到 `windowReady == true`（最长安全兜底等待 10 秒，且启动满 2.5 秒后右下角浮现轻量 **「直接查看画面」** 兜底按钮，防止游戏弹出更新/确认框时无法交互）。
  - 满足条件后遮罩执行 **350ms 平滑淡出动画**，直接呈现清晰流畅的真实游戏画面！

---

## 三、 V2 审核门禁（架构师把关）

- **Gate V2-1（PC 端一体化）**：
  - `pc-hub` 全工作区 `typecheck`、`test`（含新增 bootstrap / auto-reload / `stream/stop` / `games/:id/status` 测试）、`build` 全部通过。
  - 安全红线保持：`local` 接口依然严守回环与防重绑定，`stream/stop` 和 `games/:id/status` 严格校验 `Bearer` 或本机且绝不接受任意进程名/路径注入；绝不泄露任何内部凭据。
  - 实机验证：`sync-apollo` 自动重载生效、`GET /api/v1/games/:id/status` 准确返回状态、`POST /api/v1/stream/stop` 与 Apollo 接口连通。
- **Gate V2-2（Android 端大厂重构）**：
  - `testDebugUnitTest`（含新增比例模式、总控抽屉、HUD 彻底隐藏、启动遮罩就绪状态机、安全区适配测试）全绿，`assembleDebug` + `verify-android-apk.ps1` 通过。
  - 通过 ADB 实装到用户 **真我 GT8 Pro (`RMX5200`)**，截取真实手机画面复核顶部状态栏零遮挡、大厂级 UI 视觉质感、以及串流总控抽屉可用性。
