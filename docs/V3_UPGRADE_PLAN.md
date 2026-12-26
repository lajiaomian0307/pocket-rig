# Game Connector V3 — 掌机级沉浸隔离、手柄鼠标模式与电脑熄屏后台串流蓝图

> **目标**：彻底消除实机游玩 `Longshot` 暴露的 5 项核心逻辑痛点，让手机串流体验真正做到「进游戏即纯掌机、退游戏即回首页、误入桌面有手柄鼠标兜底、电脑熄屏静默后台跑」。

---

## 1. 纯游戏操控隔离与返回键 100% 本地接管（杜绝误触电脑弹窗）
- **根因**：`Game.java` 中 `handleKeyDown` 先于 `onBackPressed()` 把 `KEYCODE_BACK` 映射为电脑 `ESC`/`Win` 键，且空白屏幕触控默认穿透为 Artemis 触屏鼠标。
- **V3 改造**：
  - 在 `connectorStream == true` 时，同时通过 AndroidX `OnBackPressedCallback` 与 `dispatchKeyEvent` / `handleKeyDown` / `handleKeyUp` 最顶层拦截 `KEYCODE_BACK`，**100% 仅用于打开/关闭 `StreamControlDrawer`（或退出虚拟手柄编辑器）**，严禁转发任何返回键/Win 键给 Windows。
  - **纯游戏触控隔离（默认开启）**：在非显式「触控鼠标模式」下，屏蔽虚拟手柄控件区域外的原始屏幕触控穿透到 Artemis `touchContextMap`，绝不向电脑发送意外点击或拖拽。

## 2. 手柄鼠标模式（`GamepadMouseController` — 虚拟手柄 & 实体手柄通用）
- 支持从 `StreamControlDrawer` 一键开关，并支持手柄盲切快捷键（同时按住 `BACK + START` 800ms 切换并轻提示）。
- 开启后：
  - 暂停发送 Xbox 手柄包并归零旧按键状态（避免游戏与鼠标双重触发）。
  - 60–120Hz 平滑帧循环将当前活跃手柄状态（实体手柄或虚拟手柄均可）映射为 Windows 鼠标：
    - **左摇杆（死区 + 二次加速曲线）** → `MoonBridge.sendMouseMove(dx, dy)`
    - **右摇杆 Y 轴** → `MoonBridge.sendMouseHighResScroll` / `sendMouseScroll`
    - **`A` 键** → 鼠标左键按住/释放（支持拖拽）；**`B` 键** → 鼠标右键；**`X` 键** → 呼出软键盘。
  - 退出鼠标模式、切后台或断连时自动释放所有按住的鼠标键并归零。

## 3. 游戏内退出自动回首页 & 彻底关闭托管游戏（杜绝退出后露出电脑桌面）
- **PC 端增强（`POST /api/v1/stream/stop` + `windows-bridge.ps1 close-game`）**：
  - 兼容空 body `{}` 与可选 `{ gameId?: string }`。
  - 调用 Apollo `POST /api/apps/close`；当传入已登记 `gameId` 时，安全温和关闭该游戏目录/进程树下仍在运行的托管进程（先 `CloseMainWindow`，超时后清理残留子进程；仅限已登记游戏，严禁任意路径/PID 注入）。
- **Android 端增强（`GameExitWatcher`）**：
  - 串流启动并确认游戏进程至少进入过一次 `running == true` 后，每 2 秒轻量轮询 `GET /api/v1/games/:gameId/status`。
  - 当「游戏退出后自动返回首页」开启（默认 `true`，可在总控抽屉关闭）且连续 2 次检测到 `running == false` 时，自动调用 `POST /api/v1/stream/stop` 结束串流并 `finish()` 直接回到 `HomeActivity`，彻底屏蔽电脑空桌面。
  - 点击总控抽屉「退出游戏并断开」时，立即覆盖暗色退场遮罩（`正在退出游戏并恢复电脑屏幕…`）再执行停流与返回，视觉零露桌面。

## 4. 硬件自适应精简画质设置（默认自动满血 + 本机能力范围内自由调节）
- **硬件探测（`DeviceCapabilities`）**：自动读取手机真实 `Display.supportedModes`（支持刷新率列表如 `[60, 90, 120, 144]` 与物理分辨率上限如 `3136×1440`）。
- **首页极致精简**：收起占半屏的三张大画质卡片，替换为单行精致 **「性能与画面」控制条**（如 `⚡ 自动满血 · 144Hz · 全屏拉伸 · 调节 >`），首页打开一眼聚焦大封面游戏库。
- **「性能与显示设置」弹层**：
  - 默认开启 **「自动满血模式」**（按本机硬件上限自动匹配最佳分辨率、刷新率与码率）。
  - 关闭自动模式后，仅在本机真实支持范围内提供清晰调节：清晰度（`流畅 900p / 高清 1080p / 满血原画`）、帧率上限（仅列出本机真实支持的刷新率）、画面比例（`16:9 适配 / 全屏拉伸 / 原生宽屏`）。

## 5. 电脑端「熄屏/后台静默串流」模式（`dd_configuration_option = ensure_only_display`）
- 升级 `scripts/windows-common.ps1` 与 `scripts/setup-apollo.ps1` 支持 `virtual_only`（`ensure_only_display`，默认推荐：串流时自动关闭笔记本物理屏，仅在 SudoVDA 虚拟屏后台静默渲染，断开/退出游戏瞬间由 `dd_config_revert_on_disconnect = enabled` 自动恢复电脑屏幕）与 `keep_physical`（`ensure_primary`）。
- PC Hub 新增本地接口 `GET /api/v1/apollo/display-mode` 与 `POST /api/v1/apollo/display-mode`（`local`），并在 PC Hub 界面提供直观一键切换开关，修改后自动备份配置并热重载 Apollo。
