# Game Connector V7 — 真·独立虚拟屏隔离、跨屏迁入、遮挡检测与无边框适配方案

> 状态：架构师审核定稿，派发全新 `Gemini Carbon (high)` 实施，完成后经 Gate V7 审核并由架构师执行真我 GT8 Pro ADB 实机全链路验收。
> 前置基线：V6.1 (`4e4d4b1`)。

---

## 1. 实机根因复盘

在真我 GT8 Pro (`RMX5200`) + Windows 11 (`RTX 3060 Laptop`) + `D:\Games\Longshot` 实机联调中，用户启动游戏后手机只看到电脑桌面（Orca 聊天界面）而看不到游戏，根因如下：

1. **SudoVDA 独立虚拟屏隔离失效**：
   - 配对设备名含中文（`真我GT8 Pro`），写入 SudoVDA 13 字节 ASCII EDID 后变成乱码，Apollo 匹配虚拟屏名称超时（`Virtual Display creation failed, or cannot get created display name in time!`），导致 `device_id` 为空。
   - 非管理员权限运行内置 `sunshine.exe` 或异常强杀残留虚拟屏状态时，Windows 拒绝显示拓扑切换 API（`Trying to apply display device settings. API is available: false`），且 Windows 默认将新虚拟屏与主屏设为「复制（Clone）」而非独立屏，最终回退录制笔记本物理主屏。
2. **「仅看游戏画面」未校验 Z 序遮挡，也未把游戏迁入专属虚拟屏**：
   - `Longshot` 在后台以窗口模式启动（`1728×1080`），但被电脑前台最大化的 Orca 窗口遮挡。
   - 仅靠屏幕区域裁切无法穿透前景遮挡窗口，导致手机端显示「已锁定游戏窗口」，画面里却依然是挡在前面的 Orca 界面。
3. **三层派生进程抢前台失败**：
   - `LongshotLauncher.exe → Longshot.exe → longshot-game.exe` 派生出的窗口在 Windows 11 前台保护下未稳定置顶，且未自动设为无边框全屏或迁入专属虚拟屏。

---

## 2. V7 四大核心整改模块

### 模块 1：彻底打通 SudoVDA 独立虚拟屏隔离（保留单应用一体化体验）

1. **ASCII 虚拟屏标识规范化（杜绝 EDID 乱码）**：
   - 新增纯函数 `sanitizeApolloClientName(raw: string)`（PC Hub 与 Android 端两端一致）：提取安全 ASCII 字母/数字/连字符，截断至 `<= 13` 字符（例如 `真我GT8 Pro` / `RMX5200` → `GT8Pro` / `RMX5200`，空值兜底 `GamePhone`）。
   - Android 端 `AutoPairCoordinator` / `HomeModel` 在调用配对提交给 Apollo 时使用规范化 ASCII 名称（不影响本机 UI 显示中文设备名）。
   - PC Hub 提供只读检测与安全迁移接口（或启动自检告警）：扫描 `sunshine_state.json` 中 `named_devices[*].name`，若包含非 ASCII 或超 13 字符，在体检中明确提示并提供白名单一键迁移（保留原 `uuid` 与 `cert` 绝不丢失配对，修改前自动备份）。
2. **优雅退出托管引擎（防止强杀导致 SudoVDA 驱动残留脏状态）**：
   - 升级 `pc-hub/backend/src/apollo/supervisor.ts` 的 `terminate()`：优先调用 `apollo.quit()`（`POST /api/quit`）并等待最多 2.5s 让 Apollo/SudoVDA 优雅销毁虚拟显示器并还原物理屏拓扑，超时后再执行 `kill()`。
3. **双隔离模式与管理员权限自检**：
   - 保持并强化两种虚拟屏隔离模式（PC Hub 首页/环境体检一键切换）：
     - **`virtual_only`（独享虚拟屏 · 电脑自动熄屏）**：`dd_configuration_option = ensure_only_display` + `dd_config_revert_on_disconnect = enabled`。
     - **`keep_physical`（双屏隔离 · 电脑照常用，手机独立玩游戏）**：`dd_configuration_option = ensure_primary` + `dd_config_revert_on_disconnect = enabled`（激活独立扩展虚拟屏，配合模块 2 自动将游戏窗口迁入虚拟屏）。
   - 升级 `scripts/doctor-windows.ps1`、`GET /api/v1/apollo/status` 与 PC Hub 前端：
     - 报告当前 PC Hub/托管引擎是否具备管理员权限（`elevated: boolean`），并解析 `sunshine.log` 最近一次会话是否出现 `API is available: false` 或 `Virtual Display creation failed`。
     - 在 PC Hub 前端与体检页提供清晰状态卡与「一键提权重启 / 引导」说明（**绝不静默假装隔离生效**）。

---

### 模块 2：Win32 真实游戏窗口识别、Z 序遮挡检测、跨屏迁移与强制前置

