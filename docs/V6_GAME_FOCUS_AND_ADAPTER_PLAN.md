# Game Connector V6 — 游戏本体画质帧率自动对齐 & 「仅看游戏画面 / 完整电脑画面」实时切换方案

> 状态：架构师审核定稿，待 Codex 工程实施与 Gate V6 验收。
> 前置基线：V5 (`fb6b97a`) 已通过 Gate V5 验收。

---

## 1. 需求背景与目标

基于真实手机（真我 GT8 Pro，`1440×3136` @ 144Hz）与真实游戏（`D:\Games\Longshot`）的联调体验，V6 解决两个核心痛点：

1. **游戏本体渲染分辨率 & 帧数自动对齐（退出无损还原）**：
   - 此前版本只控制了 Apollo 虚拟屏与编码传输的分辨率/帧率；若游戏本体在电脑上仍以高分辨率（如 4K/2K）或高帧率（如 165 FPS / 不锁帧）渲染，会白白浪费 RTX 3060 算力与发热。
   - 目标：建立可扩展的 PC 端「游戏配置适配器（`GameConfigAdapter`）」机制，在手机发起串流前依据手机请求的目标 `(width, height, fps)` 自动对齐游戏本体内部设置，并在退出游戏、断开串流或异常断电重启后 **100% 无损还原** 原配置，确保电脑本地游玩与手机串流互不干扰。
   - 首个实机内置适配器：**`Longshot` TOML 适配器**（依据 `Longshot.exe --list-settings` 与实机 `longshot-game.exe` 官方配置表精确映射，绝不猜值）。

2. **手机端「仅看游戏画面（窗口聚焦裁切）」 vs 「完整电脑画面」实时切换**：
   - 当游戏切换为窗口模式或被缩小，用户不希望在手机上看到周围的电脑桌面、任务栏或其他窗口，希望手机画面**固定只显示游戏本身的画面客户区**。
   - 同时保留实时切换能力：在「串流总控抽屉（返回键 / 顶部小拉手 / 三指轻点呼出）」中可 0 毫秒一键切换 **「仅看游戏画面」** 与 **「完整电脑画面」**。
   - 零拷贝硬件渲染（保持 144Hz 满帧流畅度），且在裁切放大后的画面中点击游戏内按钮或插件设置，触控坐标必须通过精确逆映射 100% 精准命中，不偏移、不误点黑边外的桌面。

---

## 2. 模块一：PC 端游戏本体画质与帧率自动对齐（无损备份与还原）

### 2.1 可扩展适配器架构 (`pc-hub/backend/src/games/adapters/`)

- 定义通用接口 `GameConfigAdapter`：
  - `id: string`（如 `'longshot-toml'`）
  - `displayName: string`
  - `detect(game: GameEntry): GameAdapterDetection | null`（纯只读检测，定位配置文件路径，禁止路径穿越）
  - `apply(game: GameEntry, target: StreamRenderTarget, backupDir: string): Promise<AdapterApplyResult>`
  - `restore(gameId: string, backupDir: string): Promise<AdapterRestoreResult>`
- 通用注册表 `GameConfigAdapterRegistry`：
  - `detectForGame(game)`
  - `prepareForStream(game, target)`：
    - 若 `game.adaptGameConfig === false` 或无匹配适配器，直接返回 `{ applied: false, reason }`（不报错）。
    - 若检测到该游戏当前已在运行（通过 `gameStatus` 探针），为避免游戏运行期间覆盖/冲突，**不强行写盘**，返回 `{ applied: false, reason: 'game_already_running' }`。
    - 备份策略（幂等且不可破坏原件）：仅当 `<dataDir>/runtime/config-backups/<gameId>.json` 不存在时，才创建原子备份（记录 `gameId`, `adapterId`, `targetPath`, `originalContent`, `originalSha256`, `createdAt`）；若已存在未还原的备份，**绝不覆盖原备份**，基于原备份内容应用新的目标参数。
  - `restoreForGame(gameId)`：原子写回 `originalContent` 到 `targetPath`，校验成功后删除备份文件。
  - `restoreAllPending(isGameRunning)`：**启动自愈（Crash Recovery）** —— PC Hub 启动时扫描 `<dataDir>/runtime/config-backups/*.json`，对当前未在运行的游戏自动还原原配置。

