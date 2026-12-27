# V9 Flagship Architecture Plan — 200% Full-Stack Upgrade

## Goal
Elevate **Game Connector** across every dimension — **ultra-low latency & smoothness, pro handheld controls (gyro + haptics + stick curves), universal PC game ecosystem (Steam/Epic/shortcut scanner + Unreal/INI adapters), live host GPU/network telemetry, smart Windows elevation/tray UX, and flagship UI craftsmanship** — executed in 2 clean, Gate-audited waves with zero regressions to V1–V8.1.

---

## Wave 1: PC Hub Ultra-Low-Latency Engine, Universal Game Ecosystem, Live Telemetry & Smart Desktop UX

### 1.1 NVENC Ultra-Low-Latency Streaming Presets (`scripts/windows-common.ps1`, `scripts/windows-bridge.ps1`, `pc-hub/backend/src/app.ts`)
- Add 3 curated Apollo/NVENC presets configurable via `GET/POST /api/v1/apollo/encoding-profile` (local):
  - `ultra_low_latency` (**极速竞技 · 推荐 144Hz**): `encoder = nvenc`, `hevc_mode = 3`, `nvenc_preset = 1`, `nvenc_twopass = disabled`, `nvenc_spatial_aq = disabled`, `fec_percentage = 20`, `min_threads = 2`.
  - `balanced_2k144` (**均衡 2K 满帧**): `encoder = nvenc`, `hevc_mode = 3`, `nvenc_preset = 2`, `nvenc_twopass = quarter_res`, `nvenc_spatial_aq = disabled`, `fec_percentage = 20`, `min_threads = 2`.
  - `cinema_hq` (**超清画质**): `encoder = nvenc`, `hevc_mode = 3`, `nvenc_preset = 4`, `nvenc_twopass = quarter_res`, `nvenc_spatial_aq = enabled`, `fec_percentage = 20`, `min_threads = 2`.
- All writes go through existing atomic backup-and-replace (`Update-ApolloNvencConfig`) + automatic Apollo hot-reload when changed; never touch `sunshine_state.json`.

### 1.2 Live Host Telemetry & LAN Ping Probe (`pc-hub/backend/src/telemetry/index.ts`, `app.ts`)
- `GET /api/v1/network/ping` (shared device + local): zero-overhead timestamp echo `{ ok: true, serverTimeMs: Date.now() }` for Android real-time LAN RTT & jitter measurement.
- `GET /api/v1/host/telemetry` (shared device + local): cached (2000ms TTL, coalesced concurrent calls, never blocks request path if `nvidia-smi` unavailable):
  - `gpu`: `{ name, utilPercent, tempC, vramUsedMb, vramTotalMb } | null` (parsed safely from `nvidia-smi --query-gpu=name,utilization.gpu,temperature.gpu,memory.used,memory.total --format=csv,noheader,nounits` with strict 1500ms timeout and graceful fallback).
  - `cpuLoadPercent`: lightweight Node `os.cpus()` delta sample.
  - `memory`: `{ usedMb, totalMb }`.
  - `display`: current cached/coalesced `DisplayTopology` summary (`topology`, `virtualDisplayWidth`, `virtualDisplayHeight`, `virtualDisplayHz`).
  - `activeGame`: `{ id, name } | null` from recent stream session / probe cache.
  - `encodingProfile`: active NVENC preset id.

### 1.3 Universal PC Game Auto-Discovery (`pc-hub/backend/src/games/scanner.ts`, `app.ts`)
- Read-only local game discovery endpoint `GET /api/v1/games/discover` (local):
  - **Steam**: discovers Steam root from standard paths / `libraryfolders.vdf` + `appmanifest_*.acf`, matches real game `.exe` (excluding crash handlers, redistributables, uninstallers, setup tools, UnityCrashHandler, etc.).
  - **Epic Games**: parses `C:\ProgramData\Epic\EpicGamesLauncher\Data\Manifests\*.item` (`DisplayName`, `InstallLocation`, `LaunchExecutable`).
  - **Known local folders / shortcuts**: detects `D:\Games\Longshot\Longshot.lnk` and `.lnk` shortcuts in Desktop/Start Menu Games folders safely (no recursive full-disk crawl; strict depth & entry cap so scan finishes in <1.5s!).
  - Deduplicates against already-imported games in `games.json` and returns structured candidates `{ source: 'steam' | 'epic' | 'shortcut' | 'longshot', name, path, executable, workingDir, alreadyImported }`.
- Batch import helper `POST /api/v1/games/import-batch` (local) for 1-click multi-game onboarding + optional auto-sync to Apollo!
- Track `lastPlayedAt` & `playCount` on `GameEntry` (updated on `POST /api/v1/stream/prepare`) so PC Hub and Android sort recently played games first.