1. **升级 `scripts/windows-bridge.ps1`（缓存 DLL 升级为 `GcWin32GameProbe.v7.0.dll`）**：
   - **过滤隐身/Cloaked 窗口**：调用 `DwmGetWindowAttribute(hWnd, DWMWA_CLOAKED=14)`，排除 UWP/隐身/透明外壳窗口；若候选进程中存在真正渲染子进程窗口（如工作目录子目录内的主渲染进程），优先于启动器外壳。
   - **检测 SudoVDA 独立虚拟屏**：通过 `EnumDisplayDevices` + `EnumDisplayMonitors` 识别当前系统中是否激活了 `SudoMaker Virtual Display`（或 `SMK` EDID / 独立非主屏虚拟显示器），输出 `virtualDisplayActive: boolean` 及虚拟屏工作区边界。
   - **真实 Z 序遮挡检测 (`occluded: boolean`, `foregroundMatch: boolean`)**：
     - 检查 `GetForegroundWindow()` 是否属于当前游戏托管进程树（`foregroundMatch`）。
     - 沿 `GetWindow(bestHwnd, GW_HWNDPREV)` 向上遍历所有位于游戏窗口之上的可见、非最小化、非 Cloaked、非纯透明（排除 `WS_EX_TRANSPARENT` / alpha=0）顶层窗口，计算它们与游戏客户区矩形的重叠面积比例；若重叠覆盖超过 **15%**，则判定 `occluded = true`！
   - **强力前置与跨屏迁入 (`focus-game` 操作 + `GC_FOCUS_GAME=1`)**：
     - 若存在激活的 SudoVDA 独立虚拟屏，且游戏主窗口位于非虚拟屏的物理显示器上：通过 `SetWindowPos` 将游戏窗口平移并适配至虚拟屏工作区！
     - 执行可靠置顶序列：`ShowWindow(SW_RESTORE)`（若最小化）→ `SetWindowPos(HWND_TOPMOST)` → `SetWindowPos(HWND_NOTOPMOST)` → `AttachThreadInput` + `keybd_event(VK_MENU)` + `BringWindowToTop` + `SetForegroundWindow` → `SwitchToThisWindow`，并返回 `{ focused: boolean, movedToVirtualDisplay: boolean, foregroundMatch: boolean, occluded: boolean }`。
2. **后端 API (`pc-hub/backend/src/games/status.ts` & `app.ts`)**：
   - `GameStatus` 新增可选字段：`foregroundMatch?: boolean`、`occluded?: boolean`、`virtualDisplayActive?: boolean`。
   - 新增 `POST /api/v1/games/:gameId/focus`（`shared` 鉴权，零多余参数校验）：调用 `windows-bridge.ps1 focus-game`，把游戏窗口拉到最前或迁入虚拟屏，返回最新状态。

---

### 模块 3：游戏本体适配升级（可选自动无边框全屏，退出 100% 无损还原）

- 升级 `pc-hub/backend/src/games/adapters/index.ts` 的 `LongshotTomlAdapter`：
  - 在 `patchGraphics()` 中支持可选 `borderlessFullscreen?: boolean`（默认 `true`）：除已有 `output_res` 与 `frame_rate_cap` 外，同步设置 `fullscreen = true`、`fullscreen_mode = "borderless"`（均已在 `longshot-game.exe --list-settings` 实机验证为官方合法键与值！）。
  - 备份/还原机制不变：首次备份原始 `settings.toml`（含原 `fullscreen = false` 等全部原样字节），游戏退出、串流断开或 PC Hub 重启自愈时 **100% 字节级无损还原**。
  - **测试红线不变**：所有自动化测试必须使用临时目录副本，严禁写入真实 `D:\Games\Longshot`。

---

### 模块 4：Android 端诚实遮挡感知、一键置顶与首页滚屏避让修复

1. **诚实遮挡感知与一键置顶**：
   - 扩展 `CompanionClient.GameWindowStatus` 解析 `foregroundMatch`、`occluded`、`virtualDisplayActive`，新增 `focusGame(session, gameId)` 调用 `POST /api/v1/games/:gameId/focus`。
   - `Game.java`：
     - 当进入串流后首次检测到 `occluded == true` 时，自动防抖触发一次后台 `focusGame`（至少间隔 6 秒，避免无限循环）。
     - 若持续被遮挡（例如电脑前台是更高权限窗口），在屏幕顶部显示半透明精致提示条 **「游戏窗口被电脑其他窗口遮挡 · 点此置顶游戏」**（点击立即调用 `focusGame`），且**绝不在 `StreamControlDrawer` 谎报“已锁定游戏窗口”**（改为显示 `游戏窗口被电脑其他窗口遮挡，点击下方置顶`）。
     - 在 `StreamControlDrawer` 顶部「显示范围」区域下方/旁新增一键 **「拉起游戏窗口到最前」** 动作按钮，并在切换回 `仅看游戏画面` 时同步触发一次 `focusGame`。
2. **`HomeActivity` 横屏滚动状态栏防遮挡修复**：
   - 确保 `HomeActivity` 顶层滚动容器启用 `clipToPadding = true`（或在顶部状态栏高度增加深色渐变遮罩），彻底消除横屏向下滚动时「掌机游戏库」标题钻入状态栏时钟文字下方的问题。
3. **Android 端配对名 ASCII 规范化**：
   - `AutoPairCoordinator` / `HomeModel` 传给 Apollo PIN 的 `deviceName` 自动经过纯 ASCII ≤ 13 字符规范化（如 `RealmeGT8Pro` / `RMX5200`）。

---

## 3. Gate V7 验收清单

1. **PC Hub**：`npm run typecheck`、`npm test`（含 `LongshotTomlAdapter` `fullscreen`/`fullscreen_mode` 写入与字节级还原测试、ASCII 名称规范化测试、`supervisor` 优先 `POST /api/quit` 优雅退出测试、`POST /api/v1/games/:gameId/focus` 鉴权与 `occluded`/`foregroundMatch`/`virtualDisplayActive` 解析测试）、`npm run build` 全绿。
2. **Android**：`scripts/android-gradle.ps1 testDebugUnitTest`（含遮挡字段解析、`focusGame` 请求测试、遮挡提示与抽屉状态测试、ASCII 名称规范化测试）、`assembleDebug`、`scripts/verify-android-apk.ps1` 全绿。
3. **安全与隔离红线**：不修改真实 `D:\Games\Longshot`，不破坏 `Apollo\config\sunshine_state.json`，不执行 `adb install`，干净单次原子提交，交付后由架构师审核 Gate V7 并开展真我 GT8 Pro 实机全链路验收。