### 2.2 `Longshot` TOML 适配器精确规范（实机验证）

- **路径定位**：解析 `game.args` 中的 `--profile <dir>`（兼容带引号/空格路径；若未指定则回退检查 `<workingDir>/Longshot/data/profiles/default`），定位 `<profileDir>/settings/settings.toml`。严格校验最终路径规范化后位于允许的本地路径且文件名必须为 `settings.toml`（无符号链接逃逸 / `..` 穿越）。
- **精确 TOML 修改策略**：
  - 仅外科手术式更新 `["system/graphics"]` 段内的以下字段（保留文件内所有注释、其他段以及 `upscaling`、`dlss`、`memory_budget`、`sharpness`、`resolution` 等用户自定义项）：
    1. `output_res = "<width>x<height>"`（规范化为偶数且合理范围，如 `640x360`..`3840x2160`）
    2. `frame_rate_cap` 与 `frame_rate_cap_custom`（严格遵循实机 `longshot-game.exe` 官方枚举值）：
       - 精确预设映射：
         - `30 -> -1`, `40 -> 8`, `45 -> -2`, `48 -> 9`, `50 -> 10`, `60 -> 0`,
         - `72 -> 11`, `80 -> 12`, `90 -> 1`, `100 -> 13`, `120 -> 2`,
         - `144 -> 3`, `165 -> 4`, `180 -> 14`, `240 -> 5`
       - 若目标 FPS 不在预设列表中（且在 `30..240` 之间）：设置 `frame_rate_cap = 7`（`Custom`）并设置 `frame_rate_cap_custom = <fps>`。
  - 原子写入：同目录临时文件写入后 `rename` 替换。
- **测试隔离红线**：所有单元测试与冒烟测试必须使用临时目录内的 `settings.toml` 副本，**严禁写入或触碰真实的 `D:\Games\Longshot`**。

### 2.3 API 与 UI 联动

- **数据模型 (`GameEntry` & `shared/schemas/game-entry.schema.json`)**：
  - 新增可选字段 `adaptGameConfig?: boolean`（默认 `true`）及只读查询字段 `configAdapter?: { id: string; label: string; supported: boolean; backupPending: boolean }`。
- **后端 API**：
  - `POST /api/v1/stream/prepare`（`shared` 鉴权，手机端在发起串流连接前调用）：
    - 请求体：`{ gameId: string, width: number, height: number, fps: number }`
    - 行为：查找游戏，若 `adaptGameConfig !== false` 则调用适配器对齐游戏本体画质与帧率（超安全范围参数返回 `400`）。
    - 返回：`{ ok: true, applied: boolean, adapterId?: string, reason?: string, appliedSettings?: { outputRes: string, fps: number } }`
  - 自动还原触发点：
    1. `POST /api/v1/stream/stop`：在关闭 Apollo/游戏进程后自动调用 `restoreForGame(gameId)`（若未传 `gameId` 则检查所有非运行中游戏的待还原备份）。
    2. `GET /api/v1/games/:gameId/status`：当检测到某待还原备份的游戏已处于 `running: false` 时自动触发 `restoreForGame(gameId)`（覆盖用户在游戏内点击退出的场景）。
    3. PC Hub 启动初始化：调用 `restoreAllPending`。
  - `POST /api/v1/games/:gameId/restore-config`（`local` 鉴权）：供 PC 端手动立即还原（兜底）。
- **PC Hub 前端 UI**：
  - 在游戏库卡片/编辑抽屉中显示适配器状态标签（如「已支持自动对齐游戏画质/帧率 · Longshot」）与独立开关「串流时自动对齐游戏本体画质与帧率（退出无损还原）」。
