# V8 Architecture Plan: True Dual-Screen Independent Extended Streaming & Phone-Native 2K 144Hz Alignment

## 1. Empirical Root Causes Addressed
1. **Why PC & Phone stayed mirrored (`Clone` mode) even with `elevated: true`**:
   - Live `Apollo/config/sunshine.log` showed Windows 11 remembered `[[DISPLAY1 (CSO1610 laptop), DISPLAY30 (SMKD1CE SudoVDA)]]` as a **Clone** topology.
   - Apollo's SudoVDA display enumeration timed out at ~1.36s leaving `device_id: ""`, then tried applying `144Hz` to the cloned `165Hz` laptop panel → Windows returned `Error [code: 1610] failed to set display mode!`, aborting Apollo's display switch and leaving both screens mirrored.
2. **Why `仅看游戏画面` vs `完整电脑画面` looked identical**:
   - Because screens were mirrored and the game ran fullscreen across the mirrored desktop, both view scopes covered the exact same mirrored desktop.
3. **Why game-internal quality/FPS did not match GT8 Pro's true hardware ceiling**:
   - `DeviceCapabilities.kt` hardcoded `minOf(1080, device.maxShortSide)` in `autoMax`, capping the GT8 Pro (`3136×1440 @ 144Hz`, HDR10) to `1080p` instead of `1440p`.
   - On the mirrored 16:10 165Hz laptop panel, Longshot constrained `output_res` to `1728×1080 (16:10)` and reported `目标显示帧率: 显示器刷新率 (165)`.

## 2. User-Approved Product Decisions
- **PC Display Mode**: **Dual-Screen Independent Extended (`双屏独立扩展`)** as default (`keep_physical` / `ensure_primary`). The laptop screen (`DISPLAY1`, `2560×1600 @ 165Hz`) stays ON and usable independently, while the phone exclusively displays the independent SudoVDA virtual screen (`SMKD1CE`) where the game runs. (`virtual_only` / laptop-off remains available as an optional toggle in PC Hub Diagnostics.)
- **Phone Hardware Ceiling Default**: **`16:9 2K 满帧` (`2560 × 1440 @ 144Hz`)** as the default for `自动按手机上限` on Realme GT8 Pro, with `原生满屏宽` (`3136 × 1440 @ 144Hz`), `全屏拉伸`, and lower power-saving tiers (`1080p`, `900p`, `120Hz`, `90Hz`, `60Hz`) selectable on `HomeActivity`, strictly bounded by `<= phone native short side` and `<= phone max refresh rate`.

## 3. Workstream A: True Dual-Screen Independent Extended Display Topology (PC Hub + Windows Bridge)
1. **Default Display Mode**:
   - Default `DisplayMode` in `scripts/windows-common.ps1` (`Get-ApolloNvencSettings` / `Update-ApolloNvencConfig`) to `keep_physical` (`dd_configuration_option = ensure_primary`), keeping `virtual_only` (`ensure_only_display`) fully supported.
   - Update `pc-hub/frontend/src/Diagnostics.tsx` copy so `keep_physical` is labeled as recommended (`双屏独立扩展 · 电脑照常用，手机独享独立虚拟屏（推荐）`).