### 1.4 Extensible Game Config Adapters (`pc-hub/backend/src/games/adapters/`)
- Preserve `LongshotTomlAdapter` 100% intact.
- Add `UnrealIniAdapter` (`unreal-ini`): detects standard Unreal Engine `GameUserSettings.ini` under `%LOCALAPPDATA%\<Game>\Saved\Config\WindowsNoEditor|Windows\GameUserSettings.ini` or `<workingDir>\Saved\Config\...\GameUserSettings.ini` (when unambiguously matched to the game directory/name), safely patches `ResolutionSizeX`, `ResolutionSizeY`, `LastUserConfirmedResolutionSizeX/Y`, `FullscreenMode=1` (borderless), and `FrameRateLimit=<fps>.000000`, using the EXACT same SHA-256 atomic backup and lossless restore lifecycle!

### 1.5 Smart Desktop Tray, Elevated Autostart Script & Flagship PC Hub UI (`pc-hub/desktop/`, `pc-hub/frontend/`, `scripts/setup-autostart.ps1`)
- **Electron Tray (`pc-hub/desktop/src/main.ts`)**:
  - Add quick tray actions: `打开主界面`, `扫码配对`, `恢复电脑单屏显示 (应急)` (calls `POST /api/v1/display/restore`), `重启串流引擎`, and `退出`.
- **Elevated Autostart Helper (`scripts/setup-autostart.ps1`)**:
  - Supports `-Install`, `-Uninstall`, `-Status`, `-WhatIf`, `-Json` to register/remove a Windows Scheduled Task (`GameConnectorElevatedAutostart`) with `RunLevel Highest` on user logon so the user never has to manually click UAC every boot (opt-in only; NEVER auto-installed during build/tests!).
- **PC Hub Frontend (`pc-hub/frontend/src/`)**:
  - Add sleek **Live Host Telemetry Strip** in the shell header/dashboard (GPU temp/util, VRAM, active display topology badge `独立扩展屏 2560×1440@144Hz` / `单屏`, 1-tap `恢复单屏` safety button).
  - Upgrade `Library.tsx`: search/filter bar, **「一键扫描本机游戏 (Steam / Epic / 快捷方式)」** discovery panel with 1-click import, recently played badge & config-adapter badge.
  - Upgrade `Diagnostics.tsx`: add **NVENC 低延迟编码预设选择器 (`极速竞技 / 均衡 2K144 / 超清画质`)** and **免 UAC 开机自启配置命令/状态** card.

---

## Wave 2: Android Client Ultra-Low-Latency Pipeline, Pro Controls (Gyro + Haptics + Curves) & Flagship UX

### 2.1 Ultra-Low-Latency Wi-Fi Lock & Streaming Tuning (`StreamProfile.kt`, `DeviceCapabilities.kt`, `Game.java`, `HomeActivity.kt`)
- **Android Wi-Fi Low-Latency Lock (`WifiLatencyLock.kt`)**:
  - Acquire `WifiManager.WIFI_MODE_FULL_LOW_LATENCY` (API 29+) during active `Game` streaming and release cleanly in `onStop`/`onDestroy`, eliminating ColorOS/Android Wi-Fi power-save lag spikes!
- **User-Selectable Streaming Tuning in `StreamPerformanceConfig` (`DeviceCapabilities.kt` & `StreamProfile.kt`)**:
  - **Frame Pacing Mode (`FramePacingMode`)**: `MIN_LATENCY` (最低延迟 · 竞技), `BALANCED` (丝滑防抖 · 推荐 120/144Hz), `SMOOTH` (极致顺滑).
  - **Video Codec (`StreamCodecMode`)**: `HEVC` (HEVC 10-bit · 推荐 RTX 3060), `AV1` (AV1 硬件解码), `H264` (兼容优先).
  - **HDR Mode (`HdrMode`)**: `OFF` (关闭 · 默认避免 SDR 屏报错), `AUTO` (跟随设备与游戏), `ON` (强制开启).
  - **Bitrate Control**: `autoBitrate = true` (smart scaling up to 120 Mbps for 2K 144Hz) OR manual `bitrateMbps` slider (`15..150 Mbps`).
  - **Audio Routing (`StreamAudioMode`)**: `PHONE_ONLY` (仅手机发声 · 默认), `BOTH` (电脑与手机双端发声).
  - Preserve V8 default on GT8 Pro: `autoMax = true`, `2560×1440 @ 144Hz`, `RATIO_16_9`, `HEVC`, `MIN_LATENCY`, `HDR = OFF`.

### 2.2 Pro-Grade Controller Upgrades: Gyroscope Aim, Linear Motor Rumble & Stick Curves
- **Gyroscope Aiming (`android-client/app/src/main/java/com/gameconnector/gamepad/GyroAimController.kt`)**:
  - Reads `Sensor.TYPE_GYROSCOPE` (`SENSOR_DELAY_GAME`) on active stream when enabled, zero-allocation math converting angular velocity `(rad/s)` into normalized right-stick deltas mixed cleanly into `VirtualGamepadEngine` / `GamepadSession`.
  - Modes: `OFF` (关闭), `LT_HOLD` (按住 LT 瞄准开启 — ideal for Zelda bow / FPS ADS!), `ALWAYS_ON` (全局开启).
  - Configurable sensitivity (`0.5x – 3.0x`), X/Y axis invert, and micro-jitter deadzone; persisted in SharedPreferences + 1-tap toggle right in `StreamControlDrawer`!