- **Android 端串流启动联动**：
  - `HomeActivity` 在计算好目标 `(width, height, fps)` 并启动 `Game` 前，先异步快速调用 `POST /api/v1/stream/prepare`（超时 1.8s，失败降级继续串流，不阻塞启动）。

---

## 3. 模块二：手机端「仅看游戏画面（窗口聚焦裁切）」 vs 「完整电脑画面」实时切换

### 3.1 PC 端 Win32 客户区窗口边界探针升级

- 升级 `scripts/windows-bridge.ps1` 中的 `GcWin32GameProbe`（缓存 DLL 升级为 `GcWin32GameProbe.v6.0.dll`，避免旧缓存冲突）：
  - 在探针执行前调用 `SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2)`（捕获异常降级 `SetProcessDPIAware`），确保在 Windows 125%/150%/175% DPI 缩放下依然获取**真实物理像素坐标**。
  - 对候选可见非最小化窗口，通过 `GetClientRect` + `ClientToScreen` 计算**纯粹的游戏画面客户区**（自动剥离 Windows 窗口标题栏与左右下边框！），选面积最大的有效客户区窗口（`clientW >= 320 && clientH >= 200`）。
  - 保留既有 `windowReady` 判定（`windowW >= 640 && windowH >= 360` 保持启动遮罩门槛不变，或客户端窗口满足最小可用尺寸）。
  - 通过 `MonitorFromWindow(hWnd, MONITOR_DEFAULTTONEAREST)` + `GetMonitorInfoW` 获取游戏所在显示器的物理矩形 `rcMonitor`，将客户区裁剪到显示器范围内并归一化为 `[0.0, 1.0]` 比例：
    ```json
    "windowRect": {
      "left": 0.125,
      "top": 0.10,
      "right": 0.875,
      "bottom": 0.90,
      "clientWidth": 1920,
      "clientHeight": 1080,
      "monitorWidth": 2560,
      "monitorHeight": 1440,
      "fullscreen": false
    }
    ```
  - 当游戏最小化、退出或无有效窗口时，`windowRect` 为 `null`。
- `pc-hub/backend/src/games/status.ts` 校验并透传 `windowRect`（所有比例值严格钳制在 `[0, 1]` 且满足 `right > left`、`bottom > top`）。

### 3.2 Android 端零拷贝 GPU 视口裁切与精确触控逆映射

- **视图范围模式 (`StreamViewScope`)**：
  - `GAME_ONLY("仅看游戏画面", "自动聚焦裁切游戏窗口，隐藏电脑桌面与窗口边框")`（默认开启！）
  - `FULL_SCREEN("完整电脑画面", "显示完整电脑屏幕与全部窗口")`
  - 持久化至 `SharedPreferences("gc.stream.input")`。
- **串流总控抽屉 (`StreamControlDrawer.kt`)**：
  - 在「画面比例」下方新增独立清晰分段按钮组 **「显示范围」**：`仅看游戏画面` / `完整电脑画面` + 状态副标题（例如正在裁切窗口时提示 `已锁定游戏窗口 · 1280×720`，全屏运行时提示 `游戏已全屏 · 自动贴合`，切到完整电脑画面时提示 `当前显示完整电脑画面`）。