2. **Win32 CCD Display Topology Operations in `scripts/windows-bridge.ps1`**:
   - Add three safe, validated operations (C# P/Invoke over `QueryDisplayConfig`, `SetDisplayConfig`, `DisplayConfigGetDeviceInfo`, `ChangeDisplaySettingsEx`, `EnumDisplaySettingsEx`, `EnumDisplayDevices`, `SetWindowPos`, `GetMonitorInfo`):
     - `display-topology`: Read-only probe returning `{ topology: 'single_physical' | 'extended' | 'cloned' | 'virtual_only' | 'unknown', physicalActive, virtualActive, virtualDeviceName, virtualIsPrimary, clonedWithPhysical, virtualRect, physicalRect }`.
     - `ensure-extended-display`:
       - **Hard safety gate**: Only operates if a SudoVDA virtual display (`SMKD1CE` / `SudoMaker`) is currently attached. Never disables the physical laptop display in extended mode!
       - If SudoVDA and physical display share the same CCD `sourceInfo.id` (Clone mode), breaks Clone into **Extended** topology via `SetDisplayConfig` (`SDC_APPLY | SDC_SAVE_TO_DATABASE` so Windows persists Extended instead of Clone).
       - Sets ONLY the SudoVDA virtual display mode to `GC_TARGET_WIDTH × GC_TARGET_HEIGHT @ GC_TARGET_FPS` (never forcing 144Hz onto the 165Hz laptop panel).
       - When `GC_MAKE_VIRTUAL_PRIMARY=1` (default), sets SudoVDA origin to `(0, 0)` (Primary display, so Apollo captures SudoVDA and games launch on SudoVDA) and places the physical laptop monitor cleanly adjacent (e.g. `(targetWidth, 0)`) at its native resolution & refresh rate.
     - `restore-physical-primary`: Restores the physical laptop display to `(0, 0)` (Primary) and ensures it is active when streaming stops / game exits / PC Hub shuts down.
     - `relocate-game-to-virtual`: Given `GC_GAME_EXE` and `GC_GAME_WORKDIR` (same path validation & security boundary as `focus-game`), if an extended SudoVDA virtual monitor is active and the running game's main visible window is on the physical monitor instead of SudoVDA, moves/fits the game window onto SudoVDA's exact bounds (`SetWindowPos`).
3. **PC Hub Backend Topology Guard & APIs (`pc-hub/backend/src/display/topology.ts`, `app.ts`, `games/status.ts`)**:
   - `GET /api/v1/display/topology` (shared device + local).
   - `POST /api/v1/display/ensure-isolated` (shared device + local): immediately runs `ensure-extended-display` + optional `relocate-game-to-virtual` for the active/requested game & target.
   - `ExtendedDisplayGuard`: Triggered by `POST /api/v1/stream/prepare` (non-blocking, bounded 20s window, 600ms poll, cleanly cancellable on stop/re-prepare/server `preClose`):
     - Detects SudoVDA attachment → breaks Clone & applies `targetWidth × targetHeight @ targetFps` + virtual primary while keeping physical monitor active.
     - Detects game main window → if it opened on the physical monitor, automatically relocates it to the SudoVDA virtual display.
   - Guaranteed cleanup: `POST /api/v1/stream/stop`, game exit recovery, and Fastify `preClose` cancel the guard and invoke `restore-physical-primary` if topology was changed.
   - Additive optional fields on `GET /api/v1/games/:gameId/status`: `displayTopology`, `virtualDisplayWidth`, `virtualDisplayHeight`, `virtualDisplayHz`, `gameOnVirtualDisplay`.

## 4. Workstream B: Phone-Native 2K 144Hz Ceiling & Game-Internal Alignment (Android + PC Hub)
1. **Android `DeviceCapabilities.kt` & `DisplayAspectMode.kt`**:
   - Remove the `minOf(1080, device.maxShortSide)` cap in `StreamPerformanceConfig.resolve(device)`.
   - When `autoMax == true`: `h = device.maxShortSide.coerceAtMost(2160) and -2` (`1440` on GT8 Pro) and `rate = device.supportedRefreshRates.last()` (`144` on GT8 Pro).
   - Change `DisplayAspectMode.DEFAULT` from `FULL_STRETCH` to `RATIO_16_9` so out-of-the-box `自动满血` resolves directly to **`2560 × 1440 @ 144Hz`** (`ScaleMode.FIT`, zero distortion), while `NATIVE_WIDE` resolves to **`3136 × 1440 @ 144Hz`** and `FULL_STRETCH` remains 1-tap selectable.
   - Ensure `heights` includes `900, 1080, 1440` (filtered `<= device.maxShortSide`), strictly never exceeding the phone's hardware ceiling.
   - Tune bitrate scaling for `1440p @ 144Hz` cleanly within `15..150` Mbps (e.g., ~`90–100` Mbps).
   - Verify `HomeActivity.kt` sends the exact `ResolvedStreamSpec` (`width`, `height`, `fps`) to BOTH `POST /api/v1/stream/prepare` AND the Moonlight/Artemis stream session.
   - Update `HomeActivity` performance card copy to clearly display the detected phone ceiling (`本机硬件上限：3136×1440 · 144Hz`) and active aligned target (`2560×1440 @ 144Hz`).
2. **PC Hub `LongshotTomlAdapter` (`pc-hub/backend/src/games/adapters/index.ts`)**:
   - Read-only inspect `D:\Games\Longshot` metadata/assets (NEVER write to `D:\Games\Longshot`!) to verify the exact `["system/graphics"]` TOML key/value for aspect ratio (`宽高比`, e.g., `16:9` vs monitor/ultrawide) and frame generation target if applicable.
   - Patch `output_res`, `frame_rate_cap`, `fullscreen = true`, `fullscreen_mode = "borderless"`, and the verified aspect ratio key (when target aspect is 16:9, prevent `16:10 (显示器)` squeezing!).
   - Preserve 100% SHA-256 byte-for-byte backup and lossless restore on exit.
3. **Android `StreamControlDrawer.kt` — Honest Topology Status & 1-Tap Fix**:
   - Surface live topology status (`独立扩展屏运行中 · 2560×1440 @ 144Hz` vs `当前为双屏镜像 · 点此修复独立屏`) with a 1-tap button calling `POST /api/v1/display/ensure-isolated`.

## 5. Verification & Red Lines
- **Red Lines**:
  - NEVER modify real `D:\Games\Longshot` files or `E:\GAME CONNECTOR\Apollo\config\sunshine_state.json` or live `sunshine.conf` during development/tests.
  - NEVER install APK or run live `SetDisplayConfig` during unit tests (all topology tests use mocked runners; Architect will perform Gate V8 review + live deployment & real-device ADB verification).
- **Required Passing Checks**:
  - `pc-hub`: `npm run typecheck`, `npm test`, `npm run build` (all green, zero regressions).
  - `android-client`: `testDebugUnitTest`, `assembleDebug`, `scripts/verify-android-apk.ps1` (all green, ARM64 + v2 signature verified).
  - Clean single commit on `master` (not pushed), clean `git status`.