- **Virtual Controller Rumble → Phone Linear Motor (`HapticRumbleEngine.kt`)**:
  - When playing without a physical gamepad, routes PC game XInput rumble `(lowFreqMotor, highFreqMotor)` cleanly to Android `VibratorManager`/`Vibrator` (`VibrationEffect.createOneShot` throttled & amplitude-mapped with tunable strength `OFF / LOW / MEDIUM / STRONG`, zero GC churn).
- **Analog Stick Response Curves (`VirtualGamepadEngine.kt`)**:
  - Add `StickCurve` (`LINEAR`, `PRECISION` [smooth exponential center for aiming], `AGGRESSIVE` [fast snap]) applied cleanly in `VirtualGamepadEngine` (preserving deadzone & 100% backward compatibility with existing tests!).

### 2.3 Flagship In-Stream Drawer, HUD & PixelCopy Screenshot (`StreamControlDrawer.kt`, `PerformanceHud.kt`, `Game.java`)
- **Live Virtual Gamepad Opacity Slider** (`10% – 100%`) directly inside `StreamControlDrawer` (instant live preview + persisted).
- **Quick Gyro Toggle** (`陀螺仪瞄准：关 / LT 开镜 / 常开`) & **Rumble Strength Cycle** directly in `StreamControlDrawer`.
- **Compact PC Quick-Keys Bar** in `StreamControlDrawer`: `F1 (游戏设置)`, `Esc`, `Tab`, `Alt+Enter (全屏切换)`, `截图保存` (`PixelCopy` on `SurfaceView` → `MediaStore` `Pictures/GameConnector/`).
- **Upgraded `PerformanceHud.kt`**: dynamic latency/loss health color coding (Emerald / Amber / Coral) + optional compact telemetry line (FPS · 解码 · RTT · 丢包 · 码率 · 编解码器).

### 2.4 HomeActivity Live LAN RTT + Host Telemetry Capsule (`HomeActivity.kt`, `HomeModel.kt`, `CompanionClient.kt`)
- Probe `GET /api/v1/network/ping` (3 quick samples → median RTT & jitter) and `GET /api/v1/host/telemetry` when connected on `HomeActivity`:
  - Display live badge right in the Top Status Capsule: e.g. `192.168.1.101 · 2.1 ms · RTX 3060 48°C`!
- Sort games by `lastPlayedAt` descending with subtle `最近游玩` tag; upgrade the Performance & Display Control Sheet with clean segmented controls for Resolution / FPS / Aspect / Frame Pacing / Codec / Bitrate / HDR / Audio.

---

## User-Confirmed V9 Wave 2 Extensions

- Keep the top of the game canvas clear. Remove the top-edge handle and its setting. Open the drawer through Android Back, three-finger tap, LB + RB + START, or a held GUIDE/HOME event when Android delivers it. The performance HUD starts hidden on fresh installs.
- Support D-pad and stick navigation on Home and in the drawer. Route BACK + A to a PixelCopy screenshot, BACK + X to immediate mouse mode, BACK + Y to F1, BACK + RB to the eight-slice PC shortcut wheel, and BACK + D-pad Up/Down to media volume. Keep short BACK + START input compatible with V7.1.
- Keep the GT8 Pro auto profile at 2560 × 1440 and 144 Hz, with 16:9, HEVC, minimum latency, HDR off, phone-only audio and auto bitrate capped at 120 Mbps. Use the stream host-audio flag for phone-only and dual-output playback.
- Add per-game settings with global defaults for performance, aspect, frame pacing, codec, HDR, bitrate, audio, gyro, rumble, stick calibration, Nintendo mapping, overlay opacity and view scope. Apply calibration to physical sticks and use the same response curves for virtual sticks. Support phone gyro and optional phone rumble while using a physical gamepad.
- Offer automatic rejoin after backgrounding, lock screen or an unexpected disconnect, with a timed retry and a cancel action. The drawer shows battery, clock, temperature, display topology, per-game controls and PC quick keys. The Home capsule reports median LAN RTT and available GPU telemetry, and the library prioritizes recently played games.

## Safety & Verification Red Lines
- NEVER modify real `D:\Games\Longshot` files, `Apollo\config\sunshine_state.json`, or live `sunshine.conf` during development/unit tests.
- NEVER alter live Windows display settings, register real scheduled tasks, restart live PC Hub/Apollo, or install APK during Codex implementation waves (Architect handles Gate V9-1 & Gate V9-2 reviews, live deployment, and real-device ADB verification).
- Every Wave commits cleanly on `master` (not pushed), preserving existing repo git identity, with 100% passing `typecheck`, `Vitest`, `build`, Electron smoke test, `testDebugUnitTest`, `assembleDebug`, and `verify-android-apk.ps1`.