- **纯数学核心引擎 (`GameViewportController.kt`，全面单测覆盖)**：
  - 输入：
    - `scope: StreamViewScope`
    - `aspectMode: DisplayAspectMode`（`RATIO_16_9` / `FULL_STRETCH` / `NATIVE_WIDE`）
    - `surfaceWidth: Int, surfaceHeight: Int`（`streamContainer` 未裁切时的完整流画布尺寸）
    - `viewportWidth: Int, viewportHeight: Int`（手机可用屏幕区域尺寸）
    - `windowRect: WindowRect?`
  - 当 `scope == FULL_SCREEN` 或 `windowRect == null` 或 `windowRect.fullscreen == true`（四边均在 1% 误差内覆盖全屏）或裁切区异常小（`rw < 0.08 || rh < 0.08`）：
    - 输出身份变换：`clipBounds = null`, `scaleX = 1f`, `scaleY = 1f`, `tx = 0f`, `ty = 0f`, `cropped = false`。
  - 当 `scope == GAME_ONLY` 且游戏为非全屏窗口：
    - 仅显示游戏客户区：设置 `surfaceView.clipBounds = Rect(round(left * sw), round(top * sh), round(right * sw), round(bottom * sh))`（直接由 Android SurfaceFlinger 硬件合成器零拷贝裁切，144Hz 零额外耗时、绝不漏出哪怕 1 像素的桌面！）。
    - 计算目标放置矩形 `dst`（居中于 `(vpW, vpH)`）：
      - 若 `aspectMode == FULL_STRETCH`：撑满 `(vpW, vpH)`；
      - 否则（保持游戏窗口原始宽高比，绝不拉伸变形）：按 `fitScale = min(vpW / (rw * sw), vpH / (rh * sh))` 等比放大居中。
    - 基于 `pivotX = 0f, pivotY = 0f` 计算精确仿射变换：
      - `scaleX = dstW / (rw * sw)`，`scaleY = dstH / (rh * sh)`
      - `tx = dstLeft - left * sw * scaleX`，`ty = dstTop - top * sh * scaleY`
  - **精确触控逆映射 (`mapTouchToStreamNormalized`)**：
    - 当用户点击屏幕坐标 `(px, py)`（相对于 `streamContainer` 的父容器）：
      - `sx = (px - tx) / scaleX`，`sy = (py - ty) / scaleY`
      - 归一化坐标 `nx = sx / sw`，`ny = sy / sh`
      - **越界保护**：若 `(nx, ny)` 落在 `[windowRect.left, windowRect.right] × [windowRect.top, windowRect.bottom]` 之外（即用户点到了裁切后的黑边区域），直接拦截该触控事件，**绝不透传点击隐藏的 Windows 桌面！**
    - 若未处于裁切状态，走原有标准映射路径。
  - **实时跟踪**：
    - `ExitMonitor`（已有后台轻量轮询）在收到每次 `GameStatus` 时回调最新的 `windowRect`（约 1.2s 周期，仅当 `windowRect` 变化超过 0.5% 时更新视图变换，避免主线程抖动）。

---

## 4. Gate V6 验收清单

1. **PC Hub 完整校验**：
   - `npm run typecheck` 通过
   - `npm test` 全部通过（新增 Longshot TOML 适配器精确解析/备份/幂等保护/还原/崩溃自愈测试、`/api/v1/stream/prepare` 鉴权与参数校验测试、`game-status` 含 `windowRect` 解析与边界钳制测试）
   - `npm run build` 通过
2. **Android 端完整校验**：
   - `scripts/android-gradle.ps1 testDebugUnitTest` 全部通过（新增 `GameViewportControllerTest` 覆盖全屏/窗口缩放/拉伸 vs 等比/触控逆映射精确往返/黑边拦截、`StreamViewScope` 持久化与抽屉切换测试、`CompanionClient` `prepareStream` + `windowRect` 解析测试）
   - `scripts/android-gradle.ps1 assembleDebug` 通过
   - `scripts/verify-android-apk.ps1` 通过（v2 签名 + `arm64-v8a/libmoonlight-core.so`）
3. **安全与隔离红线**：
   - 严禁修改真实 `D:\Games\Longshot` 目录下的任何文件（包括 `settings.toml`）
   - 严禁触碰 `E:\GAME CONNECTOR\Apollo\config\sunshine_state.json` 或覆盖线上运行中的配对数据
   - 保持 `git status` 干净，单次原子提交，不执行 `adb install`（由架构师审核 Gate V6 后统一重启 PC Hub 并部署至真我 GT8 Pro 实测）
